package com.recompboy.storage

import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors

enum class CopyNaming(val key: String) {
    ROM_FILENAME("rom_filename"),
    CART_ID("cart_id");

    companion object {
        fun fromKey(raw: String?): CopyNaming =
            if (raw == CART_ID.key) CART_ID else ROM_FILENAME
    }
}

data class CopyTarget(
    val tree: String,
    val extension: String,
    val naming: CopyNaming = CopyNaming.CART_ID
) {
    init { require(extension == "srm" || extension == "sav") }

    val key: String = if (naming == CopyNaming.CART_ID) {
        "$tree|$extension"
    } else {
        "$tree|$extension|${naming.key}"
    }

    fun file(id: String, originalRomName: String = ""): String {
        require(id.matches(Regex("[a-zA-Z0-9_.-]+")))
        if (naming == CopyNaming.ROM_FILENAME) {
            val stem = romFilenameStem(originalRomName)
            if (stem != null) return "$stem.$extension"
        }
        return "$id.$extension"
    }

    companion object {
        private val ROM_EXTENSIONS = listOf(".gbc", ".gb", ".zip", ".rcb", ".so")
        private val ILLEGAL_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

        fun romFilenameStem(originalRomName: String): String? {
            val base = originalRomName.substringAfterLast('/').substringAfterLast('\\').trim()
            if (base.isEmpty()) return null
            val lower = base.lowercase()
            val stripped = ROM_EXTENSIONS.firstOrNull { lower.endsWith(it) }
                ?.let { ext -> base.dropLast(ext.length) }
                ?: base
            val cleaned = buildString(stripped.length) {
                for (ch in stripped) {
                    if (ch.code < 0x20 || ch.code == 0x7F || ch in ILLEGAL_CHARS) {
                        append('_')
                    } else {
                        append(ch)
                    }
                }
            }.trim().trimEnd('.')
            if (cleaned.isEmpty() || cleaned.startsWith('.') || cleaned.contains("..")) {
                return null
            }
            return cleaned
        }
    }
}

data class CopyConflict(val target: CopyTarget, val id: String, val digest: String)

data class CopyResult(val message: String, val failed: Boolean = false, val conflict: CopyConflict? = null)

/** Only queued requests merge. A new flush during an active copy must reread the newer save. */
class SaveCopyQueue(private val executor: Executor = Executors.newSingleThreadExecutor()) {
    private val pending = mutableMapOf<String, CompletableFuture<CopyResult>>()

    @Synchronized
    fun submit(key: String, task: () -> CopyResult): CompletableFuture<CopyResult> {
        pending[key]?.let { return it }
        val future = CompletableFuture<CopyResult>()
        pending[key] = future
        executor.execute {
            synchronized(this) { pending.remove(key) }
            try {
                future.complete(task())
            } catch (_: Exception) {
                future.complete(CopyResult("Save copy failed. Check folder access and retry.", true))
            }
        }
        return future
    }

    fun <T> submitSerialized(onError: (Exception) -> T, task: () -> T): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        executor.execute {
            try {
                future.complete(task())
            } catch (e: Exception) {
                future.complete(onError(e))
            }
        }
        return future
    }
}

class SaveCopyService(
    private val destination: (CopyTarget) -> RecoverableFileOps,
    private val lastDigest: (String) -> String?,
    private val remember: (String, String) -> Unit
) {
    companion object {
        fun isSharedDirectory(documentId: String, activeSavesId: String? = null): Boolean {
            if (documentId.equals(activeSavesId, ignoreCase = true)) return false
            val path = "/" + documentId.substringAfter(':').trim('/').lowercase() + "/"
            return listOf("/android/data/", "/android/obb/", "/data/data/", "/data/user/", "/../")
                .none { it in path }
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    fun publish(
        target: CopyTarget, id: String, spec: CartSaveSpec, read: () -> SaveReadResult,
        approval: CopyConflict? = null,
        originalRomName: String = ""
    ): CopyResult {
        if (!spec.supportsBatterySave) return CopyResult("No battery save for $id.")
        val name = target.file(id, originalRomName)
        val raw = when (val result = read()) {
            SaveReadResult.Missing -> return CopyResult("No save yet for $id.")
            is SaveReadResult.Failed -> return CopyResult("Cannot read local save for $id.", true)
            is SaveReadResult.Loaded -> result.bytes
        }
        val bytes = SaveTransferCodec.validateImport(raw, spec, name).getOrNull()?.sramBytes
        if (bytes == null || bytes.size !in SaveTransferCodec.VALID_SRAM_SIZES) {
            return CopyResult("Unexpected save size for $name.", true)
        }
        val key = "${target.tree}|$name"
        val hash = digest(bytes)
        return try {
            val ops = destination(target)
            val backup = RecoverableFileReplacer.bakName(name)
            if (!ops.exists(name) && ops.exists(backup)) {
                if (!ops.rename(backup, name)) throw IOException("Cannot recover previous copy")
            }
            val old = if (ops.exists(name)) checkNotNull(ops.read(name)) else null
            if (old != null && old.contentEquals(bytes)) {
                if (lastDigest(key) != hash) remember(key, hash)
                return CopyResult("$name is up to date.")
            }
            if (old != null) {
                val previous = digest(old)
                val conflict = CopyConflict(target, id, previous)
                if (previous != lastDigest(key) && approval != conflict) {
                    return CopyResult("$name differs in the copy folder.", true, conflict)
                }
            }

            // Never truncate an external file as a fallback for unsupported rename.
            // Recheck the original immediately before moving it out of the way.
            val finalName = name
            val temp = RecoverableFileReplacer.tmpName(name)
            val guarded = object : RecoverableFileOps by ops {
                override fun write(name: String, data: ByteArray) =
                    name == temp && ops.write(name, data)

                override fun rename(fromName: String, toName: String): Boolean {
                    if (fromName == finalName && (old == null || ops.read(finalName)?.contentEquals(old) != true)) {
                        return false
                    }
                    if (ops.exists(toName) || !ops.rename(fromName, toName)) return false
                    if (fromName != temp) return true
                    // A provider can accept a rename but return different bytes. Preserve
                    // the unexpected file separately so the replacer can restore the backup.
                    if (ops.read(finalName)?.contentEquals(bytes) == true) return true
                    val failed = "$finalName.unverified"
                    if (!ops.exists(failed)) ops.rename(finalName, failed)
                    return false
                }

                override fun delete(name: String) = name != finalName && ops.delete(name)
            }
            if (!RecoverableFileReplacer.write(guarded, name, bytes)) {
                return CopyResult("Could not verify $name. Check write and rename support, then retry.", true)
            }
            remember(key, hash)
            CopyResult("Copied $name.")
        } catch (_: Exception) {
            CopyResult("Cannot access $name. Reconnect the copy folder and retry.", true)
        }
    }
}

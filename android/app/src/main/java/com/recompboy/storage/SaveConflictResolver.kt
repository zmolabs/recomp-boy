package com.recompboy.storage

import java.security.MessageDigest

/**
 * [RecoverableFileOps] extended with last-modified timestamp lookup for save conflict display.
 */
interface TimestampedFileOps : RecoverableFileOps {
    fun lastModifiedMs(name: String): Long?
}

sealed class LocalSaveSnapshot {
    data object Missing : LocalSaveSnapshot()
    data class Loaded(val bytes: ByteArray, val lastModifiedMs: Long?) : LocalSaveSnapshot()
    data class Failed(val reason: String) : LocalSaveSnapshot()
}

enum class SaveConflictCause {
    EXTERNAL_ONLY,
    EXTERNAL_UPDATED,
    BOTH_CHANGED,
    FIRST_SYNC_CONFLICT
}

data class SaveVersionInfo(
    val sizeBytes: Int,
    val lastModifiedMs: Long?,
    val sha256: String,
    val validationError: String? = null,
    val trimmedRtcTrailerBytes: Int = 0
) {
    val shortFingerprint: String get() = sha256.take(8)
    val isValid: Boolean get() = validationError == null
}

data class SaveConflictDetails(
    val target: CopyTarget,
    val cartId: String,
    val cartTitle: String,
    val fileName: String,
    val cause: SaveConflictCause,
    val local: SaveVersionInfo?,
    val external: SaveVersionInfo,
    val originalRomName: String = ""
) {
    val localIsNewer: Boolean
        get() {
            val l = local?.lastModifiedMs ?: return false
            val e = external.lastModifiedMs ?: return false
            return l > 0L && e > 0L && (l - e) >= TIMESTAMP_NEWER_THRESHOLD_MS
        }

    val externalIsNewer: Boolean
        get() {
            val l = local?.lastModifiedMs ?: return false
            val e = external.lastModifiedMs ?: return false
            return l > 0L && e > 0L && (e - l) >= TIMESTAMP_NEWER_THRESHOLD_MS
        }

    fun toCopyConflict(): CopyConflict = CopyConflict(target, cartId, external.sha256)

    companion object {
        private const val TIMESTAMP_NEWER_THRESHOLD_MS = 1_000L
    }
}

sealed class SaveSyncState {
    data object Disabled : SaveSyncState()
    data object UnsupportedCart : SaveSyncState()
    data class Unavailable(val reason: String) : SaveSyncState()
    data object InSync : SaveSyncState()
    data object LocalAhead : SaveSyncState()
    data class Conflict(val details: SaveConflictDetails) : SaveSyncState()
}

sealed class SaveResolutionOutcome {
    data class Resolved(
        val message: String,
        val usedExternal: Boolean,
        val trimmedRtcTrailerBytes: Int = 0
    ) : SaveResolutionOutcome()

    data class RefreshedConflict(
        val details: SaveConflictDetails,
        val message: String
    ) : SaveResolutionOutcome()

    data class Failed(val message: String) : SaveResolutionOutcome()
}

/**
 * Pure-Kotlin Switch/Steam-style save sync inspector and conflict resolver between
 * local battery saves (`<cartId>.sav`) and the optional Save copies folder (`<cartId>.srm`/`.sav`).
 *
 * Guarantees:
 * - Never auto-imports external bytes without explicit user resolution.
 * - Never blocks gameplay when the Save copies folder is disabled or unavailable.
 * - Re-checks external SHA-256 before both overwrite and import (TOCTOU protection).
 * - Validates external SRAM bytes via [SaveTransferCodec] (including 44/48-byte RetroArch RTC
 *   trailer trimming) before touching local storage.
 */
class SaveConflictResolver(
    private val destination: (CopyTarget) -> TimestampedFileOps,
    private val lastDigest: (String) -> String?,
    private val remember: (String, String) -> Unit,
    private val copyService: SaveCopyService
) {
    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun inspect(
        target: CopyTarget?,
        cartId: String,
        cartTitle: String,
        spec: CartSaveSpec,
        readLocal: () -> LocalSaveSnapshot,
        originalRomName: String = ""
    ): SaveSyncState {
        if (target == null) return SaveSyncState.Disabled
        if (!spec.supportsBatterySave) return SaveSyncState.UnsupportedCart

        val local = readLocal()
        if (local is LocalSaveSnapshot.Failed) {
            return SaveSyncState.Unavailable(local.reason)
        }

        val name = try {
            target.file(cartId, originalRomName)
        } catch (e: Exception) {
            return SaveSyncState.Unavailable(e.message ?: "Invalid cartridge ID for save copy.")
        }

        val ops = try {
            destination(target)
        } catch (_: Exception) {
            return SaveSyncState.Unavailable("Cannot access Save copies folder.")
        }

        val extBytes: ByteArray?
        val extTs: Long?
        try {
            val backup = RecoverableFileReplacer.bakName(name)
            if (!ops.exists(name) && ops.exists(backup)) {
                if (!ops.rename(backup, name)) {
                    return SaveSyncState.Unavailable("Could not recover previous external save '$name'.")
                }
            }
            if (!ops.exists(name)) {
                return when (local) {
                    LocalSaveSnapshot.Missing -> SaveSyncState.InSync
                    is LocalSaveSnapshot.Loaded -> SaveSyncState.LocalAhead
                    is LocalSaveSnapshot.Failed -> SaveSyncState.Unavailable(local.reason)
                }
            }
            extBytes = ops.read(name)
                ?: return SaveSyncState.Unavailable("Could not read external save '$name'.")
            extTs = ops.lastModifiedMs(name)?.takeIf { it > 0L }
        } catch (_: Exception) {
            return SaveSyncState.Unavailable("Cannot access '$name' in Save copies folder.")
        }

        val key = "${target.tree}|$name"
        val recorded = lastDigest(key)
        val extSha = sha256Hex(extBytes)
        val validation = SaveTransferCodec.validateImport(extBytes, spec, name)
        val prepared = validation.getOrNull()
        val extInfo = SaveVersionInfo(
            sizeBytes = extBytes.size,
            lastModifiedMs = extTs,
            sha256 = extSha,
            validationError = validation.exceptionOrNull()?.message,
            trimmedRtcTrailerBytes = prepared?.trimmedRtcTrailerBytes ?: 0
        )

        if (local is LocalSaveSnapshot.Missing) {
            return SaveSyncState.Conflict(
                SaveConflictDetails(
                    target = target,
                    cartId = cartId,
                    cartTitle = cartTitle,
                    fileName = name,
                    cause = SaveConflictCause.EXTERNAL_ONLY,
                    local = null,
                    external = extInfo,
                    originalRomName = originalRomName
                )
            )
        }

        val loaded = local as LocalSaveSnapshot.Loaded
        val localBytes = loaded.bytes
        val localSha = sha256Hex(localBytes)

        // Exact raw match.
        if (extBytes.contentEquals(localBytes)) {
            if (recorded != extSha) remember(key, extSha)
            return SaveSyncState.InSync
        }

        // Previously accepted RTC-trailered external file whose trimmed SRAM matches local.
        if (prepared != null &&
            prepared.trimmedRtcTrailerBytes > 0 &&
            prepared.sramBytes.contentEquals(localBytes) &&
            recorded == extSha
        ) {
            return SaveSyncState.InSync
        }

        // Only local changed since last sync; external still matches last synced copy.
        if (recorded != null && extSha == recorded) {
            return SaveSyncState.LocalAhead
        }

        val cause = when {
            recorded == null -> SaveConflictCause.FIRST_SYNC_CONFLICT
            localSha == recorded -> SaveConflictCause.EXTERNAL_UPDATED
            else -> SaveConflictCause.BOTH_CHANGED
        }

        val localInfo = SaveVersionInfo(
            sizeBytes = localBytes.size,
            lastModifiedMs = loaded.lastModifiedMs?.takeIf { it > 0L },
            sha256 = localSha
        )

        return SaveSyncState.Conflict(
            SaveConflictDetails(
                target = target,
                cartId = cartId,
                cartTitle = cartTitle,
                fileName = name,
                cause = cause,
                local = localInfo,
                external = extInfo,
                originalRomName = originalRomName
            )
        )
    }

    fun resolveKeepLocal(
        details: SaveConflictDetails,
        spec: CartSaveSpec,
        readLocal: () -> LocalSaveSnapshot,
        onResolved: () -> Unit = {}
    ): SaveResolutionOutcome {
        if (details.local == null) {
            return SaveResolutionOutcome.Failed("No local save exists to copy.")
        }
        val result = copyService.publish(
            target = details.target,
            id = details.cartId,
            spec = spec,
            read = {
                when (val snap = readLocal()) {
                    LocalSaveSnapshot.Missing -> SaveReadResult.Missing
                    is LocalSaveSnapshot.Loaded -> SaveReadResult.Loaded(snap.bytes)
                    is LocalSaveSnapshot.Failed -> SaveReadResult.Failed(snap.reason)
                }
            },
            approval = details.toCopyConflict(),
            originalRomName = details.originalRomName
        )
        if (result.conflict != null) {
            return when (val refreshed = inspect(details.target, details.cartId, details.cartTitle, spec, readLocal, details.originalRomName)) {
                is SaveSyncState.Conflict -> SaveResolutionOutcome.RefreshedConflict(
                    refreshed.details,
                    "The external save changed while you were deciding. Review the updated versions."
                )
                SaveSyncState.InSync -> {
                    onResolved()
                    SaveResolutionOutcome.Resolved("Saves are already up to date.", usedExternal = false)
                }
                else -> SaveResolutionOutcome.Failed(result.message)
            }
        }
        if (result.failed) {
            return SaveResolutionOutcome.Failed(result.message)
        }
        onResolved()
        return SaveResolutionOutcome.Resolved(
            message = "Kept local save and updated ${details.fileName}.",
            usedExternal = false
        )
    }

    fun resolveUseExternal(
        details: SaveConflictDetails,
        spec: CartSaveSpec,
        readLocal: () -> LocalSaveSnapshot,
        writeLocal: (ByteArray) -> Boolean,
        onImported: () -> Unit = {}
    ): SaveResolutionOutcome {
        if (!details.external.isValid) {
            return SaveResolutionOutcome.Failed(
                details.external.validationError ?: "External save '${details.fileName}' is invalid."
            )
        }

        val name = details.fileName
        val extBytes = try {
            val ops = destination(details.target)
            if (!ops.exists(name)) {
                return SaveResolutionOutcome.Failed("External save '$name' is no longer present.")
            }
            ops.read(name) ?: return SaveResolutionOutcome.Failed("Could not read external save '$name'.")
        } catch (_: Exception) {
            return SaveResolutionOutcome.Failed("Cannot access '$name' in Save copies folder.")
        }

        val currentSha = sha256Hex(extBytes)
        if (currentSha != details.external.sha256) {
            return when (val refreshed = inspect(details.target, details.cartId, details.cartTitle, spec, readLocal, details.originalRomName)) {
                is SaveSyncState.Conflict -> SaveResolutionOutcome.RefreshedConflict(
                    refreshed.details,
                    "The external save changed while you were deciding. Review the updated versions."
                )
                SaveSyncState.InSync -> {
                    onImported()
                    SaveResolutionOutcome.Resolved("Saves are already up to date.", usedExternal = false)
                }
                else -> SaveResolutionOutcome.Failed("External save '$name' changed and could not be verified.")
            }
        }

        val prepared = SaveTransferCodec.validateImport(extBytes, spec, name).getOrElse { err ->
            return SaveResolutionOutcome.Failed(err.message ?: "External save '$name' is invalid.")
        }

        val wrote = try {
            writeLocal(prepared.sramBytes)
        } catch (_: Exception) {
            false
        }
        if (!wrote) {
            return SaveResolutionOutcome.Failed(
                "Could not write local save for ${details.cartTitle}. Existing local save was preserved."
            )
        }

        remember("${details.target.tree}|$name", currentSha)
        onImported()

        val message = if (prepared.trimmedRtcTrailerBytes > 0) {
            "Loaded external save (trimmed ${prepared.trimmedRtcTrailerBytes} B RTC trailer)."
        } else {
            "Loaded external save (${SaveTransferCodec.formatByteSize(prepared.sramBytes.size)})."
        }
        return SaveResolutionOutcome.Resolved(
            message = message,
            usedExternal = true,
            trimmedRtcTrailerBytes = prepared.trimmedRtcTrailerBytes
        )
    }
}

package com.recompboy.storage

import java.nio.ByteBuffer
import java.security.MessageDigest

/** A private, versioned envelope around the unmodified native snapshot. */
class AutoResumeStore(private val files: RecoverableFileOps) {
    companion object {
        const val MAX_RECORD = 4 * 1024 * 1024
        private const val VERSION = 1
        private const val HASH_SIZE = 32
        private const val HEADER = 4 + 8 + HASH_SIZE * 2
    }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun name(id: String) = hash(id.toByteArray()).joinToString("") { "%02x".format(it) } + ".resume"
    private fun battery(bytes: ByteArray?) = bytes?.let(::hash) ?: ByteArray(HASH_SIZE)

    fun invalidate(id: String) {
        val file = name(id)
        RecoverableFileReplacer.delete(files, "$file.previous")
        RecoverableFileReplacer.delete(files, file)
    }

    internal fun discardRejectedPrimary(id: String) {
        RecoverableFileReplacer.delete(files, name(id))
    }

    private fun intact(record: ByteArray): Boolean {
        if (record.size !in (HEADER + HASH_SIZE + 1)..MAX_RECORD) return false
        val end = record.size - HASH_SIZE
        return hash(record.copyOf(end)).contentEquals(record.copyOfRange(end, record.size))
    }

    fun save(id: String, rom: String, epoch: Long, ram: ByteArray?, snapshot: ByteArray) {
        require(snapshot.size in 1..(MAX_RECORD - HEADER - HASH_SIZE))
        val buffer = ByteBuffer.allocate(HEADER + snapshot.size + HASH_SIZE)
        buffer.putInt(VERSION).putLong(epoch).put(hash(rom.toByteArray())).put(battery(ram)).put(snapshot)
        buffer.put(hash(buffer.array().copyOf(buffer.position())))
        val file = name(id)
        val old = RecoverableFileReplacer.read(files, file)
        if (old != null && intact(old)) {
            if (old.contentEquals(buffer.array())) return
            // The replacer's .bak is temporary. Keep one verified generation after promotion.
            check(RecoverableFileReplacer.write(files, "$file.previous", old))
        }
        check(RecoverableFileReplacer.write(files, file, buffer.array()))
    }

    class BatteryChanged : Exception()

    fun load(id: String, rom: String, epoch: Long, previous: Boolean = false, readRam: () -> ByteArray?): ByteArray? {
        val file = name(id) + if (previous) ".previous" else ""
        if (!RecoverableFileReplacer.exists(files, file)) return null
        val record = checkNotNull(RecoverableFileReplacer.read(files, file))
        require(intact(record))
        val buffer = ByteBuffer.wrap(record)
        require(buffer.int == VERSION)
        if (buffer.long != epoch) {
            invalidate(id)
            return null
        }
        require(ByteArray(HASH_SIZE).also { buffer.get(it) }.contentEquals(hash(rom.toByteArray())))
        if (!ByteArray(HASH_SIZE).also { buffer.get(it) }.contentEquals(battery(readRam()))) {
            throw BatteryChanged()
        }
        return record.copyOfRange(HEADER, record.size - HASH_SIZE)
    }
}

/** One instance per loaded cart. Callers serialize publication with cart changes and teardown. */
class AutoResumeSession(
    private val store: AutoResumeStore,
    private val id: String,
    private val rom: String,
    private val epoch: Long,
    val enabled: Boolean,
    private val readRam: () -> ByteArray?
) {
    private var started = false

    fun start(fresh: Boolean, restore: (ByteArray) -> String?): String? {
        if (started) return null
        started = true
        if (fresh || !enabled) {
            store.invalidate(id)
            return null
        }
        var failure: String? = null
        for (previous in listOf(false, true)) {
            try {
                val state = store.load(id, rom, epoch, previous, readRam) ?: continue
                if (restore(state) == null) {
                    if (!previous) return null
                    // Never rotate a rejected primary over the known-good fallback.
                    store.discardRejectedPrimary(id)
                    return "Recovered the previous automatic checkpoint."
                }
                failure = "Resume state incompatible. Started normally."
            } catch (_: AutoResumeStore.BatteryChanged) {
                // Never roll back a newer battery save to match an older snapshot.
                failure = "Battery save changed. Started from the battery save."
                break
            } catch (_: java.io.IOException) {
                return "Could not check the battery save. Resume skipped."
            } catch (_: Exception) {
                failure = "Resume state unreadable. Started normally."
            }
        }
        if (failure != null) store.invalidate(id)
        return failure
    }

    fun checkpoint(capture: () -> ByteArray?): String? {
        if (!enabled) return null
        return try {
            val snapshot = checkNotNull(capture())
            store.save(id, rom, epoch, readRam(), snapshot)
            null
        } catch (_: Exception) {
            // Preserve the previous verified record. Its battery fingerprint is checked on load.
            "Could not save the resume state."
        }
    }

    fun quit(flush: () -> Boolean, capture: () -> ByteArray?): String? {
        if (!runCatching(flush).getOrDefault(false)) return "Battery save failed. Auto resume skipped."
        return checkpoint(capture)
    }
}

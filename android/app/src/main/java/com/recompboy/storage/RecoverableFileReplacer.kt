package com.recompboy.storage

/**
 * Injectable single-directory file operations for recoverable atomic file replacement.
 * Pure Kotlin so recovery behavior can be tested on the JVM without Android framework classes.
 */
interface RecoverableFileOps {
    /** Returns true if a file named [name] currently exists. */
    fun exists(name: String): Boolean

    /** Reads all bytes of [name], or null if missing or unreadable. */
    fun read(name: String): ByteArray?

    /**
     * Opens, writes all [data], flushes/syncs, and closes [name] (replacing prior contents).
     * Returns true only when open, write, flush/sync, and close all succeed.
     */
    fun write(name: String, data: ByteArray): Boolean

    /**
     * Renames [fromName] to [toName] within the same directory.
     * Returns false when rename is rejected or unsupported by the provider.
     */
    fun rename(fromName: String, toName: String): Boolean

    /** Deletes [name] if present. Returns true if deleted or already absent. */
    fun delete(name: String): Boolean
}

/**
 * Single-file stage-verify-backup-promote-verify replacement protocol.
 *
 * - Stages new bytes to `<name>.tmp` and verifies read-back before modifying `<name>`.
 * - Retains a verified copy of the previous `<name>` in `<name>.bak` until the final
 *   `<name>` reads back identically to the new bytes.
 * - Cleans up `<name>.tmp` and `<name>.bak` only after the final file is verified.
 * - Ignores leftover `<name>.tmp` files on read/exists and recovers from `<name>.bak`
 *   when `<name>` is missing (e.g., interrupted replacement followed by restart).
 */
object RecoverableFileReplacer {
    const val TMP_SUFFIX = ".tmp"
    const val BAK_SUFFIX = ".bak"

    fun tmpName(fileName: String): String = "$fileName$TMP_SUFFIX"
    fun bakName(fileName: String): String = "$fileName$BAK_SUFFIX"

    fun write(ops: RecoverableFileOps, fileName: String, data: ByteArray): Boolean {
        val tmp = tmpName(fileName)
        val bak = bakName(fileName)

        // Remove any stale temp file from an earlier interrupted attempt.
        if (safeExists(ops, tmp)) {
            safeDelete(ops, tmp)
        }

        // 1. Stage new bytes to <name>.tmp and verify before touching final or backup.
        if (!safeWrite(ops, tmp, data) || !verify(ops, tmp, data)) {
            safeDelete(ops, tmp)
            return false
        }

        // 2. If a final file exists, create and verify <name>.bak before replacing it.
        val hasExisting = safeExists(ops, fileName)
        val existingBytes = if (hasExisting) safeRead(ops, fileName) else null
        if (hasExisting) {
            if (existingBytes == null) {
                // Existing final cannot be read to verify backup; abort rather than risk losing it.
                safeDelete(ops, tmp)
                return false
            }

            if (safeExists(ops, bak)) {
                safeDelete(ops, bak)
            }

            val renamedToBak = safeRename(ops, fileName, bak)
            val bakReady = if (renamedToBak) {
                verify(ops, bak, existingBytes)
            } else {
                safeWrite(ops, bak, existingBytes) && verify(ops, bak, existingBytes)
            }

            if (!bakReady) {
                if (renamedToBak && !safeExists(ops, fileName) && safeExists(ops, bak)) {
                    safeRename(ops, bak, fileName)
                }
                safeDelete(ops, tmp)
                return false
            }
        }

        // 3. Promote <name>.tmp -> <name> and verify final read-back.
        val promoted = if (!safeExists(ops, fileName)) {
            val renamed = safeRename(ops, tmp, fileName)
            if (renamed) {
                verify(ops, fileName, data)
            } else {
                // Provider rejected rename: write directly into final slot while .bak is intact.
                safeWrite(ops, fileName, data) && verify(ops, fileName, data)
            }
        } else {
            // Provider rejected renaming existing -> .bak, so overwrite final directly with verified .bak.
            safeWrite(ops, fileName, data) && verify(ops, fileName, data)
        }

        if (!promoted) {
            if (existingBytes != null) {
                if (!verify(ops, fileName, existingBytes)) {
                    if (!safeExists(ops, fileName) && safeExists(ops, bak)) {
                        safeRename(ops, bak, fileName)
                    }
                    if (!verify(ops, fileName, existingBytes)) {
                        safeWrite(ops, fileName, existingBytes)
                    }
                }
            } else if (safeExists(ops, fileName)) {
                // Never leave an unverified first-write final file behind.
                safeDelete(ops, fileName)
            }
            safeDelete(ops, tmp)
            return false
        }

        // 4. Final file verified; clean up any leftover temp and backup files.
        if (safeExists(ops, tmp)) {
            safeDelete(ops, tmp)
        }
        if (safeExists(ops, bak)) {
            safeDelete(ops, bak)
        }
        return true
    }

    /**
     * Reads [fileName], falling back to `<name>.bak` if `<name>` is missing (e.g., after restart).
     * Never reads `<name>.tmp`. Best-effort restores `<name>` when recovering from `<name>.bak`.
     */
    fun read(ops: RecoverableFileOps, fileName: String): ByteArray? {
        val bak = bakName(fileName)
        if (safeExists(ops, fileName)) {
            val current = safeRead(ops, fileName)
            if (current != null) return current
        }
        if (safeExists(ops, bak)) {
            val backup = safeRead(ops, bak)
            if (backup != null) {
                if (!safeExists(ops, fileName)) {
                    if (!safeRename(ops, bak, fileName)) {
                        if (safeWrite(ops, fileName, backup) && verify(ops, fileName, backup)) {
                            safeDelete(ops, bak)
                        }
                    }
                }
                return backup
            }
        }
        return null
    }

    /**
     * Returns true if [fileName] exists directly or has a recoverable `<name>.bak`.
     * Leftover `<name>.tmp` files alone do not count as an existing file.
     */
    fun exists(ops: RecoverableFileOps, fileName: String): Boolean {
        val bak = bakName(fileName)
        return safeExists(ops, fileName) || safeExists(ops, bak)
    }

    /**
     * Deletes [fileName] along with any `<name>.tmp` and `<name>.bak` files.
     * Used to hide stale previews when a state slot is saved without a valid thumbnail.
     */
    fun delete(ops: RecoverableFileOps, fileName: String) {
        safeDelete(ops, fileName)
        safeDelete(ops, tmpName(fileName))
        safeDelete(ops, bakName(fileName))
    }

    private fun verify(ops: RecoverableFileOps, name: String, expected: ByteArray): Boolean {
        val actual = safeRead(ops, name) ?: return false
        return actual.contentEquals(expected)
    }

    private fun safeExists(ops: RecoverableFileOps, name: String): Boolean =
        try { ops.exists(name) } catch (_: Exception) { false }

    private fun safeRead(ops: RecoverableFileOps, name: String): ByteArray? =
        try { ops.read(name) } catch (_: Exception) { null }

    private fun safeWrite(ops: RecoverableFileOps, name: String, data: ByteArray): Boolean =
        try { ops.write(name, data) } catch (_: Exception) { false }

    private fun safeRename(ops: RecoverableFileOps, fromName: String, toName: String): Boolean =
        try { ops.rename(fromName, toName) } catch (_: Exception) { false }

    private fun safeDelete(ops: RecoverableFileOps, name: String): Boolean =
        try { ops.delete(name) } catch (_: Exception) { false }
}

/**
 * Coordinates recoverable state-slot replacement and preview handling for one cart directory.
 * State bytes remain authoritative when thumbnail generation or PNG writing fails; stale previews
 * are deleted so an old screenshot is never displayed with a newer state.
 */
object StateSlotStorage {
    fun stateFileName(slot: Int): String = "slot_$slot.rbstate"
    fun previewFileName(slot: Int): String = "slot_$slot.png"

    fun write(
        ops: RecoverableFileOps,
        slot: Int,
        stateBytes: ByteArray,
        thumbPngBytes: ByteArray?
    ): Boolean {
        val stateName = stateFileName(slot)
        val pngName = previewFileName(slot)
        val ok = RecoverableFileReplacer.write(ops, stateName, stateBytes)
        if (!ok) return false

        if (thumbPngBytes != null) {
            val pngOk = RecoverableFileReplacer.write(ops, pngName, thumbPngBytes)
            if (!pngOk) {
                RecoverableFileReplacer.delete(ops, pngName)
            }
        } else {
            RecoverableFileReplacer.delete(ops, pngName)
        }
        return true
    }

    fun read(ops: RecoverableFileOps, slot: Int): ByteArray? =
        RecoverableFileReplacer.read(ops, stateFileName(slot))

    fun has(ops: RecoverableFileOps, slot: Int): Boolean =
        RecoverableFileReplacer.exists(ops, stateFileName(slot))

    fun readPreview(ops: RecoverableFileOps, slot: Int): ByteArray? =
        RecoverableFileReplacer.read(ops, previewFileName(slot))
}

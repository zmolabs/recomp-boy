package com.recompboy

import com.recompboy.storage.RecoverableFileOps
import com.recompboy.storage.RecoverableFileReplacer
import com.recompboy.storage.StateSlotStorage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for WP03 (12.09, 12.10, 12.11):
 * recoverable single-file replacement, state-slot protection, and .sav/.rtc recovery.
 */
class SaveRecoveryTest {

    private class InMemoryFileOps : RecoverableFileOps {
        val files = linkedMapOf<String, ByteArray>()

        var failOpen: ((name: String) -> Boolean)? = null
        var failWrite: ((name: String) -> Boolean)? = null
        var shortWriteBytes: ((name: String, data: ByteArray) -> Int?)? = null
        var failClose: ((name: String) -> Boolean)? = null
        var failRename: ((from: String, to: String) -> Boolean)? = null
        var corruptRead: ((name: String, data: ByteArray) -> ByteArray?)? = null
        var failRead: ((name: String) -> Boolean)? = null
        var rejectAllRenames: Boolean = false

        override fun exists(name: String): Boolean = files.containsKey(name)

        override fun read(name: String): ByteArray? {
            if (failRead?.invoke(name) == true) return null
            val bytes = files[name] ?: return null
            val corrupted = corruptRead?.invoke(name, bytes)
            return (corrupted ?: bytes).copyOf()
        }

        override fun write(name: String, data: ByteArray): Boolean {
            if (failOpen?.invoke(name) == true) return false
            if (failWrite?.invoke(name) == true) return false

            val truncatedLen = shortWriteBytes?.invoke(name, data)
            files[name] = if (truncatedLen != null) {
                data.copyOf(truncatedLen.coerceIn(0, data.size))
            } else {
                data.copyOf()
            }

            if (failClose?.invoke(name) == true) return false
            return true
        }

        override fun rename(fromName: String, toName: String): Boolean {
            if (rejectAllRenames) return false
            if (failRename?.invoke(fromName, toName) == true) return false
            val bytes = files.remove(fromName) ?: return false
            files[toName] = bytes
            return true
        }

        override fun delete(name: String): Boolean {
            files.remove(name)
            return true
        }

        fun clearFaults() {
            failOpen = null
            failWrite = null
            shortWriteBytes = null
            failClose = null
            failRename = null
            corruptRead = null
            failRead = null
            rejectAllRenames = false
        }
    }

    // ---- 12.09: Recoverable single-file replacement ----

    @Test
    fun replaceFirstWriteAndOverwriteCleanUpTempAndBackup() {
        val ops = InMemoryFileOps()
        val first = "first-payload".toByteArray()
        val second = "second-payload-longer".toByteArray()

        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", first))
        assertArrayEquals(first, RecoverableFileReplacer.read(ops, "data.bin"))
        assertEquals(setOf("data.bin"), ops.files.keys)

        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", second))
        assertArrayEquals(second, RecoverableFileReplacer.read(ops, "data.bin"))
        assertEquals(setOf("data.bin"), ops.files.keys)
    }

    @Test
    fun failOpenLeavesOldBytesRecoverable() {
        val ops = InMemoryFileOps()
        val oldBytes = "old-good".toByteArray()
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", oldBytes))

        ops.failOpen = { it.endsWith(".tmp") }
        assertFalse(RecoverableFileReplacer.write(ops, "data.bin", "new-bad".toByteArray()))
        assertArrayEquals(oldBytes, RecoverableFileReplacer.read(ops, "data.bin"))
        assertFalse(ops.exists("data.bin.tmp"))
    }

    @Test
    fun failWriteLeavesOldBytesRecoverable() {
        val ops = InMemoryFileOps()
        val oldBytes = "old-good".toByteArray()
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", oldBytes))

        ops.failWrite = { it.endsWith(".tmp") }
        assertFalse(RecoverableFileReplacer.write(ops, "data.bin", "new-bad".toByteArray()))
        assertArrayEquals(oldBytes, RecoverableFileReplacer.read(ops, "data.bin"))
        assertFalse(ops.exists("data.bin.tmp"))
    }

    @Test
    fun failCloseLeavesOldBytesRecoverable() {
        val ops = InMemoryFileOps()
        val oldBytes = "old-good".toByteArray()
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", oldBytes))

        ops.failClose = { it.endsWith(".tmp") }
        assertFalse(RecoverableFileReplacer.write(ops, "data.bin", "new-bad".toByteArray()))
        assertArrayEquals(oldBytes, RecoverableFileReplacer.read(ops, "data.bin"))
        assertFalse(ops.exists("data.bin.tmp"))
    }

    @Test
    fun failVerifyStagedBytesLeavesOldBytesRecoverable() {
        val ops = InMemoryFileOps()
        val oldBytes = "old-good".toByteArray()
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", oldBytes))

        // Provider reports write succeeded, but read-back of .tmp returns altered bytes.
        ops.corruptRead = { name, data ->
            if (name == "data.bin.tmp") ByteArray(data.size) { 0x55 } else null
        }
        assertFalse(RecoverableFileReplacer.write(ops, "data.bin", "new-bad".toByteArray()))
        assertArrayEquals(oldBytes, RecoverableFileReplacer.read(ops, "data.bin"))
        assertFalse(ops.exists("data.bin.tmp"))
    }

    @Test
    fun failRenameToBackupFallsBackAndSucceeds() {
        val ops = InMemoryFileOps()
        val oldBytes = "old-good".toByteArray()
        val newBytes = "new-good".toByteArray()
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", oldBytes))

        ops.failRename = { from, to -> from == "data.bin" && to == "data.bin.bak" }
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", newBytes))
        assertArrayEquals(newBytes, RecoverableFileReplacer.read(ops, "data.bin"))
        assertEquals(setOf("data.bin"), ops.files.keys)
    }

    @Test
    fun failRenameToFinalFallsBackAndSucceeds() {
        val ops = InMemoryFileOps()
        val oldBytes = "old-good".toByteArray()
        val newBytes = "new-good".toByteArray()
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", oldBytes))

        ops.failRename = { from, to -> from == "data.bin.tmp" && to == "data.bin" }
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", newBytes))
        assertArrayEquals(newBytes, RecoverableFileReplacer.read(ops, "data.bin"))
        assertEquals(setOf("data.bin"), ops.files.keys)
    }

    @Test
    fun failRenameAndDirectOverwriteRestoresOldBytes() {
        val ops = InMemoryFileOps()
        val oldBytes = "old-good".toByteArray()
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", oldBytes))

        ops.rejectAllRenames = true
        ops.failWrite = { it == "data.bin" }
        assertFalse(RecoverableFileReplacer.write(ops, "data.bin", "new-bad".toByteArray()))
        ops.clearFaults()

        assertArrayEquals(oldBytes, RecoverableFileReplacer.read(ops, "data.bin"))
    }

    @Test
    fun failVerifyFinalRestoresOldBytes() {
        val ops = InMemoryFileOps()
        val oldBytes = "old-good".toByteArray()
        val newBytes = "new-bad".toByteArray()
        assertTrue(RecoverableFileReplacer.write(ops, "data.bin", oldBytes))

        var corruptedFinalOnce = false
        ops.corruptRead = { name, data ->
            if (name == "data.bin" && !corruptedFinalOnce && data.contentEquals(newBytes)) {
                corruptedFinalOnce = true
                ByteArray(data.size) { 0xEE.toByte() }
            } else {
                null
            }
        }

        assertFalse(RecoverableFileReplacer.write(ops, "data.bin", newBytes))
        assertArrayEquals(oldBytes, RecoverableFileReplacer.read(ops, "data.bin"))
    }

    @Test
    fun restartWithMissingFinalRecoversValidBackup() {
        val ops = InMemoryFileOps()
        val oldBytes = "backup-bytes".toByteArray()
        ops.files["data.bin.bak"] = oldBytes.copyOf()

        assertTrue(RecoverableFileReplacer.exists(ops, "data.bin"))
        assertArrayEquals(oldBytes, RecoverableFileReplacer.read(ops, "data.bin"))
        // Restored into final file slot.
        assertTrue(ops.exists("data.bin"))
    }

    @Test
    fun restartWithOnlyLeftoverTempReportsMissing() {
        val ops = InMemoryFileOps()
        ops.files["data.bin.tmp"] = "partial".toByteArray()

        assertFalse(RecoverableFileReplacer.exists(ops, "data.bin"))
        assertNull(RecoverableFileReplacer.read(ops, "data.bin"))
    }

    // ---- 12.10: State slots ----

    @Test
    fun stateSlotFirstWriteAndOverwrite() {
        val ops = InMemoryFileOps()
        val state1 = "state-v1".toByteArray()
        val png1 = "png-v1".toByteArray()
        val state2 = "state-v2".toByteArray()
        val png2 = "png-v2".toByteArray()

        assertFalse(StateSlotStorage.has(ops, 0))
        assertNull(StateSlotStorage.read(ops, 0))

        assertTrue(StateSlotStorage.write(ops, 0, state1, png1))
        assertTrue(StateSlotStorage.has(ops, 0))
        assertArrayEquals(state1, StateSlotStorage.read(ops, 0))
        assertArrayEquals(png1, StateSlotStorage.readPreview(ops, 0))

        assertTrue(StateSlotStorage.write(ops, 0, state2, png2))
        assertArrayEquals(state2, StateSlotStorage.read(ops, 0))
        assertArrayEquals(png2, StateSlotStorage.readPreview(ops, 0))
    }

    @Test
    fun stateSlotFailedOverwritePreservesOldStateAndPreview() {
        val ops = InMemoryFileOps()
        val state1 = "state-v1".toByteArray()
        val png1 = "png-v1".toByteArray()
        assertTrue(StateSlotStorage.write(ops, 1, state1, png1))

        ops.shortWriteBytes = { name, _ ->
            if (name == "slot_1.rbstate.tmp") 2 else null
        }
        assertFalse(StateSlotStorage.write(ops, 1, "state-v2".toByteArray(), "png-v2".toByteArray()))
        assertTrue(StateSlotStorage.has(ops, 1))
        assertArrayEquals(state1, StateSlotStorage.read(ops, 1))
        assertArrayEquals(png1, StateSlotStorage.readPreview(ops, 1))
    }

    @Test
    fun stateSlotMissingPngKeepsStateAndHidesStalePreview() {
        val ops = InMemoryFileOps()
        val state1 = "state-v1".toByteArray()
        val png1 = "png-v1".toByteArray()
        val state2 = "state-v2".toByteArray()

        assertTrue(StateSlotStorage.write(ops, 2, state1, png1))
        assertNotNull(StateSlotStorage.readPreview(ops, 2))

        // Overwrite with null PNG: state succeeds and stale preview is removed.
        assertTrue(StateSlotStorage.write(ops, 2, state2, null))
        assertArrayEquals(state2, StateSlotStorage.read(ops, 2))
        assertNull(StateSlotStorage.readPreview(ops, 2))
    }

    @Test
    fun stateSlotPngWriteFailureKeepsStateAndHidesStalePreview() {
        val ops = InMemoryFileOps()
        assertTrue(StateSlotStorage.write(ops, 3, "state-v1".toByteArray(), "png-v1".toByteArray()))

        ops.failWrite = { it.startsWith("slot_3.png") }
        val state2 = "state-v2".toByteArray()
        assertTrue(StateSlotStorage.write(ops, 3, state2, "png-v2".toByteArray()))
        assertArrayEquals(state2, StateSlotStorage.read(ops, 3))
        assertNull(StateSlotStorage.readPreview(ops, 3))
    }

    @Test
    fun stateSlotHasAndReadAgreeAfterInterruptedReplacement() {
        val ops = InMemoryFileOps()
        val backupState = "backup-state".toByteArray()
        ops.files["slot_4.rbstate.bak"] = backupState.copyOf()
        ops.files["slot_5.rbstate.tmp"] = "incomplete-temp".toByteArray()

        assertTrue(StateSlotStorage.has(ops, 4))
        assertArrayEquals(backupState, StateSlotStorage.read(ops, 4))

        assertFalse(StateSlotStorage.has(ops, 5))
        assertNull(StateSlotStorage.read(ops, 5))
    }

    @Test
    fun stateSlotIsolationAcrossTwoSlotsAndCarts() {
        val cartA = InMemoryFileOps()
        val cartB = InMemoryFileOps()

        assertTrue(StateSlotStorage.write(cartA, 0, "A0".toByteArray(), "pA0".toByteArray()))
        assertTrue(StateSlotStorage.write(cartA, 1, "A1".toByteArray(), "pA1".toByteArray()))
        assertTrue(StateSlotStorage.write(cartB, 0, "B0".toByteArray(), "pB0".toByteArray()))
        assertTrue(StateSlotStorage.write(cartB, 1, "B1".toByteArray(), "pB1".toByteArray()))

        // Fail overwrite on cart A slot 0 only.
        cartA.failClose = { it == "slot_0.rbstate.tmp" }
        assertFalse(StateSlotStorage.write(cartA, 0, "A0-bad".toByteArray(), null))
        cartA.clearFaults()

        assertArrayEquals("A0".toByteArray(), StateSlotStorage.read(cartA, 0))
        assertArrayEquals("A1".toByteArray(), StateSlotStorage.read(cartA, 1))
        assertArrayEquals("B0".toByteArray(), StateSlotStorage.read(cartB, 0))
        assertArrayEquals("B1".toByteArray(), StateSlotStorage.read(cartB, 1))
    }

    // ---- 12.11: Battery (.sav) and RTC (.rtc) files ----

    @Test
    fun savProviderRejectsRenameShortWriteAndLeftoverTmp() {
        verifySaveExtensionRecovery("game_a.sav")
    }

    @Test
    fun rtcProviderRejectsRenameShortWriteAndLeftoverTmp() {
        verifySaveExtensionRecovery("game_a.rtc")
    }

    private fun verifySaveExtensionRecovery(fileName: String) {
        val ops = InMemoryFileOps()
        val goodV1 = ByteArray(48) { (it + 1).toByte() }
        val goodV2 = ByteArray(48) { (it + 0x20).toByte() }
        val badShort = ByteArray(48) { 0x7F }

        // Seed leftover temp file before first good write.
        ops.files["$fileName.tmp"] = "stale-tmp".toByteArray()
        ops.rejectAllRenames = true

        assertTrue(RecoverableFileReplacer.write(ops, fileName, goodV1))
        assertArrayEquals(goodV1, RecoverableFileReplacer.read(ops, fileName))
        assertFalse(ops.exists("$fileName.tmp"))

        // Short write during overwrite must fail and preserve goodV1.
        ops.shortWriteBytes = { name, _ -> if (name == "$fileName.tmp") 12 else null }
        assertFalse(RecoverableFileReplacer.write(ops, fileName, badShort))
        ops.clearFaults()
        ops.rejectAllRenames = true
        assertArrayEquals(goodV1, RecoverableFileReplacer.read(ops, fileName))

        // Subsequent valid write succeeds even with rename rejected.
        assertTrue(RecoverableFileReplacer.write(ops, fileName, goodV2))
        assertArrayEquals(goodV2, RecoverableFileReplacer.read(ops, fileName))
        assertEquals(setOf(fileName), ops.files.keys)

        // Simulate restart with missing final and valid backup.
        ops.files.remove(fileName)
        ops.files["$fileName.bak"] = goodV2.copyOf()
        ops.files["$fileName.tmp"] = "crash-garbage".toByteArray()
        assertArrayEquals(goodV2, RecoverableFileReplacer.read(ops, fileName))
    }

    @Test
    fun savAndRtcRemainIsolated() {
        val ops = InMemoryFileOps()
        val savBytes = ByteArray(32) { 0x11 }
        val rtcBytes = ByteArray(48) { 0x22 }

        assertTrue(RecoverableFileReplacer.write(ops, "cart_x.sav", savBytes))
        assertTrue(RecoverableFileReplacer.write(ops, "cart_x.rtc", rtcBytes))

        ops.failWrite = { it.startsWith("cart_x.rtc") }
        assertFalse(RecoverableFileReplacer.write(ops, "cart_x.rtc", ByteArray(48) { 0x99.toByte() }))

        assertArrayEquals(savBytes, RecoverableFileReplacer.read(ops, "cart_x.sav"))
        assertArrayEquals(rtcBytes, RecoverableFileReplacer.read(ops, "cart_x.rtc"))
    }
}

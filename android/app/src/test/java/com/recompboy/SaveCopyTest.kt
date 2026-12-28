package com.recompboy

import com.recompboy.storage.*
import org.junit.Assert.*
import org.junit.Test

class SaveCopyTest {
    private class Provider : RecoverableFileOps {
        val files = mutableMapOf<String, ByteArray>()
        var writes = 0
        var shortWrite = false
        var rejectRename = false
        var rejectPromotion = false
        var corruptPromotion = false
        var onStage: () -> Unit = {}
        override fun exists(name: String) = name in files
        override fun read(name: String) = files[name]?.copyOf()
        override fun write(name: String, data: ByteArray): Boolean {
            check(name.endsWith(".tmp"))
            writes++
            files[name] = data.copyOf(if (shortWrite) 1 else data.size)
            onStage()
            return true
        }
        override fun rename(fromName: String, toName: String): Boolean {
            if (rejectRename || rejectPromotion && fromName.endsWith(".tmp")) return false
            files[toName] = files.remove(fromName) ?: return false
            if (corruptPromotion && fromName.endsWith(".tmp")) files[toName] = byteArrayOf(0)
            return true
        }
        override fun delete(name: String): Boolean {
            files.remove(name)
            return true
        }
    }

    private val folder = Provider()
    private val other = Provider()
    private val target = CopyTarget("first", "srm")
    private val spec = CartSaveSpec(true, false, 8192)
    private val digests = mutableMapOf<String, String>()
    private var revoked = false
    private val service = SaveCopyService(
        { if (revoked) throw SecurityException() else if (it.tree == "first") folder else other },
        { digests[it] }, { key, value -> digests[key] = value }
    )
    private val original = ByteArray(8192) { it.toByte() }
    private val newer = ByteArray(8192) { 2 }
    private val remote = ByteArray(8192) { 3 }
    private val name = "cart.srm"
    private fun copy(bytes: ByteArray = original, dest: CopyTarget = target, approval: CopyConflict? = null) =
        service.publish(dest, "cart", spec, { SaveReadResult.Loaded(bytes) }, approval)

    @Test fun formatChangeKeepsOldCopyAndDuplicateEventsSkipWrites() {
        assertFalse(copy().failed)
        assertFalse(copy().failed)
        assertEquals(1, folder.writes)
        assertFalse(copy(newer, target.copy(extension = "sav")).failed)
        assertArrayEquals(original, folder.files[name])
        assertArrayEquals(newer, folder.files["cart.sav"])
        assertEquals(2, digests.size)
    }

    @Test fun firstUseRequiresConsentAndChecksAgainBeforeOverwrite() {
        folder.files[name] = remote
        val conflict = checkNotNull(copy().conflict)
        assertEquals(0, folder.writes)
        folder.files[name] = newer
        val changed = checkNotNull(copy(approval = conflict).conflict)
        assertArrayEquals(newer, folder.files[name])
        assertFalse(copy(approval = changed).failed)
        assertArrayEquals(original, folder.files[name])
    }

    @Test fun independentHistoryPerTreeAndExtension() {
        copy()
        other.files[name] = original
        folder.files["cart.sav"] = original
        assertNotNull(copy(newer, target.copy(tree = "second")).conflict)
        assertNotNull(copy(newer, target.copy(extension = "sav")).conflict)
        assertFalse(copy(newer).failed)
        assertArrayEquals(newer, folder.files[name])
        assertArrayEquals(original, other.files[name])
    }

    @Test fun remoteEditBlocksAutomaticCopyUntilImportedOrApproved() {
        copy()
        folder.files[name] = remote
        assertNotNull(copy(newer).conflict)
        assertArrayEquals(remote, folder.files[name])
        assertFalse(copy(remote).failed)
        assertEquals(1, folder.writes)
        assertFalse(copy(newer).failed)
        assertArrayEquals(newer, folder.files[name])
    }

    @Test fun remoteEditDuringStagingIsPreserved() {
        copy()
        folder.onStage = { folder.files[name] = remote }
        assertTrue(copy(newer).failed)
        assertArrayEquals(remote, folder.files[name])
        assertNotNull(copy(newer).conflict)
    }

    @Test fun shortWriteAndFailedRenamesPreserveOriginalAndHistory() {
        copy()
        val before = digests.toMap()
        folder.shortWrite = true
        assertTrue(copy(newer).failed)
        assertArrayEquals(original, folder.files[name])
        folder.shortWrite = false
        folder.rejectRename = true
        assertTrue(copy(newer).failed)
        assertArrayEquals(original, folder.files[name])
        folder.rejectRename = false
        folder.rejectPromotion = true
        assertTrue(copy(newer).failed)
        assertArrayEquals(original, folder.files[name])
        assertEquals(before, digests)
        assertEquals(setOf(name), folder.files.keys)
    }

    @Test fun corruptPromotionRestoresOldBytesAndKeepsUnexpectedFile() {
        copy()
        folder.corruptPromotion = true
        assertTrue(copy(newer).failed)
        assertArrayEquals(original, folder.files[name])
        assertArrayEquals(byteArrayOf(0), folder.files["$name.unverified"])
    }

    @Test fun interruptedBackupIsRecoveredBeforeCheckingConflict() {
        folder.files["$name.bak"] = remote
        assertNotNull(copy().conflict)
        assertArrayEquals(remote, folder.files[name])
    }

    @Test fun revokedAccessLeavesLocalBytesAloneAndRetryReadsLatest() {
        copy()
        revoked = true
        assertTrue(copy(newer).failed)
        assertArrayEquals(original, folder.files[name])
        revoked = false
        assertFalse(copy(remote).failed)
        assertArrayEquals(remote, folder.files[name])
        assertArrayEquals(ByteArray(8192) { 2 }, newer)
    }

    @Test fun missingUnsupportedAndInvalidSavesAreNeverPublished() {
        assertFalse(service.publish(target, "cart", spec.copy(hasBattery = false), { error("unexpected read") }).failed)
        assertFalse(service.publish(target, "cart", spec, { SaveReadResult.Missing }).failed)
        assertTrue(service.publish(target, "cart", spec, { SaveReadResult.Failed("denied") }).failed)
        assertTrue(copy(ByteArray(512)).failed)
        assertEquals(0, folder.writes)
    }

    @Test fun rtcTrailerIsNeverPublished() {
        val result = service.publish(target, "cart", spec.copy(hasRtc = true), {
            SaveReadResult.Loaded(original + ByteArray(48))
        })
        assertFalse(result.failed)
        assertArrayEquals(original, folder.files[name])
    }

    @Test fun privateTreesAndUnsafeNamesAreRejected() {
        assertFalse(SaveCopyService.isSharedDirectory("primary:RecompBoy/SAVES", "primary:RecompBoy/saves"))
        assertFalse(SaveCopyService.isSharedDirectory("raw:/storage/emulated/0/Android/data/com.recompboy/files"))
        assertFalse(SaveCopyService.isSharedDirectory("primary:Android/data/com.recompboy/files"))
        assertFalse(SaveCopyService.isSharedDirectory("raw:/data/user/0/com.recompboy"))
        assertTrue(SaveCopyService.isSharedDirectory("ABCD-1234:Syncthing/RecompBoy"))
        assertThrows(IllegalArgumentException::class.java) { target.file("../outside") }
    }

    @Test fun queuedDuplicatesMergeButNewerFlushDuringCopyIsKept() {
        val jobs = mutableListOf<Runnable>()
        val queue = SaveCopyQueue { jobs.add(it) }
        val first = queue.submit(name) {
            queue.submit(name) { copy(newer) }
            copy()
        }
        assertSame(first, queue.submit(name) { error("duplicate") })
        assertEquals(1, jobs.size)
        jobs.removeAt(0).run()
        assertFalse(first.join().failed)
        assertArrayEquals(original, folder.files[name])
        jobs.removeAt(0).run()
        assertArrayEquals(newer, folder.files[name])
    }

    @Test fun romFilenameNamingMatchesRetroArchAndFallsBackToCartId() {
        val romTarget = CopyTarget("first", "sav", CopyNaming.ROM_FILENAME)
        val romName = "Wario Land II (USA, Europe) (SGB Enhanced) (GB Compatible).gbc"
        val expected = "Wario Land II (USA, Europe) (SGB Enhanced) (GB Compatible).sav"

        assertEquals(expected, romTarget.file("wario-40f366cc", romName))
        assertEquals("wario-40f366cc.sav", romTarget.file("wario-40f366cc", ""))
        assertEquals("wario-40f366cc.sav", romTarget.file("wario-40f366cc", ".."))
        assertEquals("wario-40f366cc.sav", romTarget.file("wario-40f366cc", ".hidden.gb"))
        assertEquals("Clean_Name.sav", romTarget.file("cart", "dir/Clean:Name.zip"))

        // Publishing under ROM_FILENAME writes the RetroArch-compatible filename independently of CART_ID history.
        val res = service.publish(romTarget, "wario-40f366cc", spec, { SaveReadResult.Loaded(original) }, originalRomName = romName)
        assertFalse(res.failed)
        assertArrayEquals(original, folder.files[expected])
        assertNull(folder.files["wario-40f366cc.sav"])
    }
}

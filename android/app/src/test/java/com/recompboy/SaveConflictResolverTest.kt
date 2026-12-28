package com.recompboy

import com.recompboy.storage.*
import org.junit.Assert.*
import org.junit.Test

class SaveConflictResolverTest {

    private class FakeTimestampedProvider : TimestampedFileOps {
        val files = mutableMapOf<String, ByteArray>()
        val timestamps = mutableMapOf<String, Long>()
        var rejectRename = false
        var failWrite = false

        fun put(name: String, bytes: ByteArray, ts: Long = 1_700_000_000_000L) {
            files[name] = bytes.copyOf()
            timestamps[name] = ts
        }

        override fun exists(name: String): Boolean = name in files

        override fun read(name: String): ByteArray? = files[name]?.copyOf()

        override fun write(name: String, data: ByteArray): Boolean {
            if (failWrite) return false
            files[name] = data.copyOf()
            timestamps[name] = 1_700_000_999_000L
            return true
        }

        override fun rename(fromName: String, toName: String): Boolean {
            if (rejectRename) return false
            val bytes = files.remove(fromName) ?: return false
            val ts = timestamps.remove(fromName)
            files[toName] = bytes
            if (ts != null) timestamps[toName] = ts
            return true
        }

        override fun delete(name: String): Boolean {
            files.remove(name)
            timestamps.remove(name)
            return true
        }

        override fun lastModifiedMs(name: String): Long? = timestamps[name]
    }

    private val externalDir = FakeTimestampedProvider()
    private val digests = mutableMapOf<String, String>()
    private var revoked = false

    private val copyService = SaveCopyService(
        destination = { if (revoked) throw SecurityException("revoked") else externalDir },
        lastDigest = { digests[it] },
        remember = { k, v -> digests[k] = v }
    )

    private val resolver = SaveConflictResolver(
        destination = { if (revoked) throw SecurityException("revoked") else externalDir },
        lastDigest = { digests[it] },
        remember = { k, v -> digests[k] = v },
        copyService = copyService
    )

    private val target = CopyTarget("tree://copies", "srm")
    private val spec = CartSaveSpec(hasBattery = true, hasRtc = false, expectedSramBytes = 8192)
    private val rtcSpec = CartSaveSpec(hasBattery = true, hasRtc = true, expectedSramBytes = 8192)

    private val saveV1 = ByteArray(8192) { 0x11 }
    private val saveV2 = ByteArray(8192) { 0x22 }
    private val saveV3 = ByteArray(8192) { 0x33 }

    private var localBytes: ByteArray? = null
    private var localTs: Long? = null
    private var failLocalWrite = false

    private fun readLocal(): LocalSaveSnapshot {
        val b = localBytes ?: return LocalSaveSnapshot.Missing
        return LocalSaveSnapshot.Loaded(b.copyOf(), localTs)
    }

    private fun writeLocal(bytes: ByteArray): Boolean {
        if (failLocalWrite) return false
        localBytes = bytes.copyOf()
        localTs = 1_700_000_500_000L
        return true
    }

    @Test
    fun classifiesDisabledUnsupportedUnavailableInSyncAndLocalAhead() {
        assertEquals(
            SaveSyncState.Disabled,
            resolver.inspect(null, "zelda", "Zelda", spec, ::readLocal)
        )
        assertEquals(
            SaveSyncState.UnsupportedCart,
            resolver.inspect(target, "tetris", "Tetris", spec.copy(hasBattery = false), ::readLocal)
        )
        // Both missing -> InSync
        assertEquals(
            SaveSyncState.InSync,
            resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal)
        )
        // Local exists, external missing -> LocalAhead
        localBytes = saveV1
        localTs = 1_700_000_010_000L
        assertEquals(
            SaveSyncState.LocalAhead,
            resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal)
        )
        // Identical bytes -> InSync and remembers digest
        externalDir.put("zelda.srm", saveV1, 1_700_000_010_000L)
        assertEquals(
            SaveSyncState.InSync,
            resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal)
        )
        assertEquals(SaveConflictResolver.sha256Hex(saveV1), digests["tree://copies|zelda.srm"])

        // Local advances while external stays at last synced digest -> LocalAhead
        localBytes = saveV2
        assertEquals(
            SaveSyncState.LocalAhead,
            resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal)
        )

        // Revoked external folder -> Unavailable (never throws)
        revoked = true
        assertTrue(resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) is SaveSyncState.Unavailable)
    }

    @Test
    fun classifiesAllConflictCausesAndNewerBadges() {
        // 1. EXTERNAL_ONLY
        externalDir.put("zelda.srm", saveV1, 1_700_000_020_000L)
        val extOnly = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        assertEquals(SaveConflictCause.EXTERNAL_ONLY, extOnly.cause)
        assertNull(extOnly.local)
        assertFalse(extOnly.localIsNewer)
        assertFalse(extOnly.externalIsNewer)

        // 2. FIRST_SYNC_CONFLICT (no prior digest)
        localBytes = saveV2
        localTs = 1_700_000_010_000L
        val firstSync = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        assertEquals(SaveConflictCause.FIRST_SYNC_CONFLICT, firstSync.cause)
        assertTrue(firstSync.externalIsNewer)
        assertFalse(firstSync.localIsNewer)

        // 3. EXTERNAL_UPDATED (local matches recorded digest, external changed)
        digests["tree://copies|zelda.srm"] = SaveConflictResolver.sha256Hex(saveV2)
        val extUpdated = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        assertEquals(SaveConflictCause.EXTERNAL_UPDATED, extUpdated.cause)

        // 4. BOTH_CHANGED (both differ from recorded digest) + local newer badge
        digests["tree://copies|zelda.srm"] = SaveConflictResolver.sha256Hex(saveV3)
        localTs = 1_700_000_090_000L
        val both = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        assertEquals(SaveConflictCause.BOTH_CHANGED, both.cause)
        assertTrue(both.localIsNewer)
        assertFalse(both.externalIsNewer)

        // Missing or < 1s timestamps never assert Newer badge
        localTs = 1_700_000_020_500L
        val closeTs = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        assertFalse(closeTs.localIsNewer)
        assertFalse(closeTs.externalIsNewer)

        localTs = null
        val unknownTs = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        assertFalse(unknownTs.localIsNewer)
        assertFalse(unknownTs.externalIsNewer)
    }

    @Test
    fun useExternalImportsAtomicallyInvalidatesResumeAndReachesInSync() {
        localBytes = saveV1
        localTs = 1_700_000_010_000L
        digests["tree://copies|zelda.srm"] = SaveConflictResolver.sha256Hex(saveV1)
        externalDir.put("zelda.srm", saveV2, 1_700_000_050_000L)

        val conflict = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        var importedCallbackFired = false
        val outcome = resolver.resolveUseExternal(
            details = conflict,
            spec = spec,
            readLocal = ::readLocal,
            writeLocal = ::writeLocal,
            onImported = { importedCallbackFired = true }
        )

        assertTrue(outcome is SaveResolutionOutcome.Resolved)
        assertTrue((outcome as SaveResolutionOutcome.Resolved).usedExternal)
        assertTrue(importedCallbackFired)
        assertArrayEquals(saveV2, localBytes)
        assertEquals(SaveSyncState.InSync, resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal))
    }

    @Test
    fun useExternalWithRtcTrailerTrimsLocalAndPreventsConflictLoop() {
        localBytes = saveV1
        localTs = 1_700_000_010_000L
        val externalWithRtc = saveV2 + ByteArray(48) { 0x7A }
        externalDir.put("crystal.srm", externalWithRtc, 1_700_000_050_000L)

        val conflict = (resolver.inspect(target, "crystal", "Crystal", rtcSpec, ::readLocal) as SaveSyncState.Conflict).details
        assertTrue(conflict.external.isValid)
        assertEquals(48, conflict.external.trimmedRtcTrailerBytes)

        val outcome = resolver.resolveUseExternal(conflict, rtcSpec, ::readLocal, ::writeLocal)
        assertTrue(outcome is SaveResolutionOutcome.Resolved)
        assertEquals(48, (outcome as SaveResolutionOutcome.Resolved).trimmedRtcTrailerBytes)
        assertArrayEquals(saveV2, localBytes)

        // Next inspect must report InSync (no spurious conflict loop despite external trailer).
        assertEquals(SaveSyncState.InSync, resolver.inspect(target, "crystal", "Crystal", rtcSpec, ::readLocal))

        // After player saves new progress locally, outbound copy publishes raw SRAM with no conflict.
        localBytes = saveV3
        assertEquals(SaveSyncState.LocalAhead, resolver.inspect(target, "crystal", "Crystal", rtcSpec, ::readLocal))
        val publish = copyService.publish(target, "crystal", rtcSpec, { SaveReadResult.Loaded(saveV3) })
        assertFalse(publish.failed)
        assertNull(publish.conflict)
        assertArrayEquals(saveV3, externalDir.files["crystal.srm"])
    }

    @Test
    fun corruptExternalSaveIsRejectedAndLocalRemainsUntouched() {
        localBytes = saveV1
        localTs = 1_700_000_010_000L
        externalDir.put("zelda.srm", ByteArray(512) { 0x55 }, 1_700_000_050_000L)

        val conflict = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        assertFalse(conflict.external.isValid)
        assertNotNull(conflict.external.validationError)

        var imported = false
        val outcome = resolver.resolveUseExternal(conflict, spec, ::readLocal, ::writeLocal) { imported = true }
        assertTrue(outcome is SaveResolutionOutcome.Failed)
        assertFalse(imported)
        assertArrayEquals(saveV1, localBytes)
    }

    @Test
    fun midDialogExternalMutationRefreshesConflictInsteadOfClobbering() {
        localBytes = saveV1
        localTs = 1_700_000_010_000L
        externalDir.put("zelda.srm", saveV2, 1_700_000_020_000L)

        val conflict = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details

        // External file changes while dialog is open!
        externalDir.put("zelda.srm", saveV3, 1_700_000_080_000L)

        val useExt = resolver.resolveUseExternal(conflict, spec, ::readLocal, ::writeLocal)
        assertTrue(useExt is SaveResolutionOutcome.RefreshedConflict)
        assertEquals(
            SaveConflictResolver.sha256Hex(saveV3),
            (useExt as SaveResolutionOutcome.RefreshedConflict).details.external.sha256
        )
        assertArrayEquals(saveV1, localBytes)

        val keepLoc = resolver.resolveKeepLocal(conflict, spec, ::readLocal)
        assertTrue(keepLoc is SaveResolutionOutcome.RefreshedConflict)
        assertArrayEquals(saveV3, externalDir.files["zelda.srm"])
    }

    @Test
    fun keepLocalOverwritesExternalAndReachesInSync() {
        localBytes = saveV1
        localTs = 1_700_000_050_000L
        externalDir.put("zelda.srm", saveV2, 1_700_000_010_000L)

        val conflict = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        var resolvedFlag = false
        val outcome = resolver.resolveKeepLocal(conflict, spec, ::readLocal) { resolvedFlag = true }

        assertTrue(outcome is SaveResolutionOutcome.Resolved)
        assertFalse((outcome as SaveResolutionOutcome.Resolved).usedExternal)
        assertTrue(resolvedFlag)
        assertArrayEquals(saveV1, externalDir.files["zelda.srm"])
        assertEquals(SaveSyncState.InSync, resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal))
    }

    @Test
    fun failedLocalWritePreservesLocalSaveAndDoesNotFireImportCallback() {
        localBytes = saveV1
        localTs = 1_700_000_010_000L
        externalDir.put("zelda.srm", saveV2, 1_700_000_050_000L)
        failLocalWrite = true

        val conflict = (resolver.inspect(target, "zelda", "Zelda", spec, ::readLocal) as SaveSyncState.Conflict).details
        var imported = false
        val outcome = resolver.resolveUseExternal(conflict, spec, ::readLocal, ::writeLocal) { imported = true }

        assertTrue(outcome is SaveResolutionOutcome.Failed)
        assertFalse(imported)
        assertArrayEquals(saveV1, localBytes)
        assertNull(digests["tree://copies|zelda.srm"])
    }

    @Test
    fun retroArchRomFilenameSyncsAndResolvesConflictsBothWays() {
        val retroTarget = CopyTarget("tree://copies", "sav", CopyNaming.ROM_FILENAME)
        val romName = "Wario Land II (USA, Europe) (SGB Enhanced) (GB Compatible).gbc"
        val expectedFile = "Wario Land II (USA, Europe) (SGB Enhanced) (GB Compatible).sav"

        localBytes = saveV1
        localTs = 1_700_000_090_000L
        externalDir.put(expectedFile, saveV2, 1_700_000_010_000L)

        val state = resolver.inspect(retroTarget, "wario-40f366cc", "Wario Land II", spec, ::readLocal, romName)
        assertTrue(state is SaveSyncState.Conflict)
        val details = (state as SaveSyncState.Conflict).details
        assertEquals(expectedFile, details.fileName)
        assertTrue(details.localIsNewer)

        // Keep Local writes back to the exact RetroArch filename.
        val kept = resolver.resolveKeepLocal(details, spec, ::readLocal)
        assertTrue(kept is SaveResolutionOutcome.Resolved)
        assertArrayEquals(saveV1, externalDir.files[expectedFile])
        assertEquals(SaveSyncState.InSync, resolver.inspect(retroTarget, "wario-40f366cc", "Wario Land II", spec, ::readLocal, romName))

        // RetroArch updates the file externally -> Use External imports it seamlessly.
        externalDir.put(expectedFile, saveV3, 1_700_000_200_000L)
        val updated = (resolver.inspect(retroTarget, "wario-40f366cc", "Wario Land II", spec, ::readLocal, romName) as SaveSyncState.Conflict).details
        assertEquals(SaveConflictCause.EXTERNAL_UPDATED, updated.cause)
        val used = resolver.resolveUseExternal(updated, spec, ::readLocal, ::writeLocal)
        assertTrue(used is SaveResolutionOutcome.Resolved)
        assertArrayEquals(saveV3, localBytes)
        assertEquals(SaveSyncState.InSync, resolver.inspect(retroTarget, "wario-40f366cc", "Wario Land II", spec, ::readLocal, romName))
    }
}

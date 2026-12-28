package com.recompboy

import com.recompboy.storage.*
import org.junit.Assert.*
import org.junit.Test

/**
 * WP04 (20.13) combined integration tests across Milestone 20 components:
 * - FolderSetupPolicy + FolderPreferences
 * - InternalDataMigrator + AutoResumeStore invalidation
 * - SaveConflictResolver + SaveCopyService + SaveTransferCodec + AutoResumeSession
 */
class Milestone20IntegrationTest {

    private class FakeDirectory(
        val name: String = "",
        private val parent: FakeDirectory? = null
    ) : MigrationDirectoryOps, TimestampedFileOps {
        val files = mutableMapOf<String, ByteArray>()
        val timestamps = mutableMapOf<String, Long>()
        val subdirs = mutableMapOf<String, FakeDirectory>()

        fun put(fileName: String, bytes: ByteArray, ts: Long = 1_700_000_000_000L) {
            files[fileName] = bytes.copyOf()
            timestamps[fileName] = ts
        }

        fun sub(name: String): FakeDirectory = subdirs.getOrPut(name) { FakeDirectory(name, this) }

        override fun exists(name: String): Boolean = name in files
        override fun read(name: String): ByteArray? = files[name]?.copyOf()
        override fun write(name: String, data: ByteArray): Boolean {
            files[name] = data.copyOf()
            timestamps[name] = 1_700_000_500_000L
            return true
        }
        override fun rename(fromName: String, toName: String): Boolean {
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
        override fun listFiles(): List<String> = files.keys.sorted()
        override fun listSubdirs(): List<String> = subdirs.keys.sorted()
        override fun subdir(name: String, create: Boolean): MigrationDirectoryOps? =
            subdirs[name] ?: if (create) sub(name) else null
        override fun lastModifiedMs(name: String): Long? = timestamps[name]
        override fun deleteIfEmpty(): Boolean {
            if (files.isEmpty() && subdirs.isEmpty()) {
                parent?.subdirs?.remove(name)
                return true
            }
            return false
        }
    }

    @Test
    fun freshInstallMandatoryDataFolderThenReady() {
        val prefs = mutableMapOf<String, String?>()
        val grants = mutableMapOf<String, Boolean>()
        val folders = FolderPreferences(
            read = { prefs[it] },
            write = { k, v -> prefs[k] = v },
            take = { uri, writable -> grants[uri] = writable || grants[uri] == true },
            release = { uri, read, write ->
                if (read) grants.remove(uri) else if (write) grants[uri] = false
            }
        )

        val initialGate = FolderSetupPolicy.evaluate(
            dataUriConfigured = folders.selected(Folder.DATA) != null,
            dataAccessible = false,
            dataUnavailableReason = null,
            internalInventory = InternalDataInventory()
        )
        assertTrue(initialGate is FolderSetupGate.RequireFirstRunWizard)

        // Optional folders alone do not satisfy mandatory Data folder requirement.
        folders.picked(Folder.GB, "content://ext/tree/roms_gb")
        val stillBlocked = FolderSetupPolicy.evaluate(
            dataUriConfigured = folders.selected(Folder.DATA) != null,
            dataAccessible = false,
            dataUnavailableReason = null,
            internalInventory = InternalDataInventory()
        )
        assertTrue(stillBlocked is FolderSetupGate.RequireFirstRunWizard)

        // Picking mandatory Data folder makes startup Ready.
        folders.picked(Folder.DATA, "content://ext/tree/data")
        val ready = FolderSetupPolicy.evaluate(
            dataUriConfigured = folders.selected(Folder.DATA) != null,
            dataAccessible = grants["content://ext/tree/data"] == true,
            dataUnavailableReason = null,
            internalInventory = InternalDataInventory()
        )
        assertEquals(FolderSetupGate.Ready, ready)
    }

    @Test
    fun upgradeMigrationWithConflictInvalidatesAutoResumeWhenKeepingSaf() {
        val intSaves = FakeDirectory("fallback_saves")
        val intStates = FakeDirectory("fallback_states")
        val intCheats = FakeDirectory("fallback_cheats")
        val safSaves = FakeDirectory("saves")
        val safStates = FakeDirectory("states")
        val safCheats = FakeDirectory("cheats")
        val resumeDir = FakeDirectory("resume")
        val resumeStore = AutoResumeStore(resumeDir)

        val identicalBytes = ByteArray(8192) { 0x10 }
        val intConflictBytes = ByteArray(8192) { 0x20 }
        val safConflictBytes = ByteArray(8192) { 0x30 }
        val stateBytes = ByteArray(128) { 0x44 }
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val chtBytes = "cheats = 1\ncheat0_code = \"01FF00C0\"\n".toByteArray()

        intSaves.put("same_cart.sav", identicalBytes)
        safSaves.put("same_cart.sav", identicalBytes)
        intSaves.put("zelda.sav", intConflictBytes, 1_700_000_010_000L)
        safSaves.put("zelda.sav", safConflictBytes, 1_700_000_090_000L)
        intStates.sub("zelda").put("slot_0.rbstate", stateBytes)
        intStates.sub("zelda").put("slot_0.png", pngBytes)
        intCheats.put("zelda.cht", chtBytes)

        // Prior private auto-resume checkpoint tied to internal bytes.
        resumeStore.save("zelda", "rom_sha", 0L, intConflictBytes, byteArrayOf(1, 2, 3, 4))

        val invBefore = InternalDataMigrator.inspectInventory(intSaves, intStates, intCheats)
        assertEquals(5, invBefore.totalFiles)
        val wizardGate = FolderSetupPolicy.evaluate(
            dataUriConfigured = false,
            dataAccessible = false,
            dataUnavailableReason = null,
            internalInventory = invBefore
        )
        assertEquals(FolderSetupGate.RequireFirstRunWizard(invBefore), wizardGate)

        val report = InternalDataMigrator.migrate(
            intSaves, safSaves, intStates, safStates, intCheats, safCheats
        )
        assertEquals(3, report.migratedCount) // slot_0.rbstate, slot_0.png, zelda.cht
        assertEquals(1, report.alreadyUpToDateCount) // same_cart.sav
        assertEquals(1, report.conflicts.size) // zelda.sav
        assertTrue(report.failures.isEmpty())

        val conflict = report.conflicts.single()
        assertTrue(
            InternalDataMigrator.resolveConflict(
                conflict = conflict,
                choice = MigrationConflictChoice.KEEP_SAF,
                srcDir = intSaves,
                dstDir = safSaves,
                onSafKeptForBatterySave = { resumeStore.invalidate(it) }
            ).isSuccess
        )

        // SAF save kept, stale auto-resume invalidated, internal fallback completely clean.
        assertArrayEquals(safConflictBytes, safSaves.files["zelda.sav"])
        assertNull(resumeStore.load("zelda", "rom_sha", 0L) { safSaves.files["zelda.sav"] })
        val invAfter = InternalDataMigrator.inspectInventory(intSaves, intStates, intCheats)
        assertTrue(invAfter.isEmpty)
        assertEquals(
            FolderSetupGate.Ready,
            FolderSetupPolicy.evaluate(true, true, null, invAfter)
        )
    }

    @Test
    fun externalSyncthingUpdateResolvedPreLaunchInvalidatesAutoResumeAndSyncsCleanly() {
        val safSaves = FakeDirectory("saves")
        val copyDir = FakeDirectory("copies")
        val resumeDir = FakeDirectory("resume")
        val resumeStore = AutoResumeStore(resumeDir)
        val digests = mutableMapOf<String, String>()

        val copyService = SaveCopyService(
            destination = { copyDir },
            lastDigest = { digests[it] },
            remember = { k, v -> digests[k] = v }
        )
        val resolver = SaveConflictResolver(
            destination = { copyDir },
            lastDigest = { digests[it] },
            remember = { k, v -> digests[k] = v },
            copyService = copyService
        )
        val target = CopyTarget("tree://syncthing", "srm")
        val spec = CartSaveSpec(hasBattery = true, hasRtc = false, expectedSramBytes = 8192)
        val localV1 = ByteArray(8192) { 0x11 }
        val remoteV2 = ByteArray(8192) { 0x22 }
        val localV3 = ByteArray(8192) { 0x33 }

        // Initial local save + outbound copy + private auto-resume checkpoint.
        safSaves.put("pokemon.sav", localV1, 1_700_000_010_000L)
        assertFalse(copyService.publish(target, "pokemon", spec, { SaveReadResult.Loaded(localV1) }).failed)
        resumeStore.save("pokemon", "rom_sha", 0L, localV1, byteArrayOf(9, 8, 7))

        // Syncthing brings a newer save from another handheld.
        copyDir.put("pokemon.srm", remoteV2, 1_700_000_090_000L)

        fun readLocal(): LocalSaveSnapshot {
            val bytes = safSaves.read("pokemon.sav") ?: return LocalSaveSnapshot.Missing
            return LocalSaveSnapshot.Loaded(bytes, safSaves.lastModifiedMs("pokemon.sav"))
        }

        // Pre-launch inspection detects EXTERNAL_UPDATED with external marked Newer.
        val state = resolver.inspect(target, "pokemon", "Pokemon", spec, ::readLocal)
        assertTrue(state is SaveSyncState.Conflict)
        val details = (state as SaveSyncState.Conflict).details
        assertEquals(SaveConflictCause.EXTERNAL_UPDATED, details.cause)
        assertTrue(details.externalIsNewer)

        // Player chooses "Use External Save".
        val imported = resolver.resolveUseExternal(
            details = details,
            spec = spec,
            readLocal = ::readLocal,
            writeLocal = { RecoverableFileReplacer.write(safSaves, "pokemon.sav", it) },
            onImported = { resumeStore.invalidate("pokemon") }
        )
        assertTrue(imported is SaveResolutionOutcome.Resolved)
        assertTrue((imported as SaveResolutionOutcome.Resolved).usedExternal)
        assertArrayEquals(remoteV2, safSaves.files["pokemon.sav"])

        // Auto-resume was invalidated so cold boot uses the imported external SRAM.
        var restored = false
        val session = AutoResumeSession(resumeStore, "pokemon", "rom_sha", 0L, true) {
            safSaves.read("pokemon.sav")
        }
        assertNull(session.start(fresh = false) { restored = true; null })
        assertFalse(restored)

        // Next pre-launch inspect is InSync.
        assertEquals(SaveSyncState.InSync, resolver.inspect(target, "pokemon", "Pokemon", spec, ::readLocal))

        // Diverged local + external -> Keep Local overwrites external with TOCTOU safety.
        safSaves.put("pokemon.sav", localV3, 1_700_000_200_000L)
        copyDir.put("pokemon.srm", ByteArray(8192) { 0x44 }, 1_700_000_150_000L)
        val bothState = resolver.inspect(target, "pokemon", "Pokemon", spec, ::readLocal) as SaveSyncState.Conflict
        assertEquals(SaveConflictCause.BOTH_CHANGED, bothState.details.cause)
        assertTrue(bothState.details.localIsNewer)

        val kept = resolver.resolveKeepLocal(bothState.details, spec, ::readLocal)
        assertTrue(kept is SaveResolutionOutcome.Resolved)
        assertArrayEquals(localV3, copyDir.files["pokemon.srm"])
        assertEquals(SaveSyncState.InSync, resolver.inspect(target, "pokemon", "Pokemon", spec, ::readLocal))
    }

    @Test
    fun revokedDataBlocksStartupWhileRevokedCopiesNeverBlocksLaunch() {
        val gate = FolderSetupPolicy.evaluate(
            dataUriConfigured = true,
            dataAccessible = false,
            dataUnavailableReason = "Save folder access was revoked.",
            internalInventory = InternalDataInventory()
        )
        assertTrue(gate is FolderSetupGate.RequireReconnectData)

        val copyService = SaveCopyService(
            destination = { throw SecurityException("Copy folder revoked") },
            lastDigest = { null },
            remember = { _, _ -> }
        )
        val resolver = SaveConflictResolver(
            destination = { throw SecurityException("Copy folder revoked") },
            lastDigest = { null },
            remember = { _, _ -> },
            copyService = copyService
        )
        val syncState = resolver.inspect(
            target = CopyTarget("tree://revoked", "srm"),
            cartId = "zelda",
            cartTitle = "Zelda",
            spec = CartSaveSpec(true, false, 8192),
            readLocal = { LocalSaveSnapshot.Loaded(ByteArray(8192) { 1 }, 1_700_000_000_000L) }
        )
        assertTrue(syncState is SaveSyncState.Unavailable)
    }
}

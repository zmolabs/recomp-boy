package com.recompboy

import com.recompboy.storage.InternalDataMigrator
import com.recompboy.storage.MigrationCategory
import com.recompboy.storage.MigrationConflictChoice
import com.recompboy.storage.MigrationDirectoryOps
import com.recompboy.storage.RecoverableFileReplacer
import org.junit.Assert.*
import org.junit.Test

class InternalDataMigratorTest {

    private class FakeMigrationDir(
        val name: String = "",
        private val parent: FakeMigrationDir? = null
    ) : MigrationDirectoryOps {
        val files = mutableMapOf<String, ByteArray>()
        val timestamps = mutableMapOf<String, Long>()
        val subdirs = mutableMapOf<String, FakeMigrationDir>()
        var failWriteFor: MutableSet<String> = mutableSetOf()
        var failReadFor: MutableSet<String> = mutableSetOf()
        var corruptReadbackFor: MutableSet<String> = mutableSetOf()

        fun putFile(fileName: String, bytes: ByteArray, lastModifiedMs: Long = 1_700_000_000_000L) {
            files[fileName] = bytes.copyOf()
            timestamps[fileName] = lastModifiedMs
        }

        fun getOrCreateSubdir(subName: String): FakeMigrationDir =
            subdirs.getOrPut(subName) { FakeMigrationDir(subName, this) }

        override fun exists(name: String): Boolean = name in files

        override fun read(name: String): ByteArray? {
            if (name in failReadFor) throw SecurityException("Denied reading $name")
            val raw = files[name] ?: return null
            if (name in corruptReadbackFor) return ByteArray(raw.size) { 0x7F }
            return raw.copyOf()
        }

        override fun write(name: String, data: ByteArray): Boolean {
            if (name in failWriteFor || name.removeSuffix(".tmp") in failWriteFor) return false
            files[name] = data.copyOf()
            timestamps[name] = System.currentTimeMillis()
            return true
        }

        override fun rename(fromName: String, toName: String): Boolean {
            val data = files.remove(fromName) ?: return false
            val ts = timestamps.remove(fromName)
            files[toName] = data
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

        override fun subdir(name: String, create: Boolean): MigrationDirectoryOps? {
            return subdirs[name] ?: if (create) getOrCreateSubdir(name) else null
        }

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
    fun emptyFallbackIsNoOp() {
        val intSaves = FakeMigrationDir("fallback_saves")
        val intStates = FakeMigrationDir("fallback_states")
        val intCheats = FakeMigrationDir("fallback_cheats")
        val safSaves = FakeMigrationDir("saves")
        val safStates = FakeMigrationDir("states")
        val safCheats = FakeMigrationDir("cheats")

        val inv = InternalDataMigrator.inspectInventory(intSaves, intStates, intCheats)
        assertTrue(inv.isEmpty)
        assertEquals(0, inv.totalFiles)

        val report = InternalDataMigrator.migrate(
            intSaves, safSaves, intStates, safStates, intCheats, safCheats
        )
        assertEquals(0, report.migratedCount)
        assertEquals(0, report.alreadyUpToDateCount)
        assertFalse(report.hasUnresolved)
    }

    @Test
    fun migratesSavesRtcStatesThumbnailsAndCheatsAndCleansUpInternals() {
        val intSaves = FakeMigrationDir("fallback_saves")
        val intStates = FakeMigrationDir("fallback_states")
        val intCheats = FakeMigrationDir("fallback_cheats")
        val safSaves = FakeMigrationDir("saves")
        val safStates = FakeMigrationDir("states")
        val safCheats = FakeMigrationDir("cheats")

        val savBytes = ByteArray(8192) { (it and 0xFF).toByte() }
        val rtcBytes = ByteArray(48) { 0x11 }
        val stateBytes = ByteArray(256) { 0x22 }
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        val chtBytes = "cheats = 1\ncheat0_code = \"01FF00C0\"\n".toByteArray()

        intSaves.putFile("zelda_dx.sav", savBytes, 1_700_000_001_000L)
        intSaves.putFile("zelda_dx.rtc", rtcBytes, 1_700_000_001_000L)
        val cartStateDir = intStates.getOrCreateSubdir("zelda_dx")
        cartStateDir.putFile("slot_0.rbstate", stateBytes, 1_700_000_002_000L)
        cartStateDir.putFile("slot_0.png", pngBytes, 1_700_000_002_000L)
        intCheats.putFile("zelda_dx.cht", chtBytes, 1_700_000_003_000L)

        val inv = InternalDataMigrator.inspectInventory(intSaves, intStates, intCheats)
        assertEquals(2, inv.saveFiles)
        assertEquals(2, inv.stateFiles)
        assertEquals(1, inv.cheatFiles)
        assertEquals(5, inv.totalFiles)

        val report = InternalDataMigrator.migrate(
            intSaves, safSaves, intStates, safStates, intCheats, safCheats
        )
        assertEquals(5, report.migratedCount)
        assertEquals(0, report.alreadyUpToDateCount)
        assertFalse(report.hasUnresolved)

        assertArrayEquals(savBytes, safSaves.files["zelda_dx.sav"])
        assertArrayEquals(rtcBytes, safSaves.files["zelda_dx.rtc"])
        assertArrayEquals(stateBytes, safStates.subdirs["zelda_dx"]?.files?.get("slot_0.rbstate"))
        assertArrayEquals(pngBytes, safStates.subdirs["zelda_dx"]?.files?.get("slot_0.png"))
        assertArrayEquals(chtBytes, safCheats.files["zelda_dx.cht"])

        // Internal files and empty state subdirectory cleaned up after verification.
        assertTrue(intSaves.files.isEmpty())
        assertTrue(intStates.subdirs.isEmpty())
        assertTrue(intCheats.files.isEmpty())
    }

    @Test
    fun byteIdenticalSafFileDeduplicatedWithoutOverwrite() {
        val intSaves = FakeMigrationDir("fallback_saves")
        val safSaves = FakeMigrationDir("saves")
        val bytes = ByteArray(8192) { 0x5A }

        intSaves.putFile("mario.sav", bytes, 1_700_000_000_000L)
        safSaves.putFile("mario.sav", bytes, 1_700_000_500_000L)
        safSaves.failWriteFor.add("mario.sav") // Must not write when already identical.

        val report = InternalDataMigrator.migrate(intSaves, safSaves, null, null, null, null)
        assertEquals(0, report.migratedCount)
        assertEquals(1, report.alreadyUpToDateCount)
        assertFalse(report.hasUnresolved)
        assertTrue(intSaves.files.isEmpty())
        assertArrayEquals(bytes, safSaves.files["mario.sav"])
    }

    @Test
    fun conflictingFilesLeaveBothSidesUntouchedAndResolveCleanly() {
        val intSaves = FakeMigrationDir("fallback_saves")
        val safSaves = FakeMigrationDir("saves")
        val intBytesA = ByteArray(8192) { 0x01 }
        val safBytesA = ByteArray(8192) { 0x02 }
        val intBytesB = ByteArray(8192) { 0x03 }
        val safBytesB = ByteArray(8192) { 0x04 }
        val intBytesC = ByteArray(8192) { 0x05 }
        val safBytesC = ByteArray(8192) { 0x06 }

        intSaves.putFile("game_a.sav", intBytesA, 1_700_000_010_000L)
        safSaves.putFile("game_a.sav", safBytesA, 1_700_000_020_000L)
        intSaves.putFile("game_b.sav", intBytesB, 1_700_000_030_000L)
        safSaves.putFile("game_b.sav", safBytesB, 1_700_000_010_000L)
        intSaves.putFile("game_c.sav", intBytesC, 1_700_000_040_000L)
        safSaves.putFile("game_c.sav", safBytesC, 1_700_000_050_000L)

        val report = InternalDataMigrator.migrate(intSaves, safSaves, null, null, null, null)
        assertEquals(0, report.migratedCount)
        assertEquals(3, report.conflicts.size)
        assertTrue(report.failures.isEmpty())

        // Both sides untouched prior to decision.
        assertArrayEquals(intBytesA, intSaves.files["game_a.sav"])
        assertArrayEquals(safBytesA, safSaves.files["game_a.sav"])

        val conflictA = report.conflicts.first { it.fileName == "game_a.sav" }
        val conflictB = report.conflicts.first { it.fileName == "game_b.sav" }
        val conflictC = report.conflicts.first { it.fileName == "game_c.sav" }

        assertEquals(MigrationCategory.SAVE, conflictA.category)
        assertEquals("game_a", conflictA.cartIdHint)
        assertEquals(8192, conflictA.internalSizeBytes)
        assertEquals(1_700_000_010_000L, conflictA.internalLastModifiedMs)
        assertEquals(1_700_000_020_000L, conflictA.safLastModifiedMs)
        assertEquals(InternalDataMigrator.sha256Hex(intBytesA), conflictA.internalSha256)
        assertEquals(InternalDataMigrator.sha256Hex(safBytesA), conflictA.safSha256)

        // 1. KEEP_SAF deletes internal duplicate, keeps SAF untouched, and invalidates auto-resume.
        val invalidated = mutableListOf<String>()
        assertTrue(
            InternalDataMigrator.resolveConflict(
                conflictA,
                MigrationConflictChoice.KEEP_SAF,
                intSaves,
                safSaves,
                onSafKeptForBatterySave = { invalidated.add(it) }
            ).isSuccess
        )
        assertFalse("game_a.sav" in intSaves.files)
        assertArrayEquals(safBytesA, safSaves.files["game_a.sav"])
        assertEquals(listOf("game_a"), invalidated)

        // 2. USE_INTERNAL overwrites SAF atomically and removes internal copy.
        assertTrue(
            InternalDataMigrator.resolveConflict(
                conflictB,
                MigrationConflictChoice.USE_INTERNAL,
                intSaves,
                safSaves
            ).isSuccess
        )
        assertFalse("game_b.sav" in intSaves.files)
        assertArrayEquals(intBytesB, safSaves.files["game_b.sav"])

        // 3. SKIP leaves both sides untouched.
        assertTrue(
            InternalDataMigrator.resolveConflict(
                conflictC,
                MigrationConflictChoice.SKIP,
                intSaves,
                safSaves
            ).isSuccess
        )
        assertArrayEquals(intBytesC, intSaves.files["game_c.sav"])
        assertArrayEquals(safBytesC, safSaves.files["game_c.sav"])
    }

    @Test
    fun midResolutionToctouChangeAbortsWithoutClobbering() {
        val intSaves = FakeMigrationDir("fallback_saves")
        val safSaves = FakeMigrationDir("saves")
        val intBytes = ByteArray(8192) { 0x10 }
        val safBytes = ByteArray(8192) { 0x20 }
        val newerSafBytes = ByteArray(8192) { 0x30 }

        intSaves.putFile("pokemon.sav", intBytes)
        safSaves.putFile("pokemon.sav", safBytes)

        val conflict = InternalDataMigrator.migrate(intSaves, safSaves, null, null, null, null)
            .conflicts.single()

        // Simulate SAF changing externally while user is looking at conflict dialog.
        safSaves.putFile("pokemon.sav", newerSafBytes)

        val result = InternalDataMigrator.resolveConflict(
            conflict,
            MigrationConflictChoice.USE_INTERNAL,
            intSaves,
            safSaves
        )
        assertTrue(result.isFailure)
        assertArrayEquals(newerSafBytes, safSaves.files["pokemon.sav"])
        assertArrayEquals(intBytes, intSaves.files["pokemon.sav"])
    }

    @Test
    fun recoversBakOnlyFilesAndSkipsTmpScratchFiles() {
        val intSaves = FakeMigrationDir("fallback_saves")
        val safSaves = FakeMigrationDir("saves")
        val bakBytes = ByteArray(8192) { 0x77 }
        val tmpBytes = ByteArray(16) { 0x00 }

        intSaves.putFile(RecoverableFileReplacer.bakName("metroid.sav"), bakBytes, 1_700_000_123_000L)
        intSaves.putFile(RecoverableFileReplacer.tmpName("abandoned.sav"), tmpBytes)

        val inv = InternalDataMigrator.inspectInventory(intSaves, null, null)
        assertEquals(1, inv.saveFiles)

        val report = InternalDataMigrator.migrate(intSaves, safSaves, null, null, null, null)
        assertEquals(1, report.migratedCount)
        assertFalse(report.hasUnresolved)
        assertArrayEquals(bakBytes, safSaves.files["metroid.sav"])
        assertFalse("abandoned.sav" in safSaves.files)
        assertTrue(intSaves.files.isEmpty())
    }

    @Test
    fun failedSafWritePreservesInternalSourceAndAllowsRetry() {
        val intSaves = FakeMigrationDir("fallback_saves")
        val safSaves = FakeMigrationDir("saves")
        val bytes = ByteArray(8192) { 0x42 }

        intSaves.putFile("kirby.sav", bytes)
        safSaves.failWriteFor.add("kirby.sav")

        val first = InternalDataMigrator.migrate(intSaves, safSaves, null, null, null, null)
        assertEquals(0, first.migratedCount)
        assertEquals(1, first.failures.size)
        assertArrayEquals(bytes, intSaves.files["kirby.sav"])
        assertFalse("kirby.sav" in safSaves.files)

        // Retry once SAF becomes writable.
        safSaves.failWriteFor.clear()
        val retry = InternalDataMigrator.migrate(intSaves, safSaves, null, null, null, null)
        assertEquals(1, retry.migratedCount)
        assertFalse(retry.hasUnresolved)
        assertArrayEquals(bytes, safSaves.files["kirby.sav"])
        assertTrue(intSaves.files.isEmpty())
    }
}

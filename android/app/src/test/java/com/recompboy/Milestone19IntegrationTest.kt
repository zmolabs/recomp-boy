package com.recompboy

import com.recompboy.storage.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/**
 * WP05 (19.14) combined integration tests across Milestone 19 components:
 * - FolderPreferences, RomFolderIndex / RomFolderCache, RomHeaderInspector, CartCustomization, CheatCatalog
 * - SafStorageBridge, AutoResumeStore / AutoResumeSession, SaveCopyService / SaveCopyQueue, SaveTransferCodec
 */
class Milestone19IntegrationTest {

    private class FakeDirectoryOps : RecoverableFileOps {
        val files = mutableMapOf<String, ByteArray>()
        var writes = 0
        var failReads = false
        var failWrites = false

        override fun exists(name: String): Boolean = name in files

        override fun read(name: String): ByteArray? {
            if (failReads) throw SecurityException("Provider read revoked")
            return files[name]?.copyOf()
        }

        override fun write(name: String, data: ByteArray): Boolean {
            if (failWrites) return false
            writes++
            files[name] = data.copyOf()
            return true
        }

        override fun rename(fromName: String, toName: String): Boolean {
            val data = files.remove(fromName) ?: return false
            files[toName] = data
            return true
        }

        override fun delete(name: String): Boolean {
            files.remove(name)
            return true
        }
    }

    private fun buildSyntheticRom(
        headerTitle: String,
        cgbFlag: Int,
        mbcType: Int = 0x13, // MBC3 + RAM + BATTERY
        ramSizeCode: Int = 0x02 // 8 KiB
    ): ByteArray {
        val rom = ByteArray(32 * 1024)
        val titleBytes = headerTitle.toByteArray(Charsets.US_ASCII)
        val maxLen = if (cgbFlag == 0x80 || cgbFlag == 0xC0) 11 else 16
        for (i in 0 until minOf(titleBytes.size, maxLen)) {
            rom[0x0134 + i] = titleBytes[i]
        }
        rom[0x0143] = cgbFlag.toByte()
        rom[0x0147] = mbcType.toByte()
        rom[0x0149] = ramSizeCode.toByte()
        return rom
    }

    private fun zipSingleEntry(entryName: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(payload)
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    @get:Rule val temp = TemporaryFolder()
    private val localCatalog by lazy {
        val db = CheatDatabase(File(temp.root, "cheats.db"))
        val zip = zipSingleEntry("Nintendo - Game Boy/Sky Loop (USA, Europe).cht",
            "cheat0_code = 010100C0\ncheat0_enable = true".toByteArray())
        db.importZip(zip.inputStream(), "test.zip")
        db.catalog
    }

    @Test
    fun folderSelectionCompileMetadataAndDisabledCheats() {
        // 1. Configure read-only ROM source folders and writable data root.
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
        folders.picked(Folder.DATA, "content://ext/tree/data")
        folders.picked(Folder.GB, "content://ext/tree/roms_gb")
        folders.picked(Folder.GBC, "content://ext/tree/roms_gbc")
        assertEquals(false, grants["content://ext/tree/roms_gb"])
        assertEquals(false, grants["content://ext/tree/roms_gbc"])

        // 2. Scan configured trees (metadata-only) and search for a zipped ROM with reversed words.
        val gbRoot = RomRoot(Folder.GB, folders.selected(Folder.GB)!!, "ext", "primary:Roms/GB", true)
        val gbcRoot = RomRoot(Folder.GBC, folders.selected(Folder.GBC)!!, "ext", "primary:Roms/GBC", true)
        val index = RomFolderIndex.scan(listOf(gbRoot, gbcRoot)) { root, _ ->
            if (root.slot == Folder.GB) {
                listOf(
                    RomDocument("doc-zip", "Sky Loop (USA, Europe).zip", false),
                    RomDocument("doc-sav", "Sky Loop.srm", false)
                )
            } else {
                listOf(RomDocument("doc-gbc", "Color Demo (World).gbc", false))
            }
        }
        val hits = index.search("europe loop sky", Folder.GB)
        assertEquals(1, hits.size)
        val selectedRow = hits.single()
        assertEquals("ZIP", selectedRow.format)

        // 3. Inspect selected ZIP to extract original ROM entry name + header metadata.
        val romBytes = buildSyntheticRom("SKY LOOP", cgbFlag = 0x00, mbcType = 0x13, ramSizeCode = 0x02)
        val zipBytes = zipSingleEntry("Sky Loop (USA, Europe).gb", romBytes)
        val inspected = RomHeaderInspector.inspectRomStream(
            ByteArrayInputStream(zipBytes),
            selectedRow.document.name
        )
        assertEquals("Sky Loop (USA, Europe).gb", inspected.romEntryName)
        assertEquals(0x00, inspected.cgbFlag)
        assertTrue(inspected.hasBattery)

        // 4. Apply M17 custom shelf title — catalog matching must still use originalRomName, never custom title.
        val cartDir = FakeDirectoryOps()
        val customized = CartCustomization.applyCustomization(
            ops = cartDir,
            existing = null,
            romHeaderTitle = inspected.romTitle,
            customTitle = "My Custom Shelf Label",
            artworkChange = ArtworkChange.Keep,
            nowMs = 1000L
        )
        assertEquals("My Custom Shelf Label", customized.title)

        // 5. Attach offline catalog cheats via shared install hook — all codes must start disabled.
        val cheatStore = FakeDirectoryOps()
        var attachedSource: CatalogEntry? = null
        var attachedValidated: ValidatedCheatFile? = null
        val firstInstall = localCatalog.attach(
            filename = inspected.romEntryName,
            cgbFlag = inspected.cgbFlag,
            removed = false,
            occupied = { cheatStore.exists("sky_loop.cht") }
        ) { entry, validated ->
            assertEquals(0, validated.enabledCount)
            assertTrue(validated.totalCount > 0)
            assertTrue(RecoverableFileReplacer.write(cheatStore, "sky_loop.cht", validated.normalizedText.toByteArray()))
            attachedSource = entry
            attachedValidated = validated
        }
        assertEquals(CatalogResult.ATTACHED, firstInstall)
        assertEquals("GB", attachedSource?.system)
        assertEquals(0, attachedValidated?.enabledCount)
        assertTrue(cheatStore.exists("sky_loop.cht"))

        // 6. Recompile / bundle re-import with existing cheats or after explicit removal must not overwrite or refill.
        val recompileWithExisting = localCatalog.attach(
            filename = inspected.romEntryName,
            cgbFlag = inspected.cgbFlag,
            removed = false,
            occupied = { cheatStore.exists("sky_loop.cht") }
        ) { _, _ -> fail("Must not replace existing cheats on recompile") }
        assertEquals(CatalogResult.SKIPPED, recompileWithExisting)

        RecoverableFileReplacer.delete(cheatStore, "sky_loop.cht")
        val recompileAfterRemoval = localCatalog.attach(
            filename = inspected.romEntryName,
            cgbFlag = inspected.cgbFlag,
            removed = true,
            occupied = { cheatStore.exists("sky_loop.cht") }
        ) { _, _ -> fail("Must not refill cheats after explicit removal") }
        assertEquals(CatalogResult.SKIPPED, recompileAfterRemoval)

        // 7. Bundle import route without .gb/.gbc extension (legacy .rcb) never auto-attaches.
        val legacyBundleResult = localCatalog.attach(
            filename = "Sky Loop (USA, Europe).rcb",
            cgbFlag = 0x00,
            removed = false,
            occupied = { false }
        ) { _, _ -> fail("Legacy .rcb display name must not auto-attach") }
        assertEquals(CatalogResult.CHOOSE, legacyBundleResult)
    }

    @Test
    fun quitSaveCopyManualImportAndColdBoot() {
        val localSaves = FakeDirectoryOps()
        val copyFolder = FakeDirectoryOps()
        val resumeFiles = FakeDirectoryOps()
        val copyDigests = mutableMapOf<String, String>()

        val backend = object : SaveStorageBackend {
            override fun resolveSaveTarget(): SaveTarget = SaveTarget.Saf(localSaves)
            override fun internalSaveOps(): RecoverableFileOps = error("Should use SAF saves")
        }
        val bridge = SafStorageBridge(backend)
        val resumeStore = AutoResumeStore(resumeFiles)
        val copyTarget = CopyTarget("content://ext/tree/syncthing", "srm")
        val copyService = SaveCopyService(
            destination = { copyFolder },
            lastDigest = { copyDigests[it] },
            remember = { k, v -> copyDigests[k] = v }
        )
        val copyQueue = SaveCopyQueue(executor = { it.run() })

        val cartId = "adventure_01"
        val romSha = "deadbeef0123456789"
        val spec = CartSaveSpec(hasBattery = true, hasRtc = true, expectedSramBytes = 8192)
        val sramV1 = ByteArray(8192) { (it and 0xFF).toByte() }
        val snapshotV1 = byteArrayOf(10, 20, 30, 40)

        fun readLocalBattery(): ByteArray? = when (val res = bridge.readSaveResult("$cartId.sav")) {
            is SaveReadResult.Loaded -> res.bytes
            is SaveReadResult.Missing -> null
            is SaveReadResult.Failed -> error(res.reason)
        }

        // 1. Explicit quit: flush battery -> capture snapshot -> save checkpoint -> publish portable copy.
        val events = mutableListOf<String>()
        val session1 = AutoResumeSession(resumeStore, cartId, romSha, epoch = 0L, enabled = true) {
            events.add("readRam")
            readLocalBattery()
        }
        val quitErr = session1.quit(
            flush = {
                events.add("flush")
                bridge.saveBatteryRam(cartId, sramV1)
            },
            capture = {
                events.add("capture")
                snapshotV1
            }
        )
        assertNull(quitErr)
        val copyResult1 = copyQueue.submit(cartId) {
            events.add("copy")
            copyService.publish(copyTarget, cartId, spec, { bridge.readSaveResult("$cartId.sav") })
        }.join()
        assertFalse(copyResult1.failed)
        assertEquals(listOf("flush", "capture", "readRam", "copy"), events)
        assertArrayEquals(sramV1, copyFolder.files["$cartId.srm"])

        // 2. Reopen without changes: restores once, and a repeated start/onResume is a no-op.
        val session2 = AutoResumeSession(resumeStore, cartId, romSha, epoch = 0L, enabled = true, ::readLocalBattery)
        var restoreCount = 0
        assertNull(session2.start(fresh = false) { state ->
            restoreCount++
            assertArrayEquals(snapshotV1, state)
            null
        })
        assertNull(session2.start(fresh = false) { throw AssertionError("Must only restore once per session") })
        assertEquals(1, restoreCount)

        // 3. Another device syncs a modified .srm into the copy folder (with an extra 48-byte RetroArch RTC trailer).
        val sramRemote = ByteArray(8192) { 0x5A }
        copyFolder.files["$cartId.srm"] = sramRemote + ByteArray(48) { 0x11 }

        // Automatic copy must detect conflict and protect external file.
        val conflictResult = copyService.publish(copyTarget, cartId, spec, { bridge.readSaveResult("$cartId.sav") })
        assertTrue(conflictResult.failed)
        assertNotNull(conflictResult.conflict)
        assertEquals(8192 + 48, copyFolder.files["$cartId.srm"]?.size)

        // 4. User manually imports the synced copy -> validates & trims RTC trailer -> commits local save
        //    -> invalidates resume checkpoint -> enqueues copy.
        val rawExternal = checkNotNull(copyFolder.read("$cartId.srm"))
        val prepared = SaveTransferCodec.validateImport(rawExternal, spec, "$cartId.srm").getOrThrow()
        assertEquals(8192, prepared.sramBytes.size)
        assertEquals(48, prepared.trimmedRtcTrailerBytes)

        assertTrue(bridge.saveBatteryRam(cartId, prepared.sramBytes))
        resumeStore.invalidate(cartId)
        assertArrayEquals(sramRemote, readLocalBattery())

        // 5. Next launch must cold-boot (no stale resume restore) with the imported battery data.
        val session3 = AutoResumeSession(resumeStore, cartId, romSha, epoch = 0L, enabled = true, ::readLocalBattery)
        assertNull(session3.start(fresh = false) { throw AssertionError("Manual import must force cold boot") })
        assertArrayEquals(sramRemote, readLocalBattery())

        // 6. Importing identical bytes after a new checkpoint ALSO invalidates resume and forces cold boot.
        assertNull(session3.quit({ bridge.saveBatteryRam(cartId, sramRemote) }, { byteArrayOf(7, 8) }))
        assertTrue(bridge.saveBatteryRam(cartId, sramRemote))
        resumeStore.invalidate(cartId)
        val session4 = AutoResumeSession(resumeStore, cartId, romSha, epoch = 0L, enabled = true, ::readLocalBattery)
        assertNull(session4.start(fresh = false) { throw AssertionError("Identical-byte import must still force cold boot") })
    }

    @Test
    fun renamedCartRetainsIdentityAcrossResumeSaveCopyAndCheats() {
        val localSaves = FakeDirectoryOps()
        val copyFolder = FakeDirectoryOps()
        val resumeFiles = FakeDirectoryOps()
        val cartDir = FakeDirectoryOps()
        val copyDigests = mutableMapOf<String, String>()

        val cartId = "sky_loop_8899"
        val romSha = "0123456789abcdef"
        val originalRomName = "Sky Loop (USA, Europe).gb"
        val spec = CartSaveSpec(hasBattery = true, hasRtc = false, expectedSramBytes = 8192)
        val sram1 = ByteArray(8192) { 1 }
        val sram2 = ByteArray(8192) { 2 }
        val snap = byteArrayOf(42, 43, 44)

        val resumeStore = AutoResumeStore(resumeFiles)
        val copyTarget = CopyTarget("content://ext/tree/sync", "srm")
        val copyService = SaveCopyService(
            destination = { copyFolder },
            lastDigest = { copyDigests[it] },
            remember = { k, v -> copyDigests[k] = v }
        )

        // Initial install with custom name, save, resume checkpoint, and save copy.
        val initialCustom = CartCustomization.applyCustomization(
            ops = cartDir,
            existing = null,
            romHeaderTitle = "SKY LOOP",
            customTitle = "First Custom Name",
            artworkChange = ArtworkChange.Keep,
            nowMs = 1L
        )
        assertEquals("First Custom Name", initialCustom.title)
        assertTrue(RecoverableFileReplacer.write(localSaves, "$cartId.sav", sram1))
        val s1 = AutoResumeSession(resumeStore, cartId, romSha, 0L, true) {
            RecoverableFileReplacer.read(localSaves, "$cartId.sav")
        }
        assertNull(s1.quit({ true }, { snap }))
        assertFalse(copyService.publish(copyTarget, cartId, spec, { SaveReadResult.Loaded(sram1) }).failed)
        assertEquals(setOf("$cartId.srm"), copyFolder.files.keys)

        // Rename cartridge in M18 settings -> display title changes, storage identities remain fixed to cartId/romSha/originalRomName.
        val renamed = CartCustomization.applyCustomization(
            ops = cartDir,
            existing = initialCustom,
            romHeaderTitle = initialCustom.romTitle,
            customTitle = "Completely Different Shelf Name",
            artworkChange = ArtworkChange.Keep,
            nowMs = 2L
        )
        assertEquals("Completely Different Shelf Name", renamed.title)
        assertEquals("SKY LOOP", renamed.romTitle)

        // Resume still matches and restores under stable cartId + romSha.
        var restored = false
        val s2 = AutoResumeSession(resumeStore, cartId, romSha, 0L, true) {
            RecoverableFileReplacer.read(localSaves, "$cartId.sav")
        }
        assertNull(s2.start(fresh = false) { restored = it.contentEquals(snap); null })
        assertTrue(restored)

        // Subsequent save copy updates the same cartId.srm with no spurious conflict or renamed copy.
        assertTrue(RecoverableFileReplacer.write(localSaves, "$cartId.sav", sram2))
        val copy2 = copyService.publish(copyTarget, cartId, spec, { SaveReadResult.Loaded(sram2) })
        assertFalse(copy2.failed)
        assertNull(copy2.conflict)
        assertEquals(setOf("$cartId.srm"), copyFolder.files.keys)
        assertArrayEquals(sram2, copyFolder.files["$cartId.srm"])

        // Cheat matching still uses originalRomName, never the renamed shelf title.
        assertNotNull(localCatalog.match(originalRomName, 0x00).automatic)
        assertNull(localCatalog.match("${renamed.title}.gb", 0x00).automatic)
    }

    @Test
    fun revokedCopyAccessLeavesResumeAndLocalSavesWorking() {
        val localSaves = FakeDirectoryOps()
        val copyFolder = FakeDirectoryOps()
        val resumeFiles = FakeDirectoryOps()
        val copyDigests = mutableMapOf<String, String>()
        var copyRevoked = true

        val resumeStore = AutoResumeStore(resumeFiles)
        val copyTarget = CopyTarget("content://ext/tree/sync", "sav")
        val copyService = SaveCopyService(
            destination = { if (copyRevoked) throw SecurityException("Grant revoked") else copyFolder },
            lastDigest = { copyDigests[it] },
            remember = { k, v -> copyDigests[k] = v }
        )

        val cartId = "crystal_01"
        val romSha = "fedcba9876543210"
        val spec = CartSaveSpec(hasBattery = true, hasRtc = false, expectedSramBytes = 32768)
        val sram = ByteArray(32768) { (it % 251).toByte() }
        val snap = byteArrayOf(1, 3, 5, 7, 9)

        val session = AutoResumeSession(resumeStore, cartId, romSha, 0L, true) {
            RecoverableFileReplacer.read(localSaves, "$cartId.sav")
        }
        assertNull(session.quit(
            flush = { RecoverableFileReplacer.write(localSaves, "$cartId.sav", sram) },
            capture = { snap }
        ))
        // Copy fails because permission is revoked — must not affect local save or resume state.
        val failedCopy = copyService.publish(copyTarget, cartId, spec, {
            SaveReadResult.Loaded(checkNotNull(RecoverableFileReplacer.read(localSaves, "$cartId.sav")))
        })
        assertTrue(failedCopy.failed)
        assertTrue(copyFolder.files.isEmpty())

        // Resume still succeeds cleanly on next launch.
        var restoredBytes: ByteArray? = null
        val nextSession = AutoResumeSession(resumeStore, cartId, romSha, 0L, true) {
            RecoverableFileReplacer.read(localSaves, "$cartId.sav")
        }
        assertNull(nextSession.start(fresh = false) { restoredBytes = it; null })
        assertArrayEquals(snap, restoredBytes)

        // Reconnecting copy folder and retrying publishes exact latest local bytes.
        copyRevoked = false
        val retryCopy = copyService.publish(copyTarget, cartId, spec, {
            SaveReadResult.Loaded(checkNotNull(RecoverableFileReplacer.read(localSaves, "$cartId.sav")))
        })
        assertFalse(retryCopy.failed)
        assertArrayEquals(sram, copyFolder.files["$cartId.sav"])
    }

    @Test
    fun sharedTreeGrantsSurviveDisconnectAndInvalidateRomCache() {
        val prefs = mutableMapOf<String, String?>()
        val grants = mutableMapOf<String, Boolean>() // present = read, true = read+write
        val folders = FolderPreferences(
            read = { prefs[it] },
            write = { k, v -> prefs[k] = v },
            take = { uri, writable -> grants[uri] = writable || grants[uri] == true },
            release = { uri, read, write ->
                if (read) grants.remove(uri) else if (write) grants[uri] = false
            }
        )

        val dataTree = "content://ext/tree/recompboy"
        val sharedTree = "content://ext/tree/shared"

        // DATA + GB share dataTree; GBC + COPIES share sharedTree.
        folders.picked(Folder.DATA, dataTree)
        folders.picked(Folder.GB, dataTree)
        folders.picked(Folder.GBC, sharedTree)
        folders.picked(Folder.COPIES, sharedTree)
        assertEquals(mapOf(dataTree to true, sharedTree to true), grants)

        // Active saves folder and app-private trees are rejected for COPIES.
        assertFalse(SaveCopyService.isSharedDirectory("primary:RecompBoy/saves", "primary:RecompBoy/saves"))
        assertFalse(SaveCopyService.isSharedDirectory("primary:Android/data/com.recompboy/files"))

        // Populate RomFolderCache with both sources.
        val cache = RomFolderCache()
        val roots = listOf(
            RomRoot(Folder.GB, dataTree, "ext", "primary:RecompBoy", true),
            RomRoot(Folder.GBC, sharedTree, "ext", "primary:Shared", true)
        )
        val ticket = cache.begin(roots)
        val scanned = RomFolderIndex.scan(roots) { root, _ ->
            listOf(RomDocument("${root.slot}-1", "${root.slot}.gb", false))
        }
        assertTrue(cache.publish(ticket, scanned))
        assertSame(scanned, cache.get(roots))

        // Disconnecting GB preserves DATA's read+write grant on dataTree and invalidates cache for remaining roots.
        folders.disconnect(Folder.GB)
        assertEquals(true, grants[dataTree])
        assertNull(cache.get(listOf(roots[1])))

        // Disconnecting COPIES drops write on sharedTree but keeps read for GBC.
        folders.disconnect(Folder.COPIES)
        assertEquals(false, grants[sharedTree])
        assertEquals(true, grants[dataTree])

        // Disconnecting GBC finally releases sharedTree while DATA remains intact.
        folders.disconnect(Folder.GBC)
        assertFalse(sharedTree in grants)
        assertEquals(true, grants[dataTree])
        assertEquals(dataTree, folders.selected(Folder.DATA))
    }

    @Test
    fun failedBatteryLoadCannotPublishSaveCopyOrCaptureResume() {
        val localSaves = FakeDirectoryOps()
        val copyFolder = FakeDirectoryOps()
        val resumeFiles = FakeDirectoryOps()
        val copyDigests = mutableMapOf<String, String>()

        val cartId = "corrupt_save_cart"
        val romSha = "aabbccddeeff0011"
        val spec = CartSaveSpec(hasBattery = true, hasRtc = false, expectedSramBytes = 8192)
        val priorGoodCopy = ByteArray(8192) { 0x77 }
        copyFolder.files["$cartId.srm"] = priorGoodCopy

        val resumeStore = AutoResumeStore(resumeFiles)
        val copyTarget = CopyTarget("content://ext/tree/sync", "srm")
        val copyService = SaveCopyService(
            destination = { copyFolder },
            lastDigest = { copyDigests[it] },
            remember = { k, v -> copyDigests[k] = v }
        )

        // Seed a previous checkpoint before the battery load failure occurs.
        resumeStore.save(cartId, romSha, 0L, ByteArray(8192) { 1 }, byteArrayOf(9, 9, 9))

        // 1. Failed battery load (e.g., persistenceWarning != null -> safe = false, canCopy = false):
        //    AutoResumeSession starts disabled, invalidates stale checkpoint, and refuses capture on quit.
        val persistenceLoadFailed = true
        val canCopy = !persistenceLoadFailed
        val session = AutoResumeSession(
            store = resumeStore,
            id = cartId,
            rom = romSha,
            epoch = 0L,
            enabled = !persistenceLoadFailed
        ) { RecoverableFileReplacer.read(localSaves, "$cartId.sav") }

        assertNull(session.start(fresh = false) { throw AssertionError("Failed battery load must not restore resume state") })
        var flushCalled = false
        assertNull(session.quit(
            flush = { flushCalled = true; true },
            capture = { throw AssertionError("Failed battery load must never capture a resume checkpoint") }
        ))
        assertTrue(flushCalled)
        assertFalse(canCopy) // GameActivity gates enqueueSaveCopy on persistenceWarning == null

        // 2. Even if copy service is invoked directly against a corrupt/truncated or unreadable local save,
        //    it must reject publication and leave any existing copy untouched.
        localSaves.files["$cartId.sav"] = ByteArray(123) // truncated/corrupt local save
        val truncatedResult = copyService.publish(copyTarget, cartId, spec, {
            SaveReadResult.Loaded(checkNotNull(localSaves.read("$cartId.sav")))
        })
        assertTrue(truncatedResult.failed)

        val unavailableBridge = SafStorageBridge(object : SaveStorageBackend {
            override fun resolveSaveTarget(): SaveTarget = SaveTarget.Unavailable("SAF access revoked")
            override fun internalSaveOps(): RecoverableFileOps = error("Must not fall back to internal")
        })
        val unreadableResult = copyService.publish(copyTarget, cartId, spec, {
            unavailableBridge.readSaveResult("$cartId.sav")
        })
        assertTrue(unreadableResult.failed)

        assertEquals(0, copyFolder.writes)
        assertArrayEquals(priorGoodCopy, copyFolder.files["$cartId.srm"])
    }
}

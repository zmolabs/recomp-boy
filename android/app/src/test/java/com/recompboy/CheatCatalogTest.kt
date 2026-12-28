package com.recompboy

import com.recompboy.storage.*
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.*
import org.junit.Test

class CheatCatalogTest {
    @get:Rule val temp = TemporaryFolder()
    private val file by lazy { File(temp.root, "cheats.db") }
    private val database by lazy { CheatDatabase(file) }

    private fun archive(vararg contents: Pair<String, String>): ByteArray {
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { out ->
            for ((name, text) in contents) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return data.toByteArray()
    }

    private val enabled = "cheat0_code = 010100C0\r\ncheat0_enable = \"true\"\r\ncheat7_enable=1\r\n"
    private fun fixture(): CheatCatalog {
        val bytes = archive(
            "Nintendo - Game Boy/Star Road (USA) (Rev 1) (Game Genie).cht" to "cheat0_code = 001-23F",
            "Nintendo - Game Boy Color/Star Road (USA) (Rev 1).cht" to enabled,
            "Nintendo - Game Boy/Star Road (Japan) (En,Ja).cht" to enabled,
            "Nintendo - Game Boy/Star Road (World) (Game Genie).cht" to "cheat0_code = 001-23F",
            "Nintendo - Game Boy/Star Road (World) (GameShark).cht" to enabled,
            "Nintendo - Game Boy Color/Sky Race (USA).cht" to enabled
        )
        database.importZip(bytes.inputStream(), "Test library.zip")
        return database.catalog
    }

    @Test fun exactMatchRequiresSystemAndPreservesRegionRevisionAndLanguage() {
        val db = fixture()
        assertEquals("GB", db.match("path/STAR_road [USA] (rev 1).GB", 0).automatic?.system)
        assertEquals("GBC", db.match("Star Road (USA) (Rev 1).gbc", 0x80).automatic?.system)
        assertEquals("GBC", db.match("Star Road (USA) (Rev 1).gbc", 0xc0).automatic?.system)
        assertNull(db.match("Star Road (USA) (Rev 1).gbc", 0).automatic)
        assertNull(db.match("Star Road (USA) (Rev 1).gb", null).automatic)
        assertNull(db.match("Star Road (USA) (Rev 1).rcb", 0).automatic)
        assertNull(db.match("Star Road (USA).gb", 0).automatic)
        assertNull(db.match("Star Road (Japan).gb", 0).automatic)
        assertNull(db.match("Star Road (Japan) (Ja).gb", 0).automatic)
        assertNotNull(db.match("Star Road (Japan) (En,Ja).gb", 0).automatic)
    }

    @Test fun tiesAndPartialMatchesRankChoicesWithoutGuessing() {
        val db = fixture()
        val tie = db.match("Star Road (World).gb", 0)
        assertNull(tie.automatic)
        assertTrue(tie.suggestions.take(2).all { it.title.contains("(World)") })
        assertTrue(tie.suggestions.any { it.matches(CheatCatalog.words("game genie world")) })
        assertEquals(CatalogResult.CHOOSE,
            db.attach("Star Road.gb", 0, false, { false }) { _, _ -> fail() })
        assertEquals(CatalogResult.SKIPPED,
            db.attach("My renamed file.gb", 0, false, { false }) { _, _ -> fail() })
        assertTrue(db.match("", null).suggestions.isEmpty())
    }

    @Test fun assignmentDisablesEveryFlagAndRespectsDuplicatesManualFilesAndRemoval() {
        val db = fixture()
        var saved: ValidatedCheatFile? = null
        fun install(removed: Boolean = false) =
            db.attach("Sky Race (USA).gbc", 0x80, removed, { saved != null }) { _, file -> saved = file }
        assertEquals(CatalogResult.ATTACHED, install())
        val original = checkNotNull(saved)
        assertEquals(0, original.enabledCount)
        assertTrue(original.normalizedText.contains("cheat7_enable = false"))
        assertEquals(CatalogResult.SKIPPED, install())
        assertSame(original, saved)
        saved = null
        assertEquals(CatalogResult.SKIPPED, install(removed = true))
        assertNull(saved)
        val manual = CheatFileValidator.parseAndValidate(enabled.toByteArray()).getOrThrow()
        saved = manual
        assertEquals(CatalogResult.SKIPPED, install())
        assertSame(manual, saved)
        assertEquals(1, manual.enabledCount)
    }

    @Test fun noDatabaseOrClearedDatabaseSkipsAutomaticAssignment() {
        fun install() = database.catalog.attach("Sky Race (USA).gbc", 0xc0, false,
            { error("Should not query cart storage") }) { _, _ -> fail() }
        assertEquals(CatalogResult.SKIPPED, install())
        fixture()
        database.clear()
        assertTrue(database.catalog.available.isEmpty())
        assertEquals(CatalogResult.SKIPPED, install())
    }

    @Test fun corruptionAndWriteFailureDoNotAbortGameInstallation() {
        assertEquals(CatalogResult.UNAVAILABLE,
            fixture().attach("Sky Race (USA).gbc", 0xc0, false, { false }) { _, _ -> error("revoked") })
        var occupied = false
        assertEquals(CatalogResult.SKIPPED, fixture().attach("Sky Race (USA).gbc", 0xc0, false,
            { occupied.also { occupied = true } }) { _, _ -> fail() })
        file.writeText("broken")
        assertEquals(CatalogResult.UNAVAILABLE, database.catalog.attach("Sky Race (USA).gbc", 0xc0, false,
            { false }) { _, _ -> fail() })
    }

    @Test fun zipImportsOnlySupportedSystemsAndRejectedVariantsPreventGuessing() {
        val data = archive(
            "repo/cht/Nintendo - Game Boy/Skyward (Game Genie).cht" to "unsupported",
            "repo/cht/Nintendo - Game Boy/Skyward (GameShark).CHT" to enabled,
            "repo/cht/Nintendo - Game Boy Color/Cloud.cht" to enabled,
            "repo/cht/Nintendo - Game Boy/readme.txt" to enabled,
            "repo/cht/Nintendo - Game Boy Advance/Skyward.cht" to enabled
        )
        val result = database.importZip(data.inputStream(), "Demo.zip")
        assertEquals(2, result.accepted)
        assertEquals(1, result.skipped)
        val reopened = CheatDatabase(file).catalog
        assertEquals(listOf("GB", "GBC"), reopened.available.map { it.system })
        assertNull(reopened.match("Skyward.gb", 0).automatic)
        for (entry in reopened.available) {
            assertEquals("Demo.zip", entry.source)
            assertEquals(0, reopened.load(entry).enabledCount)
            assertThrows(IllegalStateException::class.java) { reopened.load(entry.copy(sha256 = "wrong")) }
        }
    }

    @Test fun folderSelectionReadsOnlyMatchingFilesAndNeverNeedsPermanentAccess() {
        val root = RomDocument("root", "RetroArch", true)
        val folder = RomDocument("collection", "cheats", true)
        val system = RomDocument("system", "Nintendo - Game Boy Color", true)
        val tree = mapOf(
            root.id to listOf(folder, RomDocument("ignore", "saves", true)),
            folder.id to listOf(system, RomDocument("ignore", "Other System", true)),
            system.id to listOf(RomDocument("game", "Cloud.cht", false), RomDocument("ignored", "notes.txt", false))
        )
        for (selection in listOf(root, folder, system)) {
            val result = database.importFolder(selection, tree::getValue) {
                assertEquals("game", it)
                enabled.byteInputStream()
            }
            assertEquals(selection.name, result.source)
            assertEquals(1, result.accepted)
            val entry = requireNotNull(database.catalog.match("Cloud.gbc", 0x80).automatic)
            assertEquals(0, database.catalog.load(entry).enabledCount)
        }
    }

    @Test fun failedRefreshPreservesPreviousDatabaseAndCleansTemporaryFiles() {
        fixture()
        val before = file.readBytes()
        val path = "Nintendo - Game Boy/Sky.cht"
        val good = archive(path to enabled)
        for (bad in listOf(
            archive("Other/Sky.cht" to enabled),
            archive(path to "invalid"),
            archive("../$path" to enabled),
            archive(path to enabled, "nested/$path" to enabled),
            archive(path to "x".repeat(CheatFileValidator.MAX_CHEAT_FILE_BYTES + 1)),
            good.copyOf(good.size - 10)
        )) {
            assertThrows(Exception::class.java) { database.importZip(bad.inputStream(), "Bad.zip") }
            assertArrayEquals(before, file.readBytes())
        }
        assertThrows(SecurityException::class.java) {
            database.importFolder(RomDocument("gb", "Nintendo - Game Boy", true),
                { listOf(RomDocument("1", "One.cht", false), RomDocument("2", "Two.cht", false)) }) {
                if (it == "2") throw SecurityException()
                enabled.byteInputStream()
            }
        }
        assertArrayEquals(before, file.readBytes())
        assertEquals(listOf(file), temp.root.listFiles()!!.toList())
    }

    @Test fun replacementInvalidatesOldPayloadsAndSupportsSearchingBothFormats() {
        val old = fixture().available.first()
        val mixed = "cheat1_code = 001-23F\n$enabled"
        val data = archive("Nintendo - Game Boy/Sunny.cht" to mixed)
        database.importZip(data.inputStream(), "New.zip")
        val current = database.catalog
        assertThrows(Exception::class.java) { current.load(old) }
        val new = current.available.single()
        assertTrue(new.matches(CheatCatalog.words("sunny genie shark")))
        assertEquals(2, current.load(new).totalCount)
        assertEquals(0, current.load(new).enabledCount)
    }
}

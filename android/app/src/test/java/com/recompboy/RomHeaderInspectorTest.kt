package com.recompboy

import com.recompboy.storage.RomHeaderInspector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RomHeaderInspectorTest {

    private fun makeRom(
        size: Int = 0x8000,
        title: String = "TESTGAME",
        cgbFlag: Int = 0x00,
        mbcType: Int = 0x00
    ): ByteArray {
        val rom = ByteArray(size)
        val bytes = title.toByteArray(Charsets.US_ASCII)
        val titleEnd = if (cgbFlag == 0x80 || cgbFlag == 0xC0) 0x013F else 0x0144
        val maxLen = titleEnd - 0x0134
        rom[0x0143] = cgbFlag.toByte()
        rom[0x0147] = mbcType.toByte()
        System.arraycopy(bytes, 0, rom, 0x0134, minOf(bytes.size, maxLen))
        return rom
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun makeZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) {
                    zos.write(data)
                }
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun parseRomTitle_dmgUses16Bytes() {
        val rom = makeRom(title = "SUPERMARIOLAND12", cgbFlag = 0x00)
        assertEquals("SUPERMARIOLAND12", RomHeaderInspector.parseRomTitle(rom))
    }

    @Test
    fun parseRomTitle_cgb0x80And0xC0Use11Bytes() {
        val rom80 = makeRom(title = "12345678901", cgbFlag = 0x80)
        rom80[0x013F] = 'A'.code.toByte()
        rom80[0x0140] = 'B'.code.toByte()
        rom80[0x0141] = 'C'.code.toByte()
        rom80[0x0142] = 'D'.code.toByte()
        assertEquals("12345678901", RomHeaderInspector.parseRomTitle(rom80))

        val romC0 = makeRom(title = "POKEMONCRYSTAL", cgbFlag = 0xC0)
        assertEquals("POKEMONCRYS", RomHeaderInspector.parseRomTitle(romC0))
    }

    @Test
    fun parseRomTitle_handlesNonAsciiNullAndShortHeader() {
        val rom = makeRom(size = 0x200, title = "", cgbFlag = 0x00)
        rom[0x0134] = ' '.code.toByte()
        rom[0x0135] = 'A'.code.toByte()
        rom[0x0136] = 0xFF.toByte()
        rom[0x0137] = 'B'.code.toByte()
        rom[0x0138] = 0x00
        rom[0x0139] = 'Z'.code.toByte()
        assertEquals("A B", RomHeaderInspector.parseRomTitle(rom))

        val emptyRom = makeRom(size = 0x200, title = "", cgbFlag = 0x00)
        assertEquals("UNTITLED", RomHeaderInspector.parseRomTitle(emptyRom))
        assertEquals("UNTITLED", RomHeaderInspector.parseRomTitle(ByteArray(0x100)))
    }

    @Test
    fun inspectRomStream_rawGbAndGbc() {
        val gb = makeRom(title = "TETRIS", cgbFlag = 0x00, mbcType = 0x00)
        val gbInfo = RomHeaderInspector.inspectRomStream(
            ByteArrayInputStream(gb),
            "Tetris (World) [!].gb"
        )
        assertEquals("TETRIS", gbInfo.romTitle)
        assertEquals("Tetris", gbInfo.suggestedTitle)
        assertEquals(sha256(gb), gbInfo.romSha256)
        assertEquals(gb.size.toLong(), gbInfo.romSizeBytes)
        assertFalse(gbInfo.isColor)
        assertFalse(gbInfo.hasBattery)
        assertFalse(gbInfo.hasRtc)

        val gbc = makeRom(title = "PKMN_CRYSTAL", cgbFlag = 0xC0, mbcType = 0x10)
        val gbcInfo = RomHeaderInspector.inspectRomStream(
            ByteArrayInputStream(gbc),
            "Pokemon - Crystal Version (USA, Europe) (Rev 1).gbc"
        )
        assertEquals("PKMN_CRYSTA", gbcInfo.romTitle)
        assertEquals("Pokemon - Crystal Version", gbcInfo.suggestedTitle)
        assertTrue(gbcInfo.isColor)
        assertTrue(gbcInfo.hasBattery)
        assertTrue(gbcInfo.hasRtc)
    }

    @Test
    fun inspectRomStream_zipExtractsFirstGbOrGbcEntry() {
        val gbc = makeRom(title = "ZELDADX", cgbFlag = 0x80, mbcType = 0x1B)
        val zip = makeZip(
            listOf(
                "subdir/" to ByteArray(0),
                "readme.txt" to "hello".toByteArray(),
                "nested/Link's Awakening DX (USA) (Rev 2).gbc" to gbc
            )
        )
        val info = RomHeaderInspector.inspectRomStream(
            ByteArrayInputStream(zip),
            "zelda_pack.zip"
        )
        assertEquals("zelda_pack.zip", info.sourceDisplayName)
        assertEquals("Link's Awakening DX (USA) (Rev 2).gbc", info.romEntryName)
        assertEquals("ZELDADX", info.romTitle)
        assertEquals("Link's Awakening DX", info.suggestedTitle)
        assertEquals(sha256(gbc), info.romSha256)
        assertTrue(info.hasBattery)
        assertFalse(info.hasRtc)
    }

    @Test
    fun inspectRomStream_rejectsEmptySmallMissingZipEntryAndOversized() {
        try {
            RomHeaderInspector.inspectRomStream(ByteArrayInputStream(ByteArray(0)), "empty.gb")
            fail("Expected IllegalArgumentException for empty ROM")
        } catch (_: IllegalArgumentException) {
        }

        try {
            RomHeaderInspector.inspectRomStream(ByteArrayInputStream(ByteArray(0x14F)), "short.gb")
            fail("Expected IllegalArgumentException for too-small ROM")
        } catch (_: IllegalArgumentException) {
        }

        val noRomZip = makeZip(listOf("notes.txt" to "nope".toByteArray()))
        try {
            RomHeaderInspector.inspectRomStream(ByteArrayInputStream(noRomZip), "bad.zip")
            fail("Expected IllegalArgumentException for zip without ROM")
        } catch (_: IllegalArgumentException) {
        }

        val oversizedStream = object : InputStream() {
            var remaining = RomHeaderInspector.MAX_ROM_BYTES + 1L
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = minOf(len.toLong(), remaining).toInt()
                remaining -= n
                return n
            }
        }
        try {
            RomHeaderInspector.inspectRomStream(oversizedStream, "huge.gb")
            fail("Expected IllegalArgumentException for oversized ROM")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun suggestCartridgeTitle_stripsExtensionsTagsAndNormalizes() {
        assertEquals(
            "Super Mario Land",
            RomHeaderInspector.suggestCartridgeTitle("Super Mario Land (World).gb", "SUPERMARIOLAND")
        )
        assertEquals(
            "Legend of Zelda, The - Link's Awakening DX",
            RomHeaderInspector.suggestCartridgeTitle(
                "Legend of Zelda, The - Link's Awakening DX (USA, Europe) (Rev 2) (SGB Enhanced).gbc",
                "ZELDA"
            )
        )
        assertEquals(
            "Tetris",
            RomHeaderInspector.suggestCartridgeTitle("Tetris (World) [!].zip", "TETRIS")
        )
        assertEquals(
            "My Cool Game",
            RomHeaderInspector.suggestCartridgeTitle("My_Cool_Game.gbc.zip", "FALLBACK")
        )
        assertEquals(
            "My (Special) Game",
            RomHeaderInspector.suggestCartridgeTitle("My (Special) Game (USA) [b1].gb", "FALLBACK")
        )
        assertEquals(
            "HEADER NAME",
            RomHeaderInspector.suggestCartridgeTitle("rom.gb", "HEADER NAME")
        )
        assertEquals(
            "HEADER NAME",
            RomHeaderInspector.suggestCartridgeTitle("untitled (USA).gbc", "HEADER NAME")
        )
        assertEquals(
            "(USA)",
            RomHeaderInspector.suggestCartridgeTitle("(USA).gb", "HEADER NAME")
        )
    }

    @Test
    fun normalizeCustomTitle_collapsesWhitespaceClampsAndFallsBack() {
        assertEquals(
            "Hello World",
            RomHeaderInspector.normalizeCustomTitle("  Hello\t\n\r   World  ", "Fallback")
        )
        assertEquals(
            "Fallback",
            RomHeaderInspector.normalizeCustomTitle("   \n\t  ", "  Fallback  ")
        )
        assertEquals(
            "Untitled",
            RomHeaderInspector.normalizeCustomTitle("", "")
        )
        val longRaw = "A".repeat(120)
        val clamped = RomHeaderInspector.normalizeCustomTitle(longRaw, "Fallback")
        assertEquals(RomHeaderInspector.MAX_TITLE_LENGTH, clamped.length)

        val spaceAtBoundary = "A".repeat(79) + " B"
        val trimmedClamped = RomHeaderInspector.normalizeCustomTitle(spaceAtBoundary, "Fallback")
        assertEquals("A".repeat(79), trimmedClamped)
    }
}

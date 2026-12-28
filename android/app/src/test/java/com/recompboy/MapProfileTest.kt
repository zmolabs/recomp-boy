package com.recompboy

import com.recompboy.SyntheticMapProfile.edit
import com.recompboy.SyntheticMapProfile.hash
import com.recompboy.SyntheticMapProfile.json
import com.recompboy.map.BackgroundDecoder
import com.recompboy.map.MapProfile
import com.recompboy.map.MapProfile.Marker
import com.recompboy.map.MapSource
import com.recompboy.map.Wl2MapProfile
import org.junit.Assert.*
import org.junit.Test

class MapProfileTest {
    private fun load(text: String = json) = MapProfile.load(hash) { text.byteInputStream() }

    private fun sample(vararg values: Int): ByteArray =
        ByteArray(BackgroundDecoder.SAMPLE_SIZE).apply { this[0] = 0xe7.toByte() } +
            ByteArray(values.size) { values[it].toByte() }

    @Test fun externalProfileProjectsPositionsAcrossTheScrollWrap() {
        val profile = requireNotNull(load())
        assertEquals("Test Climber", profile.game)
        assertArrayEquals(intArrayOf(0xc020, 0xc021, 0xc022, 0xc023), profile.addresses)
        assertEquals(Marker(80, 42), profile.marker(sample(2, 232, 2, 160), 152, 104))
        assertEquals(Marker(23, 102), profile.marker(sample(1, 23, 2, 220), 0, 104))
        assertEquals(Marker(80, 106), profile.marker(sample(1, 216, 0, 224), 136, 104))
        assertEquals(Marker(77, 116), profile.marker(sample(2, 68, 2, 234), 247, 104))
    }

    @Test fun titleSkipsMappingButOffscreenCoordinatesOnlyHideTheMarker() {
        val profile = requireNotNull(load())
        assertFalse(profile.shouldMap(sample(0, 0, 0, 0)))
        assertTrue(profile.shouldMap(sample(1, 0, 0, 0)))
        assertNull(profile.marker(sample(1, 160, 0, 70), 0, 0))
        assertNull(profile.marker(sample(1, 80, 0, 10), 0, 0))
    }

    @Test fun exactHashOnlyAndNoLookupWithInvalidNames() {
        assertNull(MapProfile.load(hash.dropLast(1) + "3") { json.byteInputStream() })
        assertNull(MapProfile.load("../$hash") { fail("invalid path"); null })
        val result = MapProfile.load(hash.uppercase()) {
            assertEquals("$hash.json", it)
            json.byteInputStream()
        }
        assertNotNull(result)
    }

    @Test fun missingOrUnreadableImportsAreIgnored() {
        assertEquals("Custom", load(edit("Test Climber", "Custom"))?.game)
        assertNull(load("{"))
        assertNull(MapProfile.load(hash) { null })
        assertNull(MapProfile.load(hash) { throw SecurityException() })
        assertNull(MapProfile.load(hash) { throw java.io.FileNotFoundException() })
    }

    @Test fun rejectsInvalidAddressesFormatsAndOversizedInput() {
        for (address in listOf("0xBFFF", "0xDFFF", "0xFF00", "0xC020X")) {
            assertNull(load(edit("0xC020", address)))
        }
        assertNull(load(edit("u16be", "u32le")))
        assertNull(load(edit("-14", "128")))
        assertNull(load(edit("true", "1")))
        assertNull(load(edit("version\": 1", "version\": 2")))
        assertNull(load(json + " ".repeat(128 * 1024)))
        assertNull(load(json.dropLast(2) + ",\"deep\":" + "[".repeat(1000) + "]".repeat(1000) + "}"))
    }

    @Test fun importUsesSelectedRomAndAcceptsBomAndShortStreamReads() {
        val bytes = ("\uFEFF" + json).toByteArray()
        val input = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(17, len))
        }
        val copied = MapProfile.readBytes(input)
        assertArrayEquals(bytes, copied)
        val profile = MapProfile.validate(hash.uppercase(), copied)
        assertEquals(hash, profile.romSha256)
        assertEquals(2, profile.stage?.count)
        assertNotNull(MapProfile.load(hash) { copied.inputStream() })
    }

    @Test fun importRejectsWrongRevisionMalformedAndUnsupportedProfiles() {
        val mismatch = assertThrows(IllegalArgumentException::class.java) {
            MapProfile.validate("0".repeat(64), json.toByteArray())
        }
        assertTrue(mismatch.message!!.contains("revision"))
        for (invalid in listOf("{}", "{", edit("gb-metatiles", "unknown"),
            edit("0xC020", "0xFF00"), edit("u16be", "bad"))) {
            assertThrows(IllegalArgumentException::class.java) {
                MapProfile.validate(hash, invalid.toByteArray())
            }
        }
        val badUtf8 = json.toByteArray().apply { this[json.indexOf("Test Climber")] = -1 }
        assertNull(MapProfile.load(hash) { badUtf8.inputStream() })
    }

    @Test fun importReadsAtMostOneBytePastLimit() {
        val limit = 128 * 1024
        val valid = json.padEnd(limit).toByteArray()
        assertNotNull(MapProfile.validate(hash, MapProfile.readBytes(valid.inputStream())))
        val oversized = (valid + ByteArray(100)).inputStream()
        assertThrows(IllegalArgumentException::class.java) { MapProfile.readBytes(oversized) }
        assertEquals(99, oversized.available())
    }

    @Test fun otherGamesCanUseByteOrLittleEndianCoordinates() {
        val bytes = requireNotNull(load(edit("u16be", "u8").replace("true", "false")))
        assertArrayEquals(intArrayOf(0xc020, 0xc022), bytes.addresses)
        assertTrue(bytes.shouldMap(sample(0, 0)))
        assertEquals(Marker(11, 27), bytes.marker(sample(5, 35), 250, 250))
        val le = requireNotNull(load(edit("u16be", "u16le")))
        assertArrayEquals(intArrayOf(0xc021, 0xc020, 0xc023, 0xc022), le.addresses)
    }

    @Test fun unsupportedRevisionsNeverRequestRomOrCreateCache() {
        for (id in listOf(hash, "../$hash", Wl2MapProfile.SHA256.dropLast(1) + "0")) {
            val source = MapSource.open(id, { error("Unexpected ROM request") }, { name ->
                assertEquals("$id.json", name)
                null
            }) { _, _ -> fail("Unexpected write") }
            assertNull(source.profile)
            assertNull(source.rom)
        }
    }

    @Test fun manualProfilesOverrideAutomaticMapsIncludingPlayerOnlyImports() {
        val id = Wl2MapProfile.SHA256
        val full = edit(hash, id)
        val playerOnly = full.removeRange(full.indexOf("\"stage\""), full.indexOf("\"player\""))
        val rom = SyntheticMapProfile.rom()
        for (text in listOf(full, playerOnly)) {
            val source = MapSource.open(id, { requested ->
                assertEquals(id, requested)
                assertEquals(full, text)
                rom
            }, { name ->
                assertEquals("$id.json", name)
                text.byteInputStream()
            }) { _, _ -> fail("Unexpected write") }
            assertEquals("Test Climber", source.profile?.game)
            assertSame(if (text == full) rom else null, source.rom)
        }
    }

    @Test fun missingOrWrongCartridgeCannotGenerateAProfile() {
        val id = Wl2MapProfile.SHA256
        for (rom in listOf(null, SyntheticMapProfile.rom())) {
            val source = MapSource.open(id, { rom }, { throw SecurityException() }) { _, _ ->
                fail("Unexpected write")
            }
            assertNull(source.profile)
            assertNull(source.rom)
        }
    }
}

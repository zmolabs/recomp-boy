package com.recompboy

import com.recompboy.SyntheticMapProfile.edit
import com.recompboy.SyntheticMapProfile.hash
import com.recompboy.SyntheticMapProfile.json
import com.recompboy.map.BackgroundDecoder
import com.recompboy.map.MapProfile
import com.recompboy.guide.MiniJsonParser
import com.recompboy.map.MapSource
import com.recompboy.map.Wl2MapProfile
import com.recompboy.map.StageProfile
import com.recompboy.map.unpackRuns
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File

class StageDecoderTest {
    private fun profile(text: String = json) = MapProfile.load(hash) { text.byteInputStream() }
    private val grid = mapOf(
        "decoder" to "gb-grid", "address" to "0xC040", "first" to 1L, "count" to 2L,
        "columns" to 2L, "rows" to 1L, "layout" to "0x0", "attributes" to "0x4",
        "tiles" to "0x10", "palettes" to "0x30"
    )

    @Test fun stageAndWorldCoordinatesComeFromTheSameFrame() {
        val p = requireNotNull(profile())
        assertArrayEquals(intArrayOf(0xc020, 0xc021, 0xc022, 0xc023, 0xc040), p.sampleAddresses)
        fun frame(vararg bytes: Int) = ByteArray(BackgroundDecoder.SAMPLE_SIZE).apply { this[0] = 0xe7.toByte() } +
            ByteArray(bytes.size) { bytes[it].toByte() }
        val end = frame(2, 232, 2, 160, 1)
        assertEquals(1, p.stageIndex(end))
        assertEquals(MapProfile.Marker(744, 658), p.worldMarker(end))
        assertEquals(0, p.stageIndex(frame(1, 216, 0, 224, 0)))
        // The clear screen keeps the last coordinates but disables the hardware window.
        val clear = frame(1, 216, 0, 224, 0).apply { this[0] = 0x87.toByte() }
        assertFalse(p.shouldMap(clear))
        assertNull(p.stageIndex(clear))
        assertNull(p.stageIndex(frame(0, 0, 0, 0, 0)))
        assertNull(p.stageIndex(frame(1, 2, 3, 4, 2)))
        assertNull(p.stageIndex(frame(1, 2, 3, 4, 255)))
    }

    @Test fun oldProfilesStillTrackAndInvalidStageDefinitionsFallBack() {
        val old = requireNotNull(profile(json.removeRange(json.indexOf("\"stage\""), json.indexOf("\"player\""))))
        assertNull(old.stage)
        assertArrayEquals(old.addresses, old.sampleAddresses)
        assertNull(profile(edit("gb-metatiles", "missing")))
        assertNull(profile(edit("0xC040", "0xFF01")))
        assertNull(profile(edit("\"count\": 2", "\"count\": 257")))
        assertNull(profile()!!.stage!!.decode(ByteArray(32), 0))
    }

    @Test fun boundedRunsAndLiterals() {
        val data = byteArrayOf(2, 7, 0x82.toByte(), 1, 2, 0)
        assertArrayEquals(byteArrayOf(7, 7, 1, 2), data.unpackRuns(0, 4))
        assertThrows(IllegalArgumentException::class.java) { data.unpackRuns(0, 3) }
        assertThrows(IllegalArgumentException::class.java) { data.unpackRuns(0, 5) }
        assertThrows(IllegalArgumentException::class.java) { byteArrayOf(-128, 0).unpackRuns(0, 2) }
        assertThrows(IndexOutOfBoundsException::class.java) { data.copyOf(4).unpackRuns(0, 4) }
    }

    @Test fun metatilesReadRawAndSplitPlanesAndApplyRegionsInOrder() {
        val spec = StageProfile.parse(mapOf(
            "decoder" to "gb-metatiles", "address" to "0xC040", "count" to 1L,
            "columns" to 2L, "rows" to 1L, "mask" to 127L, "encoding" to "raw",
            "patterns" to listOf(
                mapOf("encoding" to "raw", "offset" to 16L, "first" to 0L, "count" to 1L),
                mapOf("encoding" to "rle-planes", "offset" to 32L, "first" to 0L, "count" to 1L)
            ),
            "styles" to listOf(0L, 1L).map {
                mapOf("metatiles" to 4L, "attributes" to 8L, "palettes" to 48L, "patterns" to listOf(it))
            },
            "stages" to listOf(mapOf("layout" to 0L, "repeatLast" to 1L, "regions" to listOf(
                listOf(0L, 0L, 2L, 1L, 0L), listOf(1L, 0L, 1L, 1L, 1L)
            )))
        ))
        val rom = ByteArray(112)
        rom[0] = 0x80.toByte()
        rom[1] = 1 // repeatLast prevents reading this cell
        rom[16] = 0x80.toByte()
        byteArrayOf(8, 0, 8, -1, 0).copyInto(rom, 32)
        rom[50] = 31
        rom[53] = 124
        val image = requireNotNull(spec.decode(rom, 0))
        assertEquals(0xffff0000.toInt(), image.pixels[0])
        assertEquals(0xff000000.toInt(), image.pixels[1])
        assertEquals(0xff0000ff.toInt(), image.pixels[16])
        assertEquals(0xff0000ff.toInt(), image.pixels.last())
    }

    @Test fun malformedRegionAndPatternIndicesAreRejected() {
        assertNull(profile(edit("\"first\": 0", "\"first\": 256")))
        assertNull(profile(edit("\"regions\": [[", "\"regions\": [[-1,")))
        assertNull(profile(edit("\"patterns\": [0]", "\"patterns\": [99999]")))
        assertNull(profile(edit("\"columns\": 2", "\"columns\": 257")))
    }

    @Test fun plainGridUsesStageStridePaletteAndBothFlips() {
        val spec = StageProfile.parse(grid)
        val rom = ByteArray(112)
        rom[2] = 1
        rom[6] = 0x61
        rom[32] = 0x80.toByte()
        rom[58] = 31
        val image = requireNotNull(spec.decode(rom, 1))
        assertEquals(16, image.width)
        assertEquals(8, image.height)
        assertEquals(0xffff0000.toInt(), image.pixels[7 * 16 + 7])
        assertEquals(0xff000000.toInt(), image.pixels[0])
        assertEquals(0xff000000.toInt(), spec.decode(rom, 0)!!.pixels[7 * 16 + 7])
        assertNull(spec.decode(rom, 2))
        assertNull(spec.decode(rom.copyOf(48), 1))
        assertThrows(IllegalArgumentException::class.java) {
            StageProfile.parse(grid + mapOf("rows" to 512L, "columns" to 512L))
        }
    }

    @Test fun syntheticStagesCoverDifferentRegions() {
        val spec = requireNotNull(profile()?.stage)
        val rom = SyntheticMapProfile.rom()
        for (index in 0..1) {
            val image = requireNotNull(spec.decode(rom, index))
            assertEquals(32, image.width)
            assertEquals(16, image.height)
            assertEquals(0xffff0000.toInt(), image.pixels[index * 16])
            assertEquals(0, image.pixels[(1 - index) * 16])
        }
        assertNull(spec.decode(rom, 2))
    }

    @Test fun localCartridgeRendersEveryStage() {
        val path = System.getenv("RECOMP_WL2_ROM")
        assumeNotNull(path)
        val rom = File(path!!).readBytes()
        val id = Wl2MapProfile.SHA256
        val cacheName = "$id.generated-v1.json"
        var cache: ByteArray? = null
        val source = MapSource.open(id.uppercase(), { assertEquals(id, it); rom }, { null }) { name, bytes ->
            assertEquals(cacheName, name)
            cache = bytes
        }
        assertSame(rom, source.rom)
        val generated = requireNotNull(source.profile)
        val spec = requireNotNull(generated.stage)
        assertEquals(51, spec.count)
        assertArrayEquals(intArrayOf(0xd53c, 0xd53d, 0xd53a, 0xd53b, 0xd510), generated.sampleAddresses)
        val sample = ByteArray(BackgroundDecoder.SAMPLE_SIZE).apply { this[0] = 0x20 } +
            byteArrayOf(2, -24, 2, -96, 50)
        assertEquals(50, generated.stageIndex(sample))
        assertEquals(MapProfile.Marker(744, 658), generated.worldMarker(sample))

        val bytes = requireNotNull(cache)
        val reference = System.getenv("RECOMP_WL2_PROFILE")?.let { referencePath ->
            val expected = File(referencePath).readBytes()
            fun parse(data: ByteArray) = MiniJsonParser(data.decodeToString(), maxDepth = 12).parseObject()
            assertTrue("Profile differs from the reference", parse(expected) == parse(bytes))
            requireNotNull(MapProfile.validate(id, expected).stage)
        }
        for (index in 0 until spec.count) {
            val image = requireNotNull(spec.decode(rom, index)) { "Failed to load stage $index" }
            assertEquals(2560, image.width)
            assertEquals(768, image.height)
            assertTrue(image.pixels.any { it != 0 && it != 0xff000000.toInt() })
            if (reference != null) {
                val expected = requireNotNull(reference.decode(rom, index))
                assertArrayEquals("Stage $index", expected.pixels, image.pixels)
            }
        }

        val cached = MapSource.open(id, { rom }, { if (it == cacheName) bytes.inputStream() else null }) { _, _ ->
            fail("A valid cache must be reused")
        }
        assertEquals(51, cached.profile?.stage?.count)
        val readOnly = MapSource.open(id, { rom }, { "{".byteInputStream() }) { name, data ->
            assertEquals(cacheName, name)
            assertArrayEquals(bytes, data)
            throw SecurityException()
        }
        assertEquals(51, readOnly.profile?.stage?.count)
    }
}

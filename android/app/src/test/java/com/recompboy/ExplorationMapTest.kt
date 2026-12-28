package com.recompboy

import com.recompboy.map.BackgroundDecoder
import com.recompboy.map.ExplorationMap
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ExplorationMapTest {
    private val vram = 72
    private val screen = vram + 0x4000

    private fun scene(x: Int, y: Int, seed: Int = 0) = IntArray(160 * 144) {
        0xff000000.toInt() or (((x + it % 160) * 7919 + (y + it / 160) * 127 + seed) and 0xffffff)
    }

    @Test fun signedTilesWrapAtTheEdgeAndLeaveWindowAndSpritesOut() {
        val bytes = ByteArray(BackgroundDecoder.SAMPLE_SIZE)
        bytes[0] = 0xa9.toByte() // DMG, signed tiles, 9C00, window enabled
        bytes[1] = 255.toByte()
        bytes[2] = 255.toByte()
        bytes[3] = 0xe4.toByte()
        bytes[5] = 7
        bytes[6] = 128.toByte()
        bytes.fill(-1, vram + 0x1c00, vram + 0x2000)
        repeat(8) { bytes[vram + 255 * 16 + it * 2] = 0x55 }
        for (i in 0 until 160 * 144) bytes[screen + i] = (1 - i % 2).toByte()
        bytes[screen + 1] = 3 // object pixel
        val decoder = BackgroundDecoder()
        assertTrue(decoder.decode(bytes))
        assertEquals(0xff88c070.toInt(), decoder.pixels[0])
        assertEquals(0xffe0f8d0.toInt(), decoder.pixels[1])
        assertEquals(0, decoder.pixels[128 * 160])
        bytes[0] = 0
        assertFalse(decoder.decode(bytes))
    }

    @Test fun colorTilesUseTheSecondBankFlipsAndRgb555Palette() {
        val bytes = ByteArray(BackgroundDecoder.SAMPLE_SIZE)
        bytes[0] = 0x90.toByte() // CGB priority bit clear still renders the background
        bytes[4] = 1
        bytes[8 + 2 * (3 * 4 + 1)] = 31
        bytes.fill(0x6b, vram + 0x3800, screen) // bank 1, both flips, palette 3
        bytes[vram + 0x2000 + 14] = 1
        val decoder = BackgroundDecoder()
        assertTrue(decoder.decode(bytes))
        assertEquals(0xffff0000.toInt(), decoder.pixels[0])
        assertEquals(0xff000000.toInt(), decoder.pixels[1])
        assertEquals(0xff000000.toInt(), decoder.pixels[160])
        bytes.fill(0, 8, vram)
        assertFalse(decoder.decode(bytes))
    }

    @Test fun recoversCameraWhenTheLastScanlineUsesDifferentScrollRegisters() {
        val bytes = ByteArray(BackgroundDecoder.SAMPLE_SIZE)
        bytes[0] = 0x91.toByte()
        bytes[3] = 0xe4.toByte()
        val random = java.util.Random(23)
        for (i in 0 until 256 * 16) bytes[vram + i] = random.nextInt().toByte()
        for (i in 0 until 1024) bytes[vram + 0x1800 + i] = random.nextInt().toByte()
        for (y in 0 until 144) for (x in 0 until 160) {
            val px = x + 11
            val py = y + 5
            val tile = bytes[vram + 0x1800 + py / 8 * 32 + px / 8].toInt() and 255
            val addr = vram + tile * 16 + py % 8 * 2
            val bit = 7 - px % 8
            val lo = (bytes[addr].toInt() shr bit) and 1
            val hi = (bytes[addr + 1].toInt() shr bit) and 1
            bytes[screen + y * 160 + x] = (lo + hi * 2).toByte()
        }
        val decoder = BackgroundDecoder()
        assertTrue(decoder.decode(bytes))
        assertEquals(11, decoder.scrollX)
        assertEquals(5, decoder.scrollY)
    }

    @Test fun wrapBothAxesAndBacktrackWithoutDuplicatingTheMap() {
        val atlas = ExplorationMap()
        fun add(x: Int, y: Int) {
            assertTrue(atlas.stitch(scene(x, y), (250 + x) and 255, (3 + y) and 255))
        }
        add(0, 0)
        add(15, -11)
        add(0, 0)
        add(-40, 32)
        val area = atlas.areas.single()
        assertEquals(-40, area.x)
        assertEquals(32, area.y)
        assertEquals(215, area.right - area.left)
        assertEquals(187, area.bottom - area.top)
    }

    @Test fun transientCutsDoNotOverwriteAndStableRoomsCanBeRevisited() {
        val atlas = ExplorationMap()
        val room = scene(0, 0)
        val other = scene(0, 0, 123)
        assertTrue(atlas.stitch(room, 0, 0))
        assertFalse(atlas.stitch(other, 0, 0))
        assertTrue(atlas.stitch(room, 0, 0))
        assertEquals(1, atlas.areas.size)
        repeat(2) { assertFalse(atlas.stitch(other, 0, 0)) }
        assertTrue(atlas.stitch(other, 0, 0))
        assertEquals(2, atlas.live!!.id)
        assertTrue(atlas.stitch(room, 0, 0))
        assertEquals(1, atlas.live!!.id)
        assertEquals(2, atlas.areas.size)
    }

    @Test fun reloadLocatesAnEarlierViewportBeyondOneScrollPeriod() {
        val atlas = ExplorationMap()
        for (x in 0..408 step 8) assertTrue(atlas.stitch(scene(x, 0), x and 255, 0))
        val out = ByteArrayOutputStream()
        atlas.write(out)
        val restored = ExplorationMap.read(out.toByteArray().inputStream())
        assertTrue(restored.stitch(scene(0, 0), 0, 0))
        assertEquals(0, restored.areas.single().x)
        assertEquals(568, restored.live!!.right)
        assertThrows(IOException::class.java) {
            ExplorationMap.read(out.toByteArray().copyOf(out.size() / 2).inputStream())
        }
    }

    @Test fun longScrollsAndRepeatedTransitionsStayBounded() {
        val atlas = ExplorationMap()
        for (x in 0..7104 step 48) assertTrue(atlas.stitch(scene(x, 0), x and 255, 0))
        assertTrue(atlas.live!!.chunks.size <= ExplorationMap.MAX_CHUNKS)
        assertEquals(7104 + 160, atlas.live!!.right)
        for (seed in 1..12) {
            val next = scene(0, 0, seed)
            repeat(3) { atlas.stitch(next, 0, 0) }
        }
        assertEquals(ExplorationMap.MAX_AREAS, atlas.areas.size)
        assertTrue(atlas.areas.sumOf { it.chunks.size } <= ExplorationMap.MAX_CHUNKS)
    }
}

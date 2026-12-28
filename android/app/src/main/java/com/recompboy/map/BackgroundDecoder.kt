package com.recompboy.map

/** Reconstruct the scrollable layer only. Never copy sprites or the window into the map. */
internal class BackgroundDecoder {
    companion object {
        const val WIDTH = 160
        const val HEIGHT = 144
        // nativeReadMapSample: LCD registers, palette RAM, both VRAM banks, displayed shades.
        private const val VRAM = 8 + 64
        private const val FRAME = VRAM + 0x4000
        const val SAMPLE_SIZE = FRAME + WIDTH * HEIGHT
        private val greens = intArrayOf(0xffe0f8d0.toInt(), 0xff88c070.toInt(), 0xff346856.toInt(), 0xff081820.toInt())
    }

    private val plane = ByteArray(256 * 256)
    private val colors = IntArray(32)
    val pixels = IntArray(WIDTH * HEIGHT)
    var scrollX = 0
        private set
    var scrollY = 0
        private set

    private fun ByteArray.u(i: Int) = this[i].toInt() and 255

    fun decode(sample: ByteArray): Boolean {
        val lcd = sample.u(0)
        val color = sample.u(4) != 0
        if (lcd and 128 == 0 || (!color && lcd and 1 == 0)) return false
        val palette = sample.u(3)
        val map = VRAM + if (lcd and 8 == 0) 0x1800 else 0x1c00
        if (color) {
            for (i in colors.indices) {
                val rgb = sample.u(8 + i * 2) or (sample.u(9 + i * 2) shl 8)
                val r = (rgb and 31) * 255 / 31
                val g = ((rgb shr 5) and 31) * 255 / 31
                val b = ((rgb shr 10) and 31) * 255 / 31
                colors[i] = -0x1000000 or (r shl 16) or (g shl 8) or b
            }
        } else greens.copyInto(colors)

        for (tile in 0 until 1024) {
            val index = if (lcd and 16 != 0) sample.u(map + tile) else 256 + sample[map + tile]
            val attr = if (color) sample.u(map + tile + 0x2000) else 0
            val base = VRAM + 16 * index + if (attr and 8 != 0) 0x2000 else 0
            for (y in 0..7) {
                val row = base + 2 * if (attr and 64 != 0) 7 - y else y
                val lo = sample.u(row)
                val hi = sample.u(row + 1)
                val offset = ((tile / 32) * 8 + y) * 256 + (tile % 32) * 8
                for (x in 0..7) {
                    val bit = if (attr and 32 != 0) x else 7 - x
                    val raw = ((lo shr bit) and 1) or (((hi shr bit) and 1) shl 1)
                    plane[offset + x] = if (color) ((attr and 7) * 4 + raw).toByte()
                        else ((palette shr (2 * raw)) and 3).toByte()
                }
            }
        }

        // Some games switch scroll registers for a status bar before VBlank.
        // Check the center of the displayed frame and recover a nearby camera if needed.
        val sx = sample.u(1)
        val sy = sample.u(2)
        var best = agreement(sample, sx, sy)
        var bx = sx
        var by = sy
        if (best < 72) {
            for (dy in -16..16) for (dx in -16..16) {
                val score = agreement(sample, scrollX + dx, scrollY + dy)
                if (score > best) {
                    best = score
                    bx = (scrollX + dx) and 255
                    by = (scrollY + dy) and 255
                }
            }
            if (best < 66) return false
        }
        scrollX = bx
        scrollY = by
        val windowX = if (lcd and 32 != 0) sample.u(5) - 7 else WIDTH
        val windowY = sample.u(6)
        var first = 0
        var varied = 0
        for (y in 0 until HEIGHT) {
            val row = ((scrollY + y) and 255) * 256
            for (x in 0 until WIDTH) {
                val pixel = if (x >= windowX && y >= windowY) 0
                    else colors[plane.u(row + ((scrollX + x) and 255))]
                pixels[y * WIDTH + x] = pixel
                if (pixel != 0) {
                    if (first == 0) first = pixel
                    if (pixel != first) varied++
                }
            }
        }
        return varied >= 48 // LCD fades, full-screen windows and blank transitions
    }

    private fun agreement(sample: ByteArray, sx: Int, sy: Int): Int {
        var score = 0
        // 99 irregularly spaced probes reduce aliasing on repeating 8x8 patterns.
        for (y in 20..108 step 11) {
            val row = ((sy + y) and 255) * 256
            for (x in 12..142 step 13) {
                if (plane.u(row + ((sx + x) and 255)) and 3 == sample.u(FRAME + y * WIDTH + x)) score++
            }
        }
        return score
    }
}

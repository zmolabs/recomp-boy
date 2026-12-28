package com.recompboy.map

/** Stage formats are compiled, read-only decoders. Profiles select one and supply data only. */
internal fun interface StageDecoder {
    fun render(rom: ByteArray, index: Int): StageImage
}

internal class StageProfile(
    val address: Int, val first: Int, val count: Int, private val decoder: StageDecoder
) {
    // A damaged pointer, incomplete layout or unsupported stage must leave exploration usable.
    fun decode(rom: ByteArray, index: Int): StageImage? {
        if (index !in 0 until count) return null
        return try {
            decoder.render(rom, index)
        } catch (_: IndexOutOfBoundsException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        fun parse(json: Map<*, *>): StageProfile {
            val address = json.offset("address")
            require(address in 0xc000..0xdfff)
            val first = if ("first" in json) json.number("first", 0..255) else 0
            val count = json.number("count", 1..(256 - first))
            val decoder = when (json["decoder"]) {
                "gb-metatiles" -> MetatileDecoder(json, count)
                "gb-grid" -> GridDecoder(json)
                else -> throw IllegalArgumentException("Unknown stage format")
            }
            return StageProfile(address, first, count, decoder)
        }
    }
}

internal fun Map<*, *>.offset(key: String): Int {
    val text = this[key] as String
    require(text.matches(Regex("0x[0-9a-fA-F]{1,6}")))
    return text.substring(2).toInt(16).also { require(it < 0x800000) }
}

internal fun Map<*, *>.number(key: String, range: IntRange): Int {
    val n = this[key] as Long
    require(n in range)
    return n.toInt()
}

internal fun ByteArray.byte(at: Int) = this[at].toInt() and 255
internal fun ByteArray.word(at: Int) = byte(at) or (byte(at + 1) shl 8)

internal fun ByteArray.palette(at: Int) = IntArray(32) { i ->
    val rgb = word(at + i * 2)
    val r = (rgb and 31) * 255 / 31
    val g = ((rgb shr 5) and 31) * 255 / 31
    val b = ((rgb shr 10) and 31) * 255 / 31
    0xff000000.toInt() or (r shl 16) or (g shl 8) or b
}

/** A single static background. No player or viewport pixels are baked into the image. */
internal class StageImage(val width: Int, val height: Int) {
    init {
        require(width in 8..4096 && height in 8..4096 && width * height <= 2 * 1024 * 1024)
    }
    val pixels = IntArray(width * height)

    fun tile(x: Int, y: Int, bytes: ByteArray, start: Int, attr: Int, colors: IntArray) {
        val base = (attr and 7) * 4
        for (v in 0..7) {
            val row = start + 2 * (if (attr and 0x40 == 0) v else 7 - v)
            val low = bytes.byte(row)
            val high = bytes.byte(row + 1)
            val dst = (y + v) * width + x
            for (u in 0..7) {
                val bit = if (attr and 0x20 == 0) 7 - u else u
                pixels[dst + u] = colors[base + ((low shr bit) and 1) + ((high shr bit) and 1) * 2]
            }
        }
    }
}

/** Plain row-major 8×8 tile grids with a shared 2bpp tile set and RGB555 palette table. */
private class GridDecoder(json: Map<*, *>) : StageDecoder {
    private val columns = json.number("columns", 1..512)
    private val rows = json.number("rows", 1..512)
    private val layout = json.offset("layout")
    private val stride = if ("stride" in json) json.number("stride", 1..0x800000) else columns * rows
    private val attributes = if ("attributes" in json) json.offset("attributes") else null
    private val tiles = json.offset("tiles")
    private val palettes = json.offset("palettes")

    init {
        require(columns * rows <= 32768 && stride >= columns * rows)
    }

    override fun render(rom: ByteArray, index: Int): StageImage {
        val colors = rom.palette(palettes)
        val image = StageImage(columns * 8, rows * 8)
        for (cell in 0 until columns * rows) {
            val offset = index * stride + cell
            val id = rom.byte(layout + offset)
            val attr = attributes?.let { rom.byte(it + offset) } ?: 0
            image.tile(cell % columns * 8, cell / columns * 8, rom, tiles + id * 16, attr, colors)
        }
        return image
    }
}

package com.recompboy.map

/** Data-only, row-major 16x16 metatile maps. All ROM locations, pattern
 * composition and region choices come from the cartridge profile. */
internal class MetatileDecoder(json: Map<*, *>, count: Int) : StageDecoder {
    private val columns = json.number("columns", 1..256)
    private val rows = json.number("rows", 1..256)
    private val mask = json.number("mask", 0..255)
    private val encoding = json["encoding"]

    private class Block(json: Map<*, *>) {
        val offset = json.number("offset", ROM_RANGE)
        val first = json.number("first", 0..255)
        val size = json.number("count", 1..(256 - first)) * 16
        val encoding = json["encoding"]
        val padding = if ("padding" in json) json.number("padding", 0..256) else 0

        init {
            require(encoding == "raw" || encoding == "rle" || encoding == "rle-planes")
        }

        fun read(rom: ByteArray): ByteArray {
            if (encoding == "raw") return rom.copyOfRange(offset, offset + size)
            val bytes = rom.unpackRuns(offset, size + padding)
            // Interleave separate low and high bitplanes for the shared 2bpp renderer.
            return if (encoding == "rle-planes") {
                ByteArray(size) { bytes[it / 2 + (it and 1) * (size / 2)] }
            } else bytes
        }
    }

    private val blocks = json.table("patterns", 1..512).map { Block(it) }

    private inner class Style(json: Map<*, *>) {
        val tiles = json.number("metatiles", ROM_RANGE)
        val attributes = json.number("attributes", ROM_RANGE)
        val palettes = json.number("palettes", ROM_RANGE)
        val patterns = (json["patterns"] as List<*>).also { require(it.size in 1..16) }
            .map { blocks[it.indexIn(blocks.indices)] }
    }

    private val styles = json.table("styles", 1..512).map { Style(it) }

    private inner class Region(fields: List<*>) {
        init { require(fields.size == 5) }
        val x = fields[0].indexIn(0 until columns)
        val y = fields[1].indexIn(0 until rows)
        val width = fields[2].indexIn(1..(columns - x))
        val height = fields[3].indexIn(1..(rows - y))
        val style = styles[fields[4].indexIn(styles.indices)]
    }

    private inner class Stage(json: Map<*, *>) {
        val layout = json.number("layout", ROM_RANGE)
        val repeat = if ("repeatLast" in json) json.number("repeatLast", 0 until columns * rows) else 0
        val regions = (json["regions"] as List<*>).also { require(it.size in 1..64) }
            .map { Region(it as List<*>) }

        init {
            // Allow overlaps but bound the work even if every region covers the same pixels.
            require(regions.sumOf { it.width * it.height } <= 2 * columns * rows)
        }
    }

    init {
        require(columns * rows <= 8192)
        require(encoding == "raw" || encoding == "rle")
    }

    private val stages = json.table("stages", count..count).map { Stage(it) }

    override fun render(rom: ByteArray, index: Int): StageImage {
        val stage = stages[index]
        val length = columns * rows - stage.repeat
        val layout = if (encoding == "rle") rom.unpackRuns(stage.layout, length)
            else rom.copyOfRange(stage.layout, stage.layout + length)
        val image = StageImage(columns * 16, rows * 16)
        val cache = mutableMapOf<Block, ByteArray>()
        for (region in stage.regions) {
            val style = region.style
            val colors = rom.palette(style.palettes)
            val patterns = ByteArray(256 * 16)
            for (block in style.patterns) {
                cache.getOrPut(block) { block.read(rom) }.copyInto(patterns, block.first * 16, 0, block.size)
            }
            for (y in region.y until region.y + region.height) {
                for (x in region.x until region.x + region.width) {
                    val id = layout.byte(minOf(y * columns + x, layout.lastIndex)) and mask
                    for (part in 0..3) {
                        val offset = id * 4 + part
                        val tile = rom.byte(style.tiles + offset)
                        image.tile(x * 16 + part % 2 * 8, y * 16 + part / 2 * 8,
                            patterns, tile * 16, rom.byte(style.attributes + offset), colors)
                    }
                }
            }
        }
        return image
    }

    private companion object {
        val ROM_RANGE = 0 until 0x800000

        fun Any?.indexIn(range: IntRange): Int {
            require(this is Long && this in range)
            return toInt()
        }

        fun Map<*, *>.table(key: String, sizes: IntRange): List<Map<*, *>> {
            val entries = this[key] as List<*>
            require(entries.size in sizes)
            return entries.map { it as Map<*, *> }
        }
    }
}

/** Zero-terminated RLE. High bit set means literal bytes, otherwise a repeated byte. */
internal fun ByteArray.unpackRuns(start: Int, size: Int): ByteArray {
    val result = ByteArray(size)
    require(unpackRunsInto(start, result) == size)
    return result
}

internal fun ByteArray.unpackRunsInto(start: Int, result: ByteArray): Int {
    var source = start
    var dest = 0
    while (true) {
        val command = byte(source++)
        if (command == 0) break
        val count = command and 127
        require(count > 0 && dest + count <= result.size)
        if (command >= 128) {
            copyInto(result, dest, source, source + count)
            source += count
        } else {
            result.fill(this[source++], dest, dest + count)
        }
        dest += count
    }
    return dest
}

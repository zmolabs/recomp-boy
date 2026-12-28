package com.recompboy.map

import java.security.MessageDigest
import java.util.ArrayDeque

/** USA/Europe GBC format. Only the format rules live here. Discover all room assignments,
 * graphics references and stage layouts from the loaded cartridge on the Map worker. */
internal class Wl2MapProfile private constructor(private val rom: ByteArray) {
    companion object {
        const val SHA256 = "40f366ccd5bd6a9643dc317db63a286f9104f164f9fc46ff037e548d5e83ed52"
        private const val COLUMNS = 160
        private const val ROWS = 48
        private const val SECTOR = 16
        private const val ACROSS = COLUMNS / SECTOR

        fun generate(rom: ByteArray): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256").digest(rom)
            require(digest.joinToString("") { "%02x".format(it) } == SHA256)
            return Wl2MapProfile(rom).profile()
        }
    }

    // Intern numeric JSON records in first-use order to stay within the profile size limit.
    private val patterns = linkedMapOf<String, Int>()
    private val styles = linkedMapOf<String, Int>()

    private fun Iterable<*>.jsonArray() = joinToString(separator = ",", prefix = "[", postfix = "]")

    private fun pointer(at: Int, bank: Int): Int {
        val address = rom.word(at)
        require(address in 0x4000..0x7fff)
        return (bank - 1) * 0x4000 + address
    }

    private fun far(at: Int) = pointer(at + 1, rom.byte(at))

    private fun pattern(offset: Int, first: Int, count: Int, raw: Boolean = false): Int {
        val encoding = if (raw) "raw" else "rle-planes"
        val padding = if (raw) "" else ""","padding":2"""
        val block = """{"offset":$offset,"first":$first,"count":$count,"encoding":"$encoding"$padding}"""
        return patterns.getOrPut(block) { patterns.size }
    }

    private fun style(header: Int, room: Int, tiles: Int): Int {
        val refs = mutableListOf(
            pattern(far(tiles), 0, 80),
            pattern(far(tiles + 3), 80, 48),
            pattern(0x2e800 + rom.byte(room + 7) * 256, 0, 4, raw = true)
        )
        val objects = rom.byte(room + 4)
        if (objects < 128) {
            val group = pointer(0xf8db3 + 2 * objects, 62)
            refs += pattern(pointer(header + 7, 12), 160, 32)
            refs += pattern(pointer(group, 16), 192, 32)
            refs += pattern(pointer(group + 2, 61), 224, 32)
        } else {
            val group = pointer(0xfa179 + 2 * (objects - 128), 62)
            refs += pattern(pointer(group, 56), 160, 96)
        }
        val metatiles = pointer(tiles + 6, 6)
        val attributes = pointer(tiles + 8, 60)
        val palette = 0x70d06 + rom.byte(room + 5) * 64
        val record = """{"metatiles":$metatiles,"attributes":$attributes,"palettes":$palette,"patterns":${refs.jsonArray()}}"""
        return styles.getOrPut(record) { styles.size }
    }

    private class Bounds(word: Int) {
        val left = word ushr 12
        val right = (word ushr 8) and 15
        val top = (word ushr 4) and 15
        val bottom = word and 15

        init {
            require(left < right && right <= ACROSS && top < bottom && bottom <= ROWS / SECTOR)
        }
    }

    private fun hasGraphicsDoor(slot: Int, cells: ByteArray, types: Int): Boolean {
        val origin = (slot / ACROSS * COLUMNS + slot % ACROSS) * SECTOR
        for (y in 0 until SECTOR) for (x in 0 until SECTOR) {
            val tile = cells.byte(origin + y * COLUMNS + x) and 127
            if (rom.word(types + tile * 2) == 0x4ecd) return true
        }
        return false
    }

    private fun regions(index: Int, header: Int, cells: ByteArray): String {
        val table = pointer(0x2c98 + index * 2, 10)
        val types = pointer(0x81700 + index * 2, 32) + 2
        val exits = arrayOfNulls<Int>(ACROSS * (ROWS / SECTOR))
        val rooms = linkedMapOf<Int, Int>()
        val overrides = mutableMapOf<Int, Int>()
        for (slot in exits.indices) {
            val entry = table + slot * 2
            if (rom.word(entry) == 0x2d00) continue
            val room = pointer(entry, 10)
            val bounds = rom.word(room + 1)
            exits[slot] = bounds
            // Multiple entrances can describe the same room. Prefer populated object sets.
            val previous = rom.byte(rooms.getOrPut(bounds) { room } + 4)
            val objects = rom.byte(room + 4)
            if (objects != 129 && (previous == 129 || objects > previous)) rooms[bounds] = room
            if (hasGraphicsDoor(slot, cells, types)) {
                overrides[bounds] = pointer(0x29000 + rom.byte(room + 8) * 2, 10)
            }
        }

        // Start with every explicit graphics change so inherited graphics never replace one.
        val queue = ArrayDeque(rooms.keys.filter { it in overrides })
        while (queue.isNotEmpty()) {
            val source = queue.removeFirst()
            val bounds = Bounds(source)
            for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
                val dest = exits[y * ACROSS + x] ?: continue
                if (dest !in overrides) {
                    overrides[dest] = overrides.getValue(source)
                    queue.addLast(dest)
                }
            }
        }
        return rooms.map { (key, room) ->
            val b = Bounds(key)
            listOf(b.left * SECTOR, b.top * SECTOR, (b.right - b.left) * SECTOR,
                (b.bottom - b.top) * SECTOR, style(header, room, overrides[key] ?: (header + 9))).jsonArray()
        }.jsonArray()
    }

    private fun stage(index: Int): String {
        val header = pointer(0x28195 + index * 2, 10)
        val layout = far(header + 2)
        val cells = ByteArray(COLUMNS * ROWS)
        val repeat = cells.size - rom.unpackRunsInto(layout, cells)
        require(repeat in 0..1)
        if (repeat == 1) cells[cells.lastIndex] = cells[cells.lastIndex - 1]
        return """{"layout":$layout,"repeatLast":$repeat,"regions":${regions(index, header, cells)}}"""
    }

    private fun profile(): ByteArray {
        val stages = List(51, ::stage)
        return """
            {"version":1,"game":"Wario Land II","romSha256":"$SHA256",
             "stage":{"decoder":"gb-metatiles","address":"0xD510","count":${stages.size},
               "columns":$COLUMNS,"rows":$ROWS,"mask":127,"encoding":"rle",
               "patterns":${patterns.keys.jsonArray()},"styles":${styles.keys.jsonArray()},"stages":${stages.jsonArray()}},
             "player":{"x":"0xD53C","y":"0xD53A","format":"u16be","offsetY":-14,
               "requireWindow":true,"skipZeroPosition":true}}
        """.trimIndent().encodeToByteArray()
    }
}

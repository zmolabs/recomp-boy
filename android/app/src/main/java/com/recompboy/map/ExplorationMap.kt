package com.recompboy.map

import com.recompboy.map.BackgroundDecoder.Companion.HEIGHT
import com.recompboy.map.BackgroundDecoder.Companion.WIDTH
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import kotlin.math.abs

/** A bounded collection of contiguous backgrounds, ordered least to most recently explored. */
internal class ExplorationMap {
    companion object {
        const val SIDE = 128
        const val MAX_AREAS = 8
        const val MAX_CHUNKS = 96 // 6 MiB of ARGB pixels per cartridge before compression
        private const val MAGIC = 0x52424d31 // RBM1
        private fun delta(now: Int, then: Int) = (now - then).toByte().toInt()
        private fun floor(value: Int) = value and -SIDE

        fun read(input: InputStream): ExplorationMap {
            val result = ExplorationMap()
            DataInputStream(InflaterInputStream(input).buffered()).use { data ->
                require(data.readInt() == MAGIC)
                val count = data.readInt()
                require(count in 0..MAX_AREAS)
                var remaining = MAX_CHUNKS
                repeat(count) {
                    val area = Area(data.readInt())
                    require(area.id in 1..1_000_000 && result.areas.none { it.id == area.id })
                    area.x = data.readInt()
                    area.y = data.readInt()
                    require(area.x in -1_000_000_000..1_000_000_000 && area.y in -1_000_000_000..1_000_000_000)
                    area.sx = data.readUnsignedByte()
                    area.sy = data.readUnsignedByte()
                    val size = data.readInt()
                    require(size in 1..remaining)
                    remaining -= size
                    repeat(size) {
                        val chunk = Chunk(data.readInt(), data.readInt())
                        require(chunk.x == floor(chunk.x) && chunk.y == floor(chunk.y))
                        for (i in chunk.pixels.indices) chunk.pixels[i] = data.readInt()
                        area.chunks.add(chunk)
                    }
                    require(area.chunks.all { abs(it.x.toLong() - area.x) < 100000 && abs(it.y.toLong() - area.y) < 100000 })
                    area.findBounds()
                    require(area.right > area.left && area.bottom > area.top)
                    result.areas.add(area)
                }
                require(data.read() == -1)
            }
            return result
        }
    }

    class Chunk(val x: Int, val y: Int) {
        val pixels = IntArray(SIDE * SIDE)
        var dirty = true
    }

    class Area(val id: Int) {
        val chunks = mutableListOf<Chunk>()
        var x = 0
        var y = 0
        var sx = 0
        var sy = 0
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE

        private fun include(px: Int, py: Int) {
            left = minOf(left, px)
            top = minOf(top, py)
            right = maxOf(right, px + 1)
            bottom = maxOf(bottom, py + 1)
        }

        fun findBounds() {
            left = Int.MAX_VALUE
            top = Int.MAX_VALUE
            right = Int.MIN_VALUE
            bottom = Int.MIN_VALUE
            for (chunk in chunks) for (i in chunk.pixels.indices) {
                if (chunk.pixels[i] != 0) include(chunk.x + i % SIDE, chunk.y + i / SIDE)
            }
        }

        // Compare against explored pixels at the proposed position. Allow water, animations
        // and small tile updates, but do not paste an unrelated room over this one.
        private fun similarity(frame: IntArray, originX: Int, originY: Int, minimum: Int): Int {
            var total = 0
            var equal = 0
            var cached: Chunk? = null
            for (v in 4 until HEIGHT step 7) for (u in 3 until WIDTH step 7) {
                val color = frame[v * WIDTH + u]
                if (color == 0) continue
                val px = originX + u
                val py = originY + v
                if (cached == null || cached.x != floor(px) || cached.y != floor(py)) {
                    cached = chunks.lastOrNull { it.x == floor(px) && it.y == floor(py) } ?: continue
                }
                val prior = cached.pixels[(py - cached.y) * SIDE + px - cached.x]
                if (prior == 0) continue
                total++
                if (prior == color) equal++
            }
            return if (total < minimum) 0 else equal * 100 / total
        }

        fun adjacent(frame: IntArray, scrollX: Int, scrollY: Int): Boolean {
            val dx = delta(scrollX, sx)
            val dy = delta(scrollY, sy)
            return abs(dx) <= 96 && abs(dy) <= 88 && similarity(frame, x + dx, y + dy, 40) >= 72
        }

        // After a reload or a long gap, the same scroll registers can represent
        // multiple positions 256 pixels apart. Check each explored candidate once.
        fun relocate(frame: IntArray, scrollX: Int, scrollY: Int): Boolean {
            val predictedX = x + delta(scrollX, sx)
            val predictedY = y + delta(scrollY, sy)
            var best = 79
            var targetX = 0
            var targetY = 0
            for (chunk in chunks) {
                val u = (predictedX + WIDTH / 2 - chunk.x) and 255
                val v = (predictedY + HEIGHT / 2 - chunk.y) and 255
                if (u >= SIDE || v >= SIDE) continue
                val px = chunk.x + u - WIDTH / 2
                val py = chunk.y + v - HEIGHT / 2
                val score = similarity(frame, px, py, 180)
                if (score > best) {
                    best = score
                    targetX = px
                    targetY = py
                }
            }
            if (best < 80) return false
            x = targetX
            y = targetY
            sx = scrollX
            sy = scrollY
            return true
        }

        fun paint(frame: IntArray, scrollX: Int, scrollY: Int) {
            x += delta(scrollX, sx)
            y += delta(scrollY, sy)
            sx = scrollX
            sy = scrollY
            for (cy in floor(y) until y + HEIGHT step SIDE) {
                for (cx in floor(x) until x + WIDTH step SIDE) {
                    var chunk = chunks.lastOrNull { it.x == cx && it.y == cy }
                    for (py in maxOf(y, cy) until minOf(y + HEIGHT, cy + SIDE)) {
                        for (px in maxOf(x, cx) until minOf(x + WIDTH, cx + SIDE)) {
                            val color = frame[(py - y) * WIDTH + px - x]
                            if (color == 0) continue
                            if (chunk == null) chunk = Chunk(cx, cy).also { chunks.add(it) }
                            val index = (py - cy) * SIDE + px - cx
                            if (chunk.pixels[index] != color) {
                                chunk.pixels[index] = color
                                chunk.dirty = true
                                include(px, py)
                            }
                        }
                    }
                }
            }
        }
    }

    val areas = mutableListOf<Area>()
    val live get() = areas.lastOrNull()
    private var pending: Area? = null
    private var pendingMatches = 0

    // Require three consistent samples before saving a disconnected region.
    private fun confirmArea(frame: IntArray, sx: Int, sy: Int): Area? {
        val candidate = pending
        if (candidate == null || !candidate.adjacent(frame, sx, sy)) {
            pending = Area(areas.maxOf { it.id } + 1).apply {
                this.sx = sx
                this.sy = sy
                paint(frame, sx, sy)
            }
            pendingMatches = 0
            return null
        }
        return if (++pendingMatches >= 2) candidate else null
    }

    fun stitch(frame: IntArray, sx: Int, sy: Int): Boolean {
        val current = live
        val area = when {
            current == null -> Area(1).apply {
                this.sx = sx
                this.sy = sy
            }
            current.adjacent(frame, sx, sy) -> current
            else -> areas.lastOrNull { it.relocate(frame, sx, sy) } ?: confirmArea(frame, sx, sy) ?: return false
        }
        pending = null
        if (area !== current) {
            areas.remove(area)
            areas.add(area)
        }
        area.paint(frame, sx, sy)
        while (areas.size > MAX_AREAS || areas.sumOf { it.chunks.size } > MAX_CHUNKS) {
            if (areas.size > 1) areas.removeAt(0) else {
                // A single continuously scrolling level can itself exceed the budget.
                area.chunks.remove(area.chunks.maxBy { abs(it.x - area.x) + abs(it.y - area.y) })
                area.findBounds()
            }
        }
        return true
    }

    fun write(output: OutputStream) {
        // Finish compression without closing the caller's AtomicFile stream.
        val compressor = Deflater(Deflater.BEST_SPEED)
        try {
            val stream = DeflaterOutputStream(output, compressor)
            val data = DataOutputStream(stream.buffered())
            writeData(data)
            data.flush()
            stream.finish()
        } finally {
            compressor.end()
        }
    }

    private fun writeData(data: DataOutputStream) {
        data.writeInt(MAGIC)
        data.writeInt(areas.size)
        for (area in areas) {
            data.writeInt(area.id)
            data.writeInt(area.x)
            data.writeInt(area.y)
            data.writeByte(area.sx)
            data.writeByte(area.sy)
            data.writeInt(area.chunks.size)
            for (chunk in area.chunks) {
                data.writeInt(chunk.x)
                data.writeInt(chunk.y)
                for (pixel in chunk.pixels) data.writeInt(pixel)
            }
        }
    }
}

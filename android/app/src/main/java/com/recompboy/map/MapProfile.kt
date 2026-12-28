package com.recompboy.map

import com.recompboy.guide.MiniJsonParser
import java.io.InputStream

/** Optional, read-only player coordinates for games whose world pixels follow SCX/SCY. */
internal class MapProfile private constructor(
    val game: String,
    val romSha256: String,
    val stage: StageProfile?,
    val addresses: IntArray,
    private val offsetX: Int,
    private val offsetY: Int,
    private val requireWindow: Boolean,
    private val skipZeroPosition: Boolean
) {
    data class Marker(val x: Int, val y: Int)
    val sampleAddresses = stage?.let { addresses + it.address } ?: addresses

    fun stageIndex(sample: ByteArray): Int? {
        val spec = stage ?: return null
        if (!shouldMap(sample)) return null
        val value = sample[BackgroundDecoder.SAMPLE_SIZE + addresses.size].toInt() and 255
        return (value - spec.first).takeIf { it in 0 until spec.count }
    }

    fun worldMarker(sample: ByteArray) =
        Marker(coordinate(sample, 0) + offsetX, coordinate(sample, 1) + offsetY)

    // The native sampler appends only the requested bytes, in most significant byte order.
    private fun coordinate(sample: ByteArray, axis: Int): Int {
        val width = addresses.size / 2
        val start = BackgroundDecoder.SAMPLE_SIZE + width * axis
        val first = sample[start].toInt() and 255
        return if (width == 1) first else (first shl 8) or (sample[start + 1].toInt() and 255)
    }

    fun shouldMap(sample: ByteArray): Boolean =
        (!requireWindow || sample[0].toInt() and 0x20 != 0) &&
            (!skipZeroPosition || coordinate(sample, 0) != 0 || coordinate(sample, 1) != 0)

    fun marker(sample: ByteArray, scrollX: Int, scrollY: Int): Marker? {
        // The camera registers wrap every 256 pixels. Project into the current viewport
        // before adding its stitched position, including when crossing a wrap boundary.
        val x = (coordinate(sample, 0) + offsetX - scrollX) and 255
        val y = (coordinate(sample, 1) + offsetY - scrollY) and 255
        if (x >= BackgroundDecoder.WIDTH || y >= BackgroundDecoder.HEIGHT) return null
        return Marker(x, y)
    }

    companion object {
        private val hashPattern = Regex("[0-9a-f]{64}")
        private val addressPattern = Regex("0x[cCdD][0-9a-fA-F]{3}")
        private const val MAX_BYTES = 128 * 1024

        /** Read a bounded, revision-matched profile from an import or local cache. */
        fun load(sha256: String, open: (String) -> InputStream?): MapProfile? {
            val hash = sha256.lowercase()
            if (!hashPattern.matches(hash)) return null
            return try {
                open("$hash.json")?.use { validate(hash, readBytes(it)) }
            } catch (_: Exception) {
                // Unreadable or invalid profiles leave generic stitching available.
                null
            }
        }

        /** Bound reads even when the document provider reports no size. */
        fun readBytes(input: InputStream): ByteArray {
            val buffer = ByteArray(MAX_BYTES + 1)
            var used = 0
            while (used < buffer.size) {
                val n = input.read(buffer, used, buffer.size - used)
                if (n < 0) break
                check(n > 0) { "Could not read the map profile." }
                used += n
            }
            require(used <= MAX_BYTES) { "Map profiles must be 128 KiB or smaller." }
            return buffer.copyOf(used)
        }

        fun validate(sha256: String, bytes: ByteArray): MapProfile {
            val hash = sha256.lowercase()
            require(hashPattern.matches(hash)) { "This game has no valid ROM checksum." }
            require(bytes.size <= MAX_BYTES) { "Map profiles must be 128 KiB or smaller." }
            val text = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
            val root = MiniJsonParser(text, maxDepth = 12).parseObject()
            require(root != null && root["version"] == 1L && root["romSha256"] is String) {
                "Choose a version 1 map profile in JSON format."
            }
            require(root["romSha256"] == hash) { "This profile is for a different game or ROM revision." }
            return try {
                requireNotNull(parse(root, hash))
            } catch (e: RuntimeException) {
                throw IllegalArgumentException("Invalid or unsupported map profile.", e)
            }
        }

        private fun parse(root: Map<*, *>, hash: String): MapProfile? {
            val game = root["game"] as? String ?: return null
            if (game.isBlank() || game.length > 48 || game.any { it.isISOControl() }) return null
            val player = root["player"] as? Map<*, *> ?: return null
            fun axis(key: String): IntArray {
                val address = player[key] as String
                require(addressPattern.matches(address))
                val start = address.substring(2).toInt(16)
                if (player["format"] == "u8") return intArrayOf(start)
                require(start != 0xdfff)
                return when (player["format"]) {
                    "u16be" -> intArrayOf(start, start + 1)
                    "u16le" -> intArrayOf(start + 1, start)
                    else -> error("Unknown coordinate format")
                }
            }
            fun offset(key: String): Int {
                if (key !in player) return 0
                val value = player[key] as Long
                require(value in -128..127)
                return value.toInt()
            }
            val stage = if ("stage" in root) StageProfile.parse(root["stage"] as Map<*, *>) else null
            return MapProfile(
                game, hash, stage,
                axis("x") + axis("y"), offset("offsetX"), offset("offsetY"),
                if ("requireWindow" in player) player["requireWindow"] as Boolean else false,
                if ("skipZeroPosition" in player) player["skipZeroPosition"] as Boolean else false
            )
        }
    }
}

package com.recompboy.storage

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class InspectedRomInfo(
    val sourceDisplayName: String,
    val romEntryName: String,
    val romTitle: String,
    val suggestedTitle: String,
    val romSha256: String,
    val romSizeBytes: Long,
    val cgbFlag: Int,
    val mbcType: Int,
    val hasBattery: Boolean,
    val hasRtc: Boolean
) {
    val isColor: Boolean get() = (cgbFlag and 0x80) != 0
}

/**
 * Pure-Kotlin Game Boy / Game Boy Color ROM header and SHA-256 inspector.
 * Mirrors header parsing rules in core/src/recomp_compiler.cpp.
 */
object RomHeaderInspector {
    const val MIN_HEADER_SIZE = 0x150
    const val MAX_ROM_BYTES = 16L * 1024L * 1024L
    const val MAX_TITLE_LENGTH = 80

    private const val STREAM_BUFFER_SIZE = 16 * 1024
    private val GENERIC_STEMS = setOf("rom", "game", "cart", "cartridge", "untitled")
    private val TRAILING_TAGS_REGEX = Regex("""(?:\s*(?:\([^)]*\)|\[[^\]]*\]))+\s*$""")

    fun parseRomTitle(header: ByteArray): String {
        if (header.size < MIN_HEADER_SIZE) return "UNTITLED"
        val cgb = header[0x0143].toInt() and 0xFF
        val titleEnd = if (cgb == 0x80 || cgb == 0xC0) 0x013F else 0x0144
        val sb = StringBuilder(titleEnd - 0x0134)
        for (i in 0x0134 until titleEnd) {
            val b = header[i].toInt() and 0xFF
            if (b == 0) break
            sb.append(if (b in 0x20..0x7E) b.toChar() else ' ')
        }
        val trimmed = sb.toString().trim(' ')
        return trimmed.ifEmpty { "UNTITLED" }
    }

    fun inspectRawRomStream(
        input: InputStream,
        sourceDisplayName: String,
        romEntryName: String = sourceDisplayName
    ): InspectedRomInfo {
        val header = ByteArray(MIN_HEADER_SIZE)
        var headerFilled = 0
        var totalBytes = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_SIZE)

        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            totalBytes += read
            if (totalBytes > MAX_ROM_BYTES) {
                throw IllegalArgumentException(
                    "ROM '$romEntryName' exceeds ${MAX_ROM_BYTES / (1024 * 1024)} MiB limit"
                )
            }
            if (headerFilled < MIN_HEADER_SIZE) {
                val copyLen = minOf(read, MIN_HEADER_SIZE - headerFilled)
                System.arraycopy(buffer, 0, header, headerFilled, copyLen)
                headerFilled += copyLen
            }
            digest.update(buffer, 0, read)
        }

        if (totalBytes < MIN_HEADER_SIZE) {
            throw IllegalArgumentException(
                "ROM '$romEntryName' is too small ($totalBytes bytes; minimum $MIN_HEADER_SIZE bytes)"
            )
        }

        val cgbFlag = header[0x0143].toInt() and 0xFF
        val mbcType = header[0x0147].toInt() and 0xFF
        val romTitle = parseRomTitle(header)
        val shaHex = digest.digest().joinToString("") { "%02x".format(it) }

        return InspectedRomInfo(
            sourceDisplayName = sourceDisplayName,
            romEntryName = romEntryName,
            romTitle = romTitle,
            suggestedTitle = suggestCartridgeTitle(romEntryName, romTitle),
            romSha256 = shaHex,
            romSizeBytes = totalBytes,
            cgbFlag = cgbFlag,
            mbcType = mbcType,
            hasBattery = isBatteryMbc(mbcType),
            hasRtc = isRtcMbc(mbcType)
        )
    }

    fun inspectRomStream(input: InputStream, displayName: String): InspectedRomInfo {
        if (displayName.lowercase().endsWith(".zip")) {
            ZipInputStream(input).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val base = File(entry.name).name
                        val lower = base.lowercase()
                        if (lower.endsWith(".gb") || lower.endsWith(".gbc")) {
                            return inspectRawRomStream(zis, displayName, base)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            throw IllegalArgumentException("Archive '$displayName' does not contain a .gb or .gbc ROM")
        }
        return inspectRawRomStream(input, displayName)
    }

    fun suggestCartridgeTitle(displayName: String, romTitle: String): String {
        var stem = File(displayName).name.trim()
        while (true) {
            val lower = stem.lowercase()
            val next = when {
                lower.endsWith(".zip") -> stem.dropLast(4)
                lower.endsWith(".gbc") -> stem.dropLast(4)
                lower.endsWith(".gb") -> stem.dropLast(3)
                else -> break
            }
            stem = next
        }

        val stripped = stem.replace(TRAILING_TAGS_REGEX, "").trim()
        val candidate = stripped.ifEmpty { stem.trim() }
        val withSpaces = if (!candidate.contains(' ')) candidate.replace('_', ' ') else candidate
        val normalized = cleanTitle(withSpaces)

        if (normalized.isEmpty() || normalized.lowercase() in GENERIC_STEMS) {
            return normalizeCustomTitle(romTitle, "Untitled")
        }
        return normalized
    }

    fun normalizeCustomTitle(raw: String?, fallback: String): String {
        val cleaned = cleanTitle(raw)
        if (cleaned.isNotEmpty()) return cleaned
        val cleanedFallback = cleanTitle(fallback)
        return cleanedFallback.ifEmpty { "Untitled" }
    }

    private fun cleanTitle(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val replaced = buildString(raw.length) {
            for (ch in raw) {
                val code = ch.code
                if (code < 0x20 || code == 0x7F) {
                    append(' ')
                } else {
                    append(ch)
                }
            }
        }
        val collapsed = replaced.trim().replace(Regex("""\s+"""), " ")
        if (collapsed.isEmpty()) return ""
        return collapsed.take(MAX_TITLE_LENGTH).trimEnd()
    }

    fun isBatteryMbc(mbc: Int): Boolean = when (mbc) {
        0x03, 0x06, 0x09, 0x0D,
        0x0F, 0x10, 0x13, 0x1B,
        0x1E, 0x22, 0xFE, 0xFF -> true
        else -> false
    }

    fun isRtcMbc(mbc: Int): Boolean =
        mbc == 0x0F || mbc == 0x10 || mbc == 0xFE
}

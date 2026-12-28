package com.recompboy.guide

import java.io.IOException

enum class GuideFormat(val key: String, val extension: String, val badge: String) {
    TXT("txt", "txt", "TXT"),
    HTML("html", "html", "HTML");

    companion object {
        fun fromKey(key: String?): GuideFormat? = when (key?.lowercase()?.trim()) {
            "txt", "text" -> TXT
            "html", "htm" -> HTML
            else -> null
        }

        fun fromFileName(name: String?): GuideFormat? {
            val lower = name?.lowercase()?.trim() ?: return null
            return when {
                lower.endsWith(".txt") -> TXT
                lower.endsWith(".html") || lower.endsWith(".htm") -> HTML
                else -> null
            }
        }
    }
}

enum class GuideBlockType(val code: Byte) {
    HEADING(0),
    PARAGRAPH(1),
    QUOTE(2),
    LIST_ITEM(3),
    PREFORMATTED(4),
    TABLE_ROW(5),
    IMAGE(6),
    DIVIDER(7);

    companion object {
        fun fromCode(code: Byte): GuideBlockType =
            entries.firstOrNull { it.code == code } ?: PARAGRAPH
    }
}

data class GuideBlock(
    val index: Int,
    val type: GuideBlockType,
    val text: String,
    val headingLevel: Int = 0,
    val imageRelativePath: String? = null,
    val linkAnchor: String? = null,
    val aux: Int = 0
)

data class GuideTocEntry(
    val title: String,
    val blockIndex: Int,
    val level: Int
)

data class GuideIndexMeta(
    val version: Int,
    val sourceSha256: String,
    val format: GuideFormat,
    val detectedTitle: String,
    val blockCount: Int,
    val totalTextBytes: Long,
    val imageCount: Int,
    val extractedImageBytes: Long,
    val toc: List<GuideTocEntry>,
    val anchors: Map<String, Int>
)

data class GuideSearchMatch(
    val blockIndex: Int,
    val snippet: String,
    val matchStartInSnippet: Int,
    val matchLength: Int
)

object GuideIndexLimits {
    const val SCHEMA_VERSION = 1
    const val OFFSET_RECORD_BYTES = 20

    const val MAX_TXT_BYTES = 16L * 1024 * 1024
    const val MAX_HTML_BYTES = 64L * 1024 * 1024
    const val STREAM_BUFFER_BYTES = 32 * 1024

    const val MAX_LINES_PER_TXT_BLOCK = 28
    const val SOFT_SPLIT_LINES_PER_TXT_BLOCK = 14
    const val MAX_CHARS_PER_BLOCK = 2500
    const val MAX_BLOCK_PAYLOAD_BYTES = 64 * 1024

    const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
    const val MAX_TOTAL_IMAGE_BYTES = 32L * 1024 * 1024
    const val MAX_IMAGES_PER_GUIDE = 256
    const val MIN_IMAGE_BYTES = 128
    const val MIN_IMAGE_DIMENSION_PX = 16

    const val MAX_TOC_ENTRIES = 500
    const val MAX_ANCHOR_ENTRIES = 2000
    const val READER_LRU_BLOCKS = 64

    const val FLAG_HAS_LINK: Short = 1
}

class GuideIndexException(message: String, cause: Throwable? = null) : IOException(message, cause)

object GuideFormatDetector {
    /**
     * Detects whether a candidate file is a supported `.txt` or `.html`/`.htm` guide.
     * Rejects obvious binary payloads (NUL bytes without UTF-16 BOM, ZIP/PDF/PNG/ELF headers).
     */
    fun detect(fileName: String?, headerBytes: ByteArray, length: Int = headerBytes.size): GuideFormat? {
        val len = length.coerceIn(0, headerBytes.size)
        if (len == 0) return null

        val hasUtf16Bom = len >= 2 && (
            (headerBytes[0] == 0xFF.toByte() && headerBytes[1] == 0xFE.toByte()) ||
                (headerBytes[0] == 0xFE.toByte() && headerBytes[1] == 0xFF.toByte())
            )
        if (!hasUtf16Bom && looksBinary(headerBytes, len)) {
            return null
        }

        val byName = GuideFormat.fromFileName(fileName)
        if (byName != null) return byName

        val sniff = String(headerBytes, 0, minOf(len, 1024), Charsets.ISO_8859_1).trimStart().lowercase()
        if (sniff.startsWith("<!doctype html") ||
            sniff.startsWith("<html") ||
            sniff.contains("<!-- page saved with singlefile") ||
            sniff.contains("<head>") ||
            sniff.contains("<body")
        ) {
            return GuideFormat.HTML
        }
        return GuideFormat.TXT
    }

    fun looksBinary(bytes: ByteArray, length: Int = bytes.size): Boolean {
        val len = length.coerceIn(0, bytes.size)
        if (len == 0) return false
        if (len >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            // PNG, PDF, ZIP, ELF, GZIP
            if ((b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) ||
                (b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46) ||
                (b0 == 0x50 && b1 == 0x4B && b2 == 0x03 && b3 == 0x04) ||
                (b0 == 0x7F && b1 == 0x45 && b2 == 0x4C && b3 == 0x46) ||
                (b0 == 0x1F && b1 == 0x8B)
            ) {
                return true
            }
        }
        var controlCount = 0
        val checkLen = minOf(len, 8192)
        for (i in 0 until checkLen) {
            val v = bytes[i].toInt() and 0xFF
            if (v == 0) return true
            if (v < 0x09 || (v in 0x0E..0x1F && v != 0x1B)) {
                controlCount++
            }
        }
        return controlCount * 10 > checkLen
    }
}

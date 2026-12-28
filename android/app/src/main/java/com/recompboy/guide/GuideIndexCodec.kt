package com.recompboy.guide

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.security.MessageDigest

/**
 * Disk format codec and atomic writer for indexed guides.
 *
 * Layout inside an index directory:
 * - `meta.json`    : version, sourceSha256, format, detectedTitle, counts, TOC, anchors
 * - `offsets.idx`  : fixed 20-byte big-endian records (`type`, `level`, `flags`, `offset`, `length`, `aux`)
 * - `blocks.dat`   : sequential UTF-8 block payloads
 * - `images/`      : extracted embedded images for SingleFile HTML guides
 */
object GuideIndexCodec {
    const val FILE_META = "meta.json"
    const val FILE_OFFSETS = "offsets.idx"
    const val FILE_BLOCKS = "blocks.dat"
    const val DIR_IMAGES = "images"

    fun readMeta(indexDir: File): GuideIndexMeta? {
        val metaFile = File(indexDir, FILE_META)
        if (!metaFile.isFile) return null
        val text = runCatching { metaFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        return parseMetaJson(text)
    }

    fun isCacheValid(indexDir: File, expectedSha256: String): Boolean {
        val meta = readMeta(indexDir) ?: return false
        if (meta.version != GuideIndexLimits.SCHEMA_VERSION) return false
        if (expectedSha256.isNotEmpty() && !meta.sourceSha256.equals(expectedSha256, ignoreCase = true)) {
            return false
        }
        if (meta.blockCount <= 0) return false
        val offsets = File(indexDir, FILE_OFFSETS)
        val blocks = File(indexDir, FILE_BLOCKS)
        val expectedOffsetsLen = meta.blockCount.toLong() * GuideIndexLimits.OFFSET_RECORD_BYTES
        return offsets.isFile && blocks.isFile && offsets.length() >= expectedOffsetsLen
    }

    fun deleteRecursivelySafe(dir: File) {
        if (!dir.exists()) return
        dir.walkBottomUp().forEach { runCatching { it.delete() } }
    }

    /**
     * Atomically builds an index in a staging directory and publishes it to [targetDir].
     */
    fun buildAtomically(targetDir: File, block: (GuideIndexWriter) -> GuideIndexMeta): GuideIndexMeta {
        val parent = targetDir.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs()) {
            throw GuideIndexException("Could not create guide cache parent directory.")
        }
        val stagingDir = File(parent, "${targetDir.name}.tmp-${System.nanoTime()}")
        if (!stagingDir.mkdirs()) {
            throw GuideIndexException("Could not create guide index staging directory.")
        }

        val meta: GuideIndexMeta
        try {
            GuideIndexWriter(stagingDir).use { writer ->
                meta = block(writer)
                writer.writeMeta(meta)
            }
            if (meta.blockCount <= 0) {
                throw GuideIndexException("Guide contains no readable text content.")
            }
            publishDirectory(stagingDir, targetDir)
            return meta
        } catch (e: Exception) {
            deleteRecursivelySafe(stagingDir)
            if (e is GuideIndexException) throw e
            throw GuideIndexException("Failed to index guide: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun publishDirectory(stagingDir: File, targetDir: File) {
        val backupDir = File(targetDir.parentFile, "${targetDir.name}.old-${System.nanoTime()}")
        var movedOld = false
        try {
            if (targetDir.exists()) {
                if (targetDir.renameTo(backupDir)) {
                    movedOld = true
                } else {
                    deleteRecursivelySafe(targetDir)
                }
            }
            if (!stagingDir.renameTo(targetDir)) {
                throw IOException("Could not rename staged guide index into '${targetDir.name}'.")
            }
            if (movedOld) {
                deleteRecursivelySafe(backupDir)
            }
        } catch (e: Exception) {
            if (movedOld && !targetDir.exists()) {
                backupDir.renameTo(targetDir)
            }
            throw e
        }
    }

    fun serializeMetaJson(meta: GuideIndexMeta): String {
        val sb = StringBuilder(512 + meta.toc.size * 48 + meta.anchors.size * 24)
        sb.append('{')
        sb.append("\"version\":").append(meta.version)
        sb.append(",\"source_sha256\":\"").append(escapeJson(meta.sourceSha256)).append('"')
        sb.append(",\"format\":\"").append(meta.format.key).append('"')
        sb.append(",\"detected_title\":\"").append(escapeJson(meta.detectedTitle)).append('"')
        sb.append(",\"block_count\":").append(meta.blockCount)
        sb.append(",\"total_text_bytes\":").append(meta.totalTextBytes)
        sb.append(",\"image_count\":").append(meta.imageCount)
        sb.append(",\"extracted_image_bytes\":").append(meta.extractedImageBytes)
        sb.append(",\"toc\":[")
        meta.toc.forEachIndexed { idx, entry ->
            if (idx > 0) sb.append(',')
            sb.append("{\"title\":\"").append(escapeJson(entry.title)).append('"')
            sb.append(",\"block\":").append(entry.blockIndex)
            sb.append(",\"level\":").append(entry.level).append('}')
        }
        sb.append("],\"anchors\":{")
        var firstAnchor = true
        for ((anchor, blockIdx) in meta.anchors) {
            if (!firstAnchor) sb.append(',')
            firstAnchor = false
            sb.append('"').append(escapeJson(anchor)).append("\":").append(blockIdx)
        }
        sb.append("}}")
        return sb.toString()
    }

    fun parseMetaJson(raw: String): GuideIndexMeta? {
        val parsed = MiniJsonParser(raw).parseObject() ?: return null
        val version = (parsed["version"] as? Number)?.toInt() ?: return null
        val sha = parsed["source_sha256"] as? String ?: ""
        val format = GuideFormat.fromKey(parsed["format"] as? String) ?: return null
        val title = parsed["detected_title"] as? String ?: ""
        val blockCount = (parsed["block_count"] as? Number)?.toInt() ?: return null
        val totalTextBytes = (parsed["total_text_bytes"] as? Number)?.toLong() ?: 0L
        val imageCount = (parsed["image_count"] as? Number)?.toInt() ?: 0
        val imageBytes = (parsed["extracted_image_bytes"] as? Number)?.toLong() ?: 0L

        val tocList = mutableListOf<GuideTocEntry>()
        val rawToc = parsed["toc"] as? List<*>
        if (rawToc != null) {
            for (item in rawToc) {
                val obj = item as? Map<*, *> ?: continue
                val t = obj["title"] as? String ?: continue
                val b = (obj["block"] as? Number)?.toInt() ?: continue
                val lvl = (obj["level"] as? Number)?.toInt() ?: 1
                if (b >= 0) {
                    tocList.add(GuideTocEntry(title = t, blockIndex = b, level = lvl.coerceIn(1, 6)))
                }
            }
        }

        val anchorsMap = LinkedHashMap<String, Int>()
        val rawAnchors = parsed["anchors"] as? Map<*, *>
        if (rawAnchors != null) {
            for ((k, v) in rawAnchors) {
                val key = k as? String ?: continue
                val blockIdx = (v as? Number)?.toInt() ?: continue
                if (blockIdx >= 0) {
                    anchorsMap[key] = blockIdx
                }
            }
        }

        return GuideIndexMeta(
            version = version,
            sourceSha256 = sha,
            format = format,
            detectedTitle = title,
            blockCount = blockCount,
            totalTextBytes = totalTextBytes,
            imageCount = imageCount,
            extractedImageBytes = imageBytes,
            toc = tocList,
            anchors = anchorsMap
        )
    }

    fun escapeJson(s: String): String = buildString(s.length) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (c.code < 0x20) {
                    append("\\u").append(c.code.toString(16).padStart(4, '0'))
                } else {
                    append(c)
                }
            }
        }
    }

    /**
     * Detects text charset from a sniffed header buffer without loading the entire document.
     * Supports UTF-8 BOM, UTF-16LE/BE BOM, valid UTF-8, and automatic Cp1252 fallback for classic FAQs.
     */
    fun detectTextCharset(sample: ByteArray, length: Int, declaredCharset: String? = null): Pair<Charset, Int> {
        val len = length.coerceIn(0, sample.size)
        if (len >= 3 &&
            sample[0] == 0xEF.toByte() &&
            sample[1] == 0xBB.toByte() &&
            sample[2] == 0xBF.toByte()
        ) {
            return Charsets.UTF_8 to 3
        }
        if (len >= 2 && sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) {
            return Charsets.UTF_16LE to 2
        }
        if (len >= 2 && sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) {
            return Charsets.UTF_16BE to 2
        }

        if (!declaredCharset.isNullOrBlank()) {
            val normalized = declaredCharset.trim().lowercase()
            val resolved = when (normalized) {
                "utf-8", "utf8" -> Charsets.UTF_8
                "windows-1252", "cp1252", "latin1", "iso-8859-1" ->
                    runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)
                else -> runCatching { Charset.forName(declaredCharset.trim()) }.getOrNull()
            }
            if (resolved != null) return resolved to 0
        }

        val charset = if (isValidUtf8Prefix(sample, len)) {
            Charsets.UTF_8
        } else {
            runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)
        }
        return charset to 0
    }

    /**
     * Checks whether [bytes] up to [length] is valid UTF-8, ignoring a potentially truncated
     * multi-byte sequence right at the end of the sniff window.
     */
    fun isValidUtf8Prefix(bytes: ByteArray, length: Int): Boolean {
        var i = 0
        while (i < length) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 < 0x80) {
                i++
                continue
            }
            val expectedBytes = when {
                b0 in 0xC2..0xDF -> 2
                b0 in 0xE0..0xEF -> 3
                b0 in 0xF0..0xF4 -> 4
                else -> return false
            }
            if (i + expectedBytes > length) {
                // Sequence straddles the sniff boundary; treat as valid prefix.
                return true
            }
            for (k in 1 until expectedBytes) {
                val bk = bytes[i + k].toInt() and 0xFF
                if ((bk and 0xC0) != 0x80) return false
            }
            // Reject overlong / surrogate sequences
            if (expectedBytes == 3) {
                val b1 = bytes[i + 1].toInt() and 0xFF
                if (b0 == 0xE0 && b1 < 0xA0) return false
                if (b0 == 0xED && b1 >= 0xA0) return false
            } else if (expectedBytes == 4) {
                val b1 = bytes[i + 1].toInt() and 0xFF
                if (b0 == 0xF0 && b1 < 0x90) return false
                if (b0 == 0xF4 && b1 >= 0x90) return false
            }
            i += expectedBytes
        }
        return true
    }

    fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        val hex = "0123456789abcdef"
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(hex[v ushr 4])
            append(hex[v and 0x0F])
        }
    }
}

/**
 * Streaming writer for `offsets.idx`, `blocks.dat`, `images/`, and `meta.json`.
 */
class GuideIndexWriter(val dir: File) : Closeable {
    private val offsetsOut = DataOutputStream(
        BufferedOutputStream(FileOutputStream(File(dir, GuideIndexCodec.FILE_OFFSETS)), 16 * 1024)
    )
    private val blocksOut = BufferedOutputStream(
        FileOutputStream(File(dir, GuideIndexCodec.FILE_BLOCKS)), 32 * 1024
    )
    val imagesDir: File = File(dir, GuideIndexCodec.DIR_IMAGES)

    var blockCount: Int = 0
        private set
    var totalTextBytes: Long = 0L
        private set
    var currentBlockOffset: Long = 0L
        private set
    var imageCount: Int = 0
        private set
    var extractedImageBytes: Long = 0L
        private set

    private val tocEntries = mutableListOf<GuideTocEntry>()
    private val anchorMap = LinkedHashMap<String, Int>()
    private var closed = false

    fun appendBlock(
        type: GuideBlockType,
        text: String,
        headingLevel: Int = 0,
        linkAnchor: String? = null,
        aux: Int = 0
    ): Int {
        val index = blockCount
        val normalizedAnchor = linkAnchor?.trim()?.removePrefix("#")?.takeIf { it.isNotEmpty() }
        val flags: Short = if (normalizedAnchor != null) GuideIndexLimits.FLAG_HAS_LINK else 0
        val payloadStr = if (normalizedAnchor != null) {
            "$normalizedAnchor\n$text"
        } else {
            text
        }
        val payloadBytes = if (type == GuideBlockType.DIVIDER) {
            ByteArray(0)
        } else {
            payloadStr.toByteArray(Charsets.UTF_8)
        }
        if (payloadBytes.size > GuideIndexLimits.MAX_BLOCK_PAYLOAD_BYTES) {
            val truncated = payloadStr.take(GuideIndexLimits.MAX_CHARS_PER_BLOCK).toByteArray(Charsets.UTF_8)
            writeRecord(type, headingLevel, flags, truncated, aux)
        } else {
            writeRecord(type, headingLevel, flags, payloadBytes, aux)
        }
        return index
    }

    fun appendImageBlock(relativePath: String, altText: String, aux: Int = 0): Int {
        val cleanAlt = altText.replace('\r', ' ').replace('\n', ' ').trim()
        val payload = if (cleanAlt.isEmpty()) relativePath else "$relativePath\n$cleanAlt"
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val index = blockCount
        writeRecord(GuideBlockType.IMAGE, 0, 0, bytes, aux)
        return index
    }

    fun addTocEntry(title: String, blockIndex: Int, level: Int) {
        if (tocEntries.size >= GuideIndexLimits.MAX_TOC_ENTRIES) return
        val clean = title.replace('\r', ' ').replace('\n', ' ').trim()
        if (clean.isEmpty()) return
        val last = tocEntries.lastOrNull()
        if (last != null && last.blockIndex == blockIndex) return
        tocEntries.add(GuideTocEntry(title = clean.take(120), blockIndex = blockIndex, level = level.coerceIn(1, 6)))
    }

    fun addAnchor(anchorId: String, blockIndex: Int) {
        if (anchorMap.size >= GuideIndexLimits.MAX_ANCHOR_ENTRIES) return
        val clean = anchorId.trim().removePrefix("#")
        if (clean.isEmpty() || anchorMap.containsKey(clean)) return
        anchorMap[clean] = blockIndex
    }

    fun canExtractMoreImages(): Boolean =
        imageCount < GuideIndexLimits.MAX_IMAGES_PER_GUIDE &&
            extractedImageBytes < GuideIndexLimits.MAX_TOTAL_IMAGE_BYTES

    fun allocateImageFile(extension: String): Pair<File, String> {
        if (!imagesDir.exists()) imagesDir.mkdirs()
        val num = imageCount + 1
        val name = "img_${num.toString().padStart(4, '0')}.$extension"
        return File(imagesDir, name) to "${GuideIndexCodec.DIR_IMAGES}/$name"
    }

    fun recordExtractedImage(byteSize: Long) {
        imageCount++
        extractedImageBytes += byteSize
    }

    fun snapshotToc(): List<GuideTocEntry> = tocEntries.toList()
    fun snapshotAnchors(): Map<String, Int> = LinkedHashMap(anchorMap)

    fun writeMeta(meta: GuideIndexMeta) {
        offsetsOut.flush()
        blocksOut.flush()
        File(dir, GuideIndexCodec.FILE_META).writeText(
            GuideIndexCodec.serializeMetaJson(meta),
            Charsets.UTF_8
        )
    }

    private fun writeRecord(
        type: GuideBlockType,
        headingLevel: Int,
        flags: Short,
        payload: ByteArray,
        aux: Int
    ) {
        offsetsOut.writeByte(type.code.toInt())
        offsetsOut.writeByte(headingLevel.coerceIn(0, 6))
        offsetsOut.writeShort(flags.toInt())
        offsetsOut.writeLong(currentBlockOffset)
        offsetsOut.writeInt(payload.size)
        offsetsOut.writeInt(aux)
        if (payload.isNotEmpty()) {
            blocksOut.write(payload)
        }
        currentBlockOffset += payload.size
        totalTextBytes += payload.size
        blockCount++
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { offsetsOut.close() }
        runCatching { blocksOut.close() }
    }
}

/**
 * Single-pass counting + SHA-256 hashing wrapper enforcing a strict maximum byte limit.
 */
internal class BoundedDigestInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long
) : InputStream() {
    private val digest = MessageDigest.getInstance("SHA-256")
    var bytesRead: Long = 0L
        private set

    fun sha256Hex(): String = GuideIndexCodec.bytesToHex(digest.digest())

    override fun read(): Int {
        val b = delegate.read()
        if (b >= 0) {
            bytesRead++
            if (bytesRead > maxBytes) {
                throw GuideIndexException("Guide exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB).")
            }
            digest.update(b.toByte())
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) {
            bytesRead += n
            if (bytesRead > maxBytes) {
                throw GuideIndexException("Guide exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB).")
            }
            digest.update(b, off, n)
        }
        return n
    }

    override fun close() {
        delegate.close()
    }
}

/**
 * Minimal pure-Kotlin JSON parser supporting objects, arrays, strings, numbers, booleans, and null.
 */
internal class MiniJsonParser(private val src: String, private val maxDepth: Int = Int.MAX_VALUE) {
    private var pos = 0
    private val len = src.length

    fun parseObject(): Map<String, Any?>? {
        skipWs()
        val obj = readObject(1) ?: return null
        skipWs()
        return if (pos == len) obj else null
    }

    private fun skipWs() {
        while (pos < len && src[pos].isWhitespace()) pos++
    }

    private fun readValue(depth: Int): Any? {
        skipWs()
        if (pos >= len) return INVALID
        return when (src[pos]) {
            '{' -> readObject(depth + 1) ?: INVALID
            '[' -> readArray(depth + 1) ?: INVALID
            '"' -> readString() ?: INVALID
            't' -> if (src.startsWith("true", pos)) { pos += 4; true } else INVALID
            'f' -> if (src.startsWith("false", pos)) { pos += 5; false } else INVALID
            'n' -> if (src.startsWith("null", pos)) { pos += 4; null } else INVALID
            '-', in '0'..'9' -> readNumber() ?: INVALID
            else -> INVALID
        }
    }

    private fun readObject(depth: Int): Map<String, Any?>? {
        if (depth > maxDepth) return null
        if (pos >= len || src[pos] != '{') return null
        pos++
        val map = LinkedHashMap<String, Any?>()
        skipWs()
        if (pos < len && src[pos] == '}') {
            pos++
            return map
        }
        while (pos < len) {
            skipWs()
            val key = readString() ?: return null
            skipWs()
            if (pos >= len || src[pos] != ':') return null
            pos++
            val value = readValue(depth)
            if (value === INVALID) return null
            map[key] = value
            skipWs()
            if (pos >= len) return null
            when (src[pos]) {
                ',' -> pos++
                '}' -> { pos++; return map }
                else -> return null
            }
        }
        return null
    }

    private fun readArray(depth: Int): List<Any?>? {
        if (depth > maxDepth) return null
        if (pos >= len || src[pos] != '[') return null
        pos++
        val list = mutableListOf<Any?>()
        skipWs()
        if (pos < len && src[pos] == ']') {
            pos++
            return list
        }
        while (pos < len) {
            val value = readValue(depth)
            if (value === INVALID) return null
            list.add(value)
            skipWs()
            if (pos >= len) return null
            when (src[pos]) {
                ',' -> pos++
                ']' -> { pos++; return list }
                else -> return null
            }
        }
        return null
    }

    private fun readString(): String? {
        if (pos >= len || src[pos] != '"') return null
        pos++
        val sb = StringBuilder()
        while (pos < len) {
            val c = src[pos++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (pos >= len) return null
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (pos + 4 > len) return null
                            val hex = src.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                            sb.append(hex.toChar())
                            pos += 4
                        }
                        else -> return null
                    }
                }
                else -> sb.append(c)
            }
        }
        return null
    }

    private fun readNumber(): Number? {
        val start = pos
        if (src[pos] == '-') pos++
        while (pos < len && src[pos].isDigit()) pos++
        var isFloat = false
        if (pos < len && src[pos] == '.') {
            isFloat = true
            pos++
            while (pos < len && src[pos].isDigit()) pos++
        }
        if (pos < len && (src[pos] == 'e' || src[pos] == 'E')) {
            isFloat = true
            pos++
            if (pos < len && (src[pos] == '+' || src[pos] == '-')) pos++
            while (pos < len && src[pos].isDigit()) pos++
        }
        val token = src.substring(start, pos)
        return if (isFloat) token.toDoubleOrNull() else token.toLongOrNull()
    }

    companion object {
        private val INVALID = Any()
    }
}

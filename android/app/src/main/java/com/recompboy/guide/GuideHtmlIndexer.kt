package com.recompboy.guide

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader

/**
 * Memory-bounded streaming indexer for SingleFile ("singlepage") HTML guides.
 *
 * Never loads the entire HTML file or huge inline `data:image/<type>;base64,...` strings
 * into RAM. Skips `<script>`, `<style>`, `<noscript>`, `<template>`, `<svg>`, and
 * non-image `data:` URIs on the fly; extracts headings, paragraphs, lists, quotes,
 * preformatted blocks, compact table rows, internal `#anchor` links, and stream-decoded
 * embedded images directly to disk.
 */
object GuideHtmlIndexer {
    private const val SNIFF_BYTES = 32 * 1024
    private const val MAX_SMALL_ATTR_CHARS = 512
    private const val DATA_IMAGE_PREFIX = "data:image/"

    private val SKIP_TAGS = setOf(
        "script", "style", "noscript", "template", "svg",
        "iframe", "audio", "video", "canvas", "object", "embed", "math"
    )
    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr"
    )
    private val BLOCK_BREAK_TAGS = setOf(
        "address", "article", "aside", "blockquote", "dd", "details", "dialog",
        "div", "dl", "dt", "fieldset", "figcaption", "figure", "footer", "form",
        "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "li", "main", "nav",
        "ol", "p", "pre", "section", "summary", "table", "tbody", "thead", "tfoot",
        "tr", "ul"
    )
    private val META_CHARSET_REGEX = Regex(
        """charset\s*=\s*["']?([A-Za-z0-9._\-]+)""",
        RegexOption.IGNORE_CASE
    )

    fun index(
        input: InputStream,
        targetDir: File,
        fallbackTitle: String = "Guide"
    ): GuideIndexMeta {
        return GuideIndexCodec.buildAtomically(targetDir) { writer ->
            val bounded = BoundedDigestInputStream(input, GuideIndexLimits.MAX_HTML_BYTES)
            val buffered = BufferedInputStream(bounded, SNIFF_BYTES * 2)
            buffered.mark(SNIFF_BYTES + 16)

            val sniffBuf = ByteArray(SNIFF_BYTES)
            var sniffLen = 0
            while (sniffLen < SNIFF_BYTES) {
                val n = buffered.read(sniffBuf, sniffLen, SNIFF_BYTES - sniffLen)
                if (n <= 0) break
                sniffLen += n
            }
            if (sniffLen == 0) {
                throw GuideIndexException("HTML guide is empty.")
            }

            val headAscii = String(sniffBuf, 0, minOf(sniffLen, 4096), Charsets.ISO_8859_1)
            val declaredCharset = META_CHARSET_REGEX.find(headAscii)?.groupValues?.getOrNull(1)
            val (charset, bomBytes) = GuideIndexCodec.detectTextCharset(sniffBuf, sniffLen, declaredCharset)
            buffered.reset()
            var toSkip = bomBytes.toLong()
            while (toSkip > 0) {
                val skipped = buffered.skip(toSkip)
                if (skipped <= 0) {
                    if (buffered.read() < 0) break
                    toSkip--
                } else {
                    toSkip -= skipped
                }
            }

            val reader = FastCharReader(
                InputStreamReader(buffered, charset),
                GuideIndexLimits.STREAM_BUFFER_BYTES
            )
            val parser = StreamingHtmlParser(reader, writer)
            parser.parse()

            // Drain any remaining bytes for exact SHA-256.
            val drainBuf = ByteArray(4096)
            while (buffered.read(drainBuf) > 0) {
                // no-op
            }

            if (writer.blockCount == 0) {
                throw GuideIndexException("HTML guide contains no readable content.")
            }

            GuideIndexMeta(
                version = GuideIndexLimits.SCHEMA_VERSION,
                sourceSha256 = bounded.sha256Hex(),
                format = GuideFormat.HTML,
                detectedTitle = parser.detectedTitle.ifBlank { fallbackTitle },
                blockCount = writer.blockCount,
                totalTextBytes = writer.totalTextBytes,
                imageCount = writer.imageCount,
                extractedImageBytes = writer.extractedImageBytes,
                toc = writer.snapshotToc(),
                anchors = writer.snapshotAnchors()
            )
        }
    }

    /**
     * Unsynchronized 32 KiB buffered character reader with a tiny pushback stack.
     * Avoids `PushbackReader`'s per-character lock and `StreamDecoder` call overhead
     * on multi-megabyte SingleFile HTML files on low-end handheld CPUs.
     */
    private class FastCharReader(
        private val delegate: Reader,
        bufferSize: Int
    ) {
        private val buf = CharArray(bufferSize)
        private var pos = 0
        private var limit = 0
        private val pushback = IntArray(16)
        private var pushbackTop = 0

        fun read(): Int {
            if (pushbackTop > 0) {
                return pushback[--pushbackTop]
            }
            if (pos >= limit) {
                limit = delegate.read(buf, 0, buf.size)
                pos = 0
                if (limit <= 0) return -1
            }
            return buf[pos++].code
        }

        fun unread(ch: Int) {
            if (ch < 0) return
            if (pushbackTop < pushback.size) {
                pushback[pushbackTop++] = ch
            }
        }
    }

    private class StreamingHtmlParser(
        private val reader: FastCharReader,
        private val writer: GuideIndexWriter
    ) {
        var detectedTitle: String = ""
            private set

        private val textBuf = StringBuilder(2048)
        private val preLineBuf = StringBuilder(2048)
        private var preLines = 0

        private var inHead = false
        private var inTitle = false
        private val titleBuf = StringBuilder(128)
        private var headingLevel = 0
        private var preDepth = 0
        private var quoteDepth = 0
        private var listDepth = 0
        private var inListItem = false
        private var inTableRow = false
        private val tableCells = mutableListOf<String>()
        private val cellBuf = StringBuilder(256)
        private var inTableCell = false

        private var activeLinkAnchor: String? = null
        private var currentBlockLinkAnchor: String? = null
        private val pendingAnchors = mutableListOf<String>()

        private var lastWasWs = true

        fun parse() {
            while (true) {
                val ch = reader.read()
                if (ch < 0) break
                val c = ch.toChar()
                if (c == '<') {
                    handleTagStart()
                } else if (c == '&') {
                    val decoded = readEntity()
                    appendContent(decoded)
                } else {
                    appendCharContent(c)
                }
            }
            flushPreBlock()
            flushTableRow()
            flushTextBlock()
            // Bind any trailing anchors to the last block
            if (pendingAnchors.isNotEmpty() && writer.blockCount > 0) {
                val lastIdx = writer.blockCount - 1
                pendingAnchors.forEach { writer.addAnchor(it, lastIdx) }
                pendingAnchors.clear()
            }
        }

        private fun recordPendingAnchors(blockIndex: Int) {
            if (pendingAnchors.isEmpty()) return
            for (anchor in pendingAnchors) {
                writer.addAnchor(anchor, blockIndex)
            }
            pendingAnchors.clear()
        }

        private fun appendContent(s: String) {
            for (c in s) {
                appendCharContent(c)
            }
        }

        private fun appendCharContent(c: Char) {
            if (inTitle) {
                if (titleBuf.length < 200) {
                    val out = if (c.isWhitespace()) ' ' else c
                    if (!(out == ' ' && (titleBuf.isEmpty() || titleBuf.last() == ' '))) {
                        titleBuf.append(out)
                    }
                }
                return
            }
            if (inHead) return

            if (inTableCell) {
                if (cellBuf.length < 400) {
                    val out = if (c.isWhitespace()) ' ' else c
                    if (!(out == ' ' && (cellBuf.isEmpty() || cellBuf.last() == ' '))) {
                        cellBuf.append(out)
                    }
                }
                return
            }

            if (preDepth > 0) {
                if (c == '\r') return
                if (c == '\n') {
                    preLineBuf.append('\n')
                    preLines++
                    if (preLines >= GuideIndexLimits.MAX_LINES_PER_TXT_BLOCK ||
                        preLineBuf.length >= GuideIndexLimits.MAX_CHARS_PER_BLOCK
                    ) {
                        flushPreBlock()
                    }
                } else {
                    if (c == '\t') {
                        preLineBuf.append("    ")
                    } else {
                        preLineBuf.append(c)
                    }
                    if (preLineBuf.length >= GuideIndexLimits.MAX_CHARS_PER_BLOCK) {
                        flushPreBlock()
                    }
                }
                return
            }

            if (c.isWhitespace()) {
                if (!lastWasWs && textBuf.isNotEmpty()) {
                    textBuf.append(' ')
                    lastWasWs = true
                }
                if (textBuf.length >= GuideIndexLimits.MAX_CHARS_PER_BLOCK && headingLevel == 0) {
                    flushTextBlock()
                }
            } else {
                if (currentBlockLinkAnchor == null && activeLinkAnchor != null) {
                    currentBlockLinkAnchor = activeLinkAnchor
                }
                textBuf.append(c)
                lastWasWs = false
                if (textBuf.length >= GuideIndexLimits.MAX_CHARS_PER_BLOCK + 200 && headingLevel == 0) {
                    flushTextBlock()
                }
            }
        }

        private fun flushTextBlock() {
            val trimmed = textBuf.toString().trim()
            textBuf.setLength(0)
            lastWasWs = true
            val anchor = currentBlockLinkAnchor
            currentBlockLinkAnchor = null
            if (trimmed.isEmpty()) return

            val type = when {
                headingLevel > 0 -> GuideBlockType.HEADING
                inListItem -> GuideBlockType.LIST_ITEM
                quoteDepth > 0 -> GuideBlockType.QUOTE
                else -> GuideBlockType.PARAGRAPH
            }
            val displayText = if (type == GuideBlockType.LIST_ITEM) "• $trimmed" else trimmed
            val blockIdx = writer.appendBlock(
                type = type,
                text = displayText,
                headingLevel = headingLevel,
                linkAnchor = anchor
            )
            recordPendingAnchors(blockIdx)
            if (type == GuideBlockType.HEADING) {
                writer.addTocEntry(trimmed, blockIdx, headingLevel)
                if (detectedTitle.isEmpty() && headingLevel <= 2) {
                    detectedTitle = trimmed.take(120)
                }
            }
        }

        private fun flushPreBlock() {
            if (preLineBuf.isEmpty()) {
                preLines = 0
                return
            }
            if (preLineBuf.last() == '\n') {
                preLineBuf.setLength(preLineBuf.length - 1)
            }
            val text = preLineBuf.toString()
            preLineBuf.setLength(0)
            preLines = 0
            if (text.isNotBlank()) {
                val blockIdx = writer.appendBlock(GuideBlockType.PREFORMATTED, text)
                recordPendingAnchors(blockIdx)
            }
        }

        private fun flushTableCell() {
            if (!inTableCell) return
            inTableCell = false
            val cell = cellBuf.toString().trim()
            cellBuf.setLength(0)
            tableCells.add(cell)
        }

        private fun flushTableRow() {
            flushTableCell()
            if (!inTableRow) return
            inTableRow = false
            val nonEmpty = tableCells.any { it.isNotEmpty() }
            if (nonEmpty) {
                val joined = tableCells.joinToString(" | ").trim().take(GuideIndexLimits.MAX_CHARS_PER_BLOCK)
                if (joined.isNotEmpty()) {
                    val blockIdx = writer.appendBlock(GuideBlockType.TABLE_ROW, joined)
                    recordPendingAnchors(blockIdx)
                }
            }
            tableCells.clear()
        }

        private fun handleTagStart() {
            val next = reader.read()
            if (next < 0) return
            val c = next.toChar()

            // Comment / Doctype / CDATA
            if (c == '!') {
                skipDeclarationOrComment()
                return
            }
            // Processing instruction
            if (c == '?') {
                skipUntilChar('>')
                return
            }

            val isClosing = (c == '/')
            val tagNameBuf = StringBuilder(16)
            var cur = if (isClosing) reader.read() else next
            while (cur >= 0) {
                val tc = cur.toChar()
                if (tc.isLetterOrDigit() || tc == '-' || tc == ':' || tc == '_') {
                    if (tagNameBuf.length < 32) tagNameBuf.append(tc.lowercaseChar())
                    cur = reader.read()
                } else {
                    reader.unread(cur)
                    break
                }
            }
            val tag = tagNameBuf.toString()
            if (tag.isEmpty()) {
                if (!isClosing) appendCharContent('<')
                return
            }

            if (isClosing) {
                skipUntilChar('>')
                handleClosingTag(tag)
                return
            }

            // Opening tag: parse only the tiny attributes we care about and stream `img[src]` directly.
            val parsed = parseAttributes(tag)
            handleOpeningTag(tag, parsed)

            if (tag in SKIP_TAGS && !parsed.selfClosing) {
                skipRawTagBody(tag)
            }
        }

        private data class ParsedTagAttrs(
            val selfClosing: Boolean,
            val id: String?,
            val name: String?,
            val href: String?,
            val alt: String?,
            val widthPx: Int?,
            val heightPx: Int?,
            val extractedImageRelPath: String?,
            val extractedImageFile: File?,
            val extractedImageBytes: Long
        )

        private fun parseAttributes(tag: String): ParsedTagAttrs {
            var selfClosing = false
            var idVal: String? = null
            var nameVal: String? = null
            var hrefVal: String? = null
            var altVal: String? = null
            var widthPx: Int? = null
            var heightPx: Int? = null
            var imgRelPath: String? = null
            var imgFile: File? = null
            var imgBytes = 0L

            val isImg = (tag == "img")
            val wantsHref = (tag == "a")
            val wantsName = (tag == "a")

            while (true) {
                val c = skipWhitespaceAndPeek()
                if (c < 0) break
                val ch = c.toChar()
                if (ch == '>') {
                    reader.read()
                    break
                }
                if (ch == '/') {
                    reader.read()
                    val after = reader.read()
                    if (after == '>'.code) {
                        selfClosing = true
                        break
                    } else if (after >= 0) {
                        reader.unread(after)
                    }
                    continue
                }

                val attrName = readAttrName()
                if (attrName.isEmpty()) {
                    reader.read()
                    continue
                }

                val eqCheck = skipWhitespaceAndPeek()
                if (eqCheck != '='.code) {
                    continue
                }
                reader.read() // consume '='

                val valStart = skipWhitespaceAndPeek()
                if (valStart < 0) break
                val quote = if (valStart == '"'.code || valStart == '\''.code) {
                    reader.read().toChar()
                } else {
                    null
                }

                if (isImg && attrName == "src") {
                    val extracted = readImgSrcAttribute(quote)
                    if (extracted != null) {
                        imgRelPath = extracted.relPath
                        imgFile = extracted.file
                        imgBytes = extracted.byteSize
                    }
                } else if (attrName == "id" ||
                    (wantsName && attrName == "name") ||
                    (wantsHref && attrName == "href") ||
                    (isImg && (attrName == "alt" || attrName == "width" || attrName == "height"))
                ) {
                    val value = readBoundedAttrValue(quote, MAX_SMALL_ATTR_CHARS)
                    when (attrName) {
                        "id" -> idVal = value
                        "name" -> nameVal = value
                        "href" -> hrefVal = value
                        "alt" -> altVal = value
                        "width" -> widthPx = parsePxDimension(value)
                        "height" -> heightPx = parsePxDimension(value)
                    }
                } else {
                    skipAttrValue(quote)
                }
            }

            return ParsedTagAttrs(
                selfClosing = selfClosing || tag in VOID_TAGS,
                id = idVal,
                name = nameVal,
                href = hrefVal,
                alt = altVal,
                widthPx = widthPx,
                heightPx = heightPx,
                extractedImageRelPath = imgRelPath,
                extractedImageFile = imgFile,
                extractedImageBytes = imgBytes
            )
        }

        private data class ExtractedImage(val file: File, val relPath: String, val byteSize: Long)

        /**
         * Streams `img[src]` directly from the HTML reader: if it starts with
         * `data:image/(png|jpeg|jpg|webp|gif);base64,`, decodes Base64 straight to disk
         * with a tiny buffer and zero full-string allocation.
         */
        private fun readImgSrcAttribute(quote: Char?): ExtractedImage? {
            val prefix = StringBuilder(64)
            var hitEnd = false
            while (prefix.length < 64) {
                val n = reader.read()
                if (n < 0) {
                    hitEnd = true
                    break
                }
                val ch = n.toChar()
                if (isAttrEnd(ch, quote)) {
                    if (quote == null && ch == '>') reader.unread(n)
                    hitEnd = true
                    break
                }
                prefix.append(ch)
                if (ch == ',') break
            }

            val prefixStr = prefix.toString().trimStart()
            val lower = prefixStr.lowercase()
            if (hitEnd || !lower.startsWith(DATA_IMAGE_PREFIX) || !lower.contains(";base64,") || !writer.canExtractMoreImages()) {
                if (!hitEnd) skipAttrValue(quote)
                return null
            }

            val subtype = lower.substring(DATA_IMAGE_PREFIX.length).substringBefore(';').trim()
            val ext = when (subtype) {
                "png" -> "png"
                "jpeg", "jpg" -> "jpg"
                "webp" -> "webp"
                "gif" -> "gif"
                else -> {
                    skipAttrValue(quote)
                    return null
                }
            }

            val (file, relPath) = writer.allocateImageFile(ext)
            val decodedBytes = streamDecodeBase64ToFile(file, quote)
            if (decodedBytes == null || decodedBytes < GuideIndexLimits.MIN_IMAGE_BYTES) {
                runCatching { file.delete() }
                return null
            }
            val dims = probeImageDimensions(file, ext)
            if (dims != null &&
                (dims.first < GuideIndexLimits.MIN_IMAGE_DIMENSION_PX ||
                    dims.second < GuideIndexLimits.MIN_IMAGE_DIMENSION_PX)
            ) {
                runCatching { file.delete() }
                return null
            }
            return ExtractedImage(file, relPath, decodedBytes)
        }

        private fun streamDecodeBase64ToFile(destFile: File, quote: Char?): Long? {
            val maxAllowed = minOf(
                GuideIndexLimits.MAX_IMAGE_BYTES.toLong(),
                GuideIndexLimits.MAX_TOTAL_IMAGE_BYTES - writer.extractedImageBytes
            )
            if (maxAllowed < GuideIndexLimits.MIN_IMAGE_BYTES) {
                skipAttrValue(quote)
                return null
            }

            var written = 0L
            var exceeded = false
            val quartet = IntArray(4)
            var qLen = 0
            val outChunk = ByteArray(4096)
            var outPos = 0

            BufferedOutputStream(FileOutputStream(destFile), 4096).use { out ->
                fun flushOut() {
                    if (outPos > 0) {
                        out.write(outChunk, 0, outPos)
                        outPos = 0
                    }
                }

                fun emitByte(b: Int) {
                    written++
                    if (written > maxAllowed) {
                        exceeded = true
                        return
                    }
                    outChunk[outPos++] = b.toByte()
                    if (outPos >= outChunk.size) flushOut()
                }

                while (true) {
                    val n = reader.read()
                    if (n < 0) break
                    val ch = n.toChar()
                    if (isAttrEnd(ch, quote)) {
                        if (quote == null && ch == '>') reader.unread(n)
                        break
                    }
                    if (exceeded) continue
                    val v = base64Value(ch)
                    if (v == -2) continue // whitespace / ignorable
                    if (v == -3) {
                        // '=' padding
                        quartet[qLen++] = -1
                    } else if (v >= 0) {
                        quartet[qLen++] = v
                    } else {
                        continue
                    }

                    if (qLen == 4) {
                        val a = quartet[0]
                        val b = quartet[1]
                        val c = quartet[2]
                        val d = quartet[3]
                        if (a >= 0 && b >= 0) {
                            emitByte((a shl 2) or (b ushr 4))
                            if (c >= 0) {
                                emitByte(((b and 0x0F) shl 4) or (c ushr 2))
                                if (d >= 0) {
                                    emitByte(((c and 0x03) shl 6) or d)
                                }
                            }
                        }
                        qLen = 0
                    }
                }
                if (!exceeded) flushOut()
            }

            return if (exceeded) null else written
        }

        private fun handleOpeningTag(tag: String, attrs: ParsedTagAttrs) {
            attrs.id?.takeIf { it.isNotBlank() }?.let { pendingAnchors.add(it.trim()) }
            if (tag == "a") {
                attrs.name?.takeIf { it.isNotBlank() }?.let { pendingAnchors.add(it.trim()) }
                val href = attrs.href?.trim()
                if (href != null && href.startsWith("#") && href.length > 1) {
                    activeLinkAnchor = href.substring(1).trim()
                }
            }

            when (tag) {
                "head" -> inHead = true
                "title" -> if (inHead) {
                    inTitle = true
                    titleBuf.setLength(0)
                }
                "body" -> {
                    inHead = false
                    inTitle = false
                }
                "br" -> {
                    if (preDepth > 0) {
                        appendCharContent('\n')
                    } else if (!inTableCell) {
                        flushTextBlock()
                    } else {
                        appendCharContent(' ')
                    }
                }
                "hr" -> {
                    flushPreBlock()
                    flushTableRow()
                    flushTextBlock()
                    val idx = writer.appendBlock(GuideBlockType.DIVIDER, "")
                    recordPendingAnchors(idx)
                }
                "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    flushPreBlock()
                    flushTableRow()
                    flushTextBlock()
                    headingLevel = tag[1] - '0'
                }
                "pre" -> {
                    flushTableRow()
                    flushTextBlock()
                    preDepth++
                }
                "blockquote" -> {
                    flushTextBlock()
                    quoteDepth++
                }
                "ul", "ol" -> {
                    flushTextBlock()
                    listDepth++
                }
                "li" -> {
                    flushTextBlock()
                    inListItem = true
                }
                "tr" -> {
                    flushTextBlock()
                    flushTableRow()
                    inTableRow = true
                }
                "td", "th" -> {
                    if (!inTableRow) {
                        flushTextBlock()
                        inTableRow = true
                    } else {
                        flushTableCell()
                    }
                    inTableCell = true
                    cellBuf.setLength(0)
                }
                "img" -> {
                    val imgFile = attrs.extractedImageFile
                    val relPath = attrs.extractedImageRelPath
                    val tooSmallAttr = (attrs.widthPx != null && attrs.widthPx < GuideIndexLimits.MIN_IMAGE_DIMENSION_PX) ||
                        (attrs.heightPx != null && attrs.heightPx < GuideIndexLimits.MIN_IMAGE_DIMENSION_PX)
                    if (imgFile != null && relPath != null) {
                        if (tooSmallAttr) {
                            runCatching { imgFile.delete() }
                        } else {
                            flushTextBlock()
                            writer.recordExtractedImage(attrs.extractedImageBytes)
                            val blockIdx = writer.appendImageBlock(relPath, attrs.alt.orEmpty())
                            recordPendingAnchors(blockIdx)
                        }
                    } else if (!attrs.alt.isNullOrBlank() && !tooSmallAttr && !inHead) {
                        val alt = attrs.alt.trim()
                        if (alt.length >= 3) {
                            appendContent(" [$alt] ")
                        }
                    }
                }
                else -> {
                    if (tag in BLOCK_BREAK_TAGS) {
                        flushTextBlock()
                    }
                }
            }
        }

        private fun handleClosingTag(tag: String) {
            when (tag) {
                "head" -> {
                    inHead = false
                    inTitle = false
                }
                "title" -> {
                    inTitle = false
                    val t = titleBuf.toString().trim()
                    if (t.isNotEmpty() && detectedTitle.isEmpty()) {
                        detectedTitle = t
                    }
                    titleBuf.setLength(0)
                }
                "a" -> activeLinkAnchor = null
                "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    flushTextBlock()
                    headingLevel = 0
                }
                "pre" -> {
                    flushPreBlock()
                    if (preDepth > 0) preDepth--
                }
                "blockquote" -> {
                    flushTextBlock()
                    if (quoteDepth > 0) quoteDepth--
                }
                "ul", "ol" -> {
                    flushTextBlock()
                    inListItem = false
                    if (listDepth > 0) listDepth--
                }
                "li" -> {
                    flushTextBlock()
                    inListItem = false
                }
                "td", "th" -> flushTableCell()
                "tr" -> flushTableRow()
                "table" -> flushTableRow()
                else -> {
                    if (tag in BLOCK_BREAK_TAGS) {
                        flushTextBlock()
                    }
                }
            }
        }

        private fun skipDeclarationOrComment() {
            val c1 = reader.read()
            if (c1 < 0) return
            if (c1 == '-'.code) {
                val c2 = reader.read()
                if (c2 == '-'.code) {
                    // Comment: skip until "-->"
                    var dashCount = 0
                    while (true) {
                        val n = reader.read()
                        if (n < 0) return
                        when (n.toChar()) {
                            '-' -> dashCount++
                            '>' -> if (dashCount >= 2) return else dashCount = 0
                            else -> dashCount = 0
                        }
                    }
                } else if (c2 >= 0) {
                    reader.unread(c2)
                }
            } else if (c1 == '['.code) {
                // CDATA: skip until "]]>"
                var bracketCount = 0
                while (true) {
                    val n = reader.read()
                    if (n < 0) return
                    when (n.toChar()) {
                        ']' -> bracketCount++
                        '>' -> if (bracketCount >= 2) return else bracketCount = 0
                        else -> bracketCount = 0
                    }
                }
            }
            skipUntilChar('>')
        }

        private fun skipRawTagBody(tagName: String) {
            val target = "</$tagName"
            val targetLen = target.length
            var matched = 0
            while (true) {
                val n = reader.read()
                if (n < 0) return
                val lc = n.toChar().lowercaseChar()
                if (lc == target[matched]) {
                    matched++
                    if (matched == targetLen) {
                        val next = reader.read()
                        if (next < 0) return
                        val nc = next.toChar()
                        if (nc == '>' || nc.isWhitespace() || nc == '/') {
                            if (nc != '>') skipUntilChar('>')
                            return
                        }
                        matched = 0
                    }
                } else {
                    matched = if (lc == '<') 1 else 0
                }
            }
        }

        private fun skipUntilChar(target: Char) {
            while (true) {
                val n = reader.read()
                if (n < 0 || n.toChar() == target) return
            }
        }

        private fun skipWhitespaceAndPeek(): Int {
            while (true) {
                val n = reader.read()
                if (n < 0) return -1
                if (!n.toChar().isWhitespace()) {
                    reader.unread(n)
                    return n
                }
            }
        }

        private fun readAttrName(): String {
            val sb = StringBuilder(16)
            while (true) {
                val n = reader.read()
                if (n < 0) break
                val ch = n.toChar()
                if (ch.isWhitespace() || ch == '=' || ch == '>' || ch == '/') {
                    reader.unread(n)
                    break
                }
                if (sb.length < 32) sb.append(ch.lowercaseChar())
            }
            return sb.toString()
        }

        private fun readBoundedAttrValue(quote: Char?, maxChars: Int): String {
            val sb = StringBuilder(minOf(64, maxChars))
            while (true) {
                val n = reader.read()
                if (n < 0) break
                val ch = n.toChar()
                if (isAttrEnd(ch, quote)) {
                    if (quote == null && ch == '>') reader.unread(n)
                    break
                }
                if (ch == '&') {
                    val decoded = readEntity()
                    if (sb.length < maxChars) {
                        sb.append(decoded.take(maxChars - sb.length))
                    }
                } else if (sb.length < maxChars) {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        private fun skipAttrValue(quote: Char?) {
            while (true) {
                val n = reader.read()
                if (n < 0) return
                val ch = n.toChar()
                if (isAttrEnd(ch, quote)) {
                    if (quote == null && ch == '>') reader.unread(n)
                    return
                }
            }
        }

        private fun isAttrEnd(ch: Char, quote: Char?): Boolean =
            if (quote != null) ch == quote else (ch.isWhitespace() || ch == '>')

        private fun readEntity(): String {
            val buf = StringBuilder(12)
            var endedWithSemi = false
            while (buf.length < 12) {
                val n = reader.read()
                if (n < 0) break
                val ch = n.toChar()
                if (ch == ';') {
                    endedWithSemi = true
                    break
                }
                if (!(ch.isLetterOrDigit() || ch == '#')) {
                    reader.unread(n)
                    break
                }
                buf.append(ch)
            }
            val token = buf.toString()
            if (token.isEmpty()) return "&"
            return decodeEntity(token) ?: if (endedWithSemi) "&$token;" else "&$token"
        }
    }

    private fun parsePxDimension(raw: String): Int? {
        val digits = raw.trim().takeWhile { it.isDigit() }
        return digits.toIntOrNull()
    }

    private fun base64Value(c: Char): Int = when (c) {
        in 'A'..'Z' -> c - 'A'
        in 'a'..'z' -> (c - 'a') + 26
        in '0'..'9' -> (c - '0') + 52
        '+' -> 62
        '/' -> 63
        '=' -> -3
        ' ', '\t', '\r', '\n' -> -2
        else -> -1
    }

    internal fun decodeEntity(token: String): String? {
        if (token.startsWith("#")) {
            val num = if (token.length >= 2 && (token[1] == 'x' || token[1] == 'X')) {
                token.substring(2).toIntOrNull(16)
            } else {
                token.substring(1).toIntOrNull(10)
            } ?: return null
            if (num <= 0 || num > 0x10FFFF) return null
            return if (num == 0xA0) " " else String(Character.toChars(num))
        }
        return when (token) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            "nbsp" -> " "
            "mdash" -> "—"
            "ndash" -> "–"
            "hellip" -> "…"
            "lsquo" -> "‘"
            "rsquo" -> "’"
            "ldquo" -> "“"
            "rdquo" -> "”"
            "bull" -> "•"
            "middot" -> "·"
            "rarr" -> "→"
            "larr" -> "←"
            "uarr" -> "↑"
            "darr" -> "↓"
            "times" -> "×"
            "divide" -> "÷"
            "copy" -> "©"
            "reg" -> "®"
            "trade" -> "™"
            "eacute" -> "é"
            "Eacute" -> "É"
            "egrave" -> "è"
            "aacute" -> "á"
            "iacute" -> "í"
            "oacute" -> "ó"
            "uacute" -> "ú"
            "ntilde" -> "ñ"
            "uuml" -> "ü"
            else -> null
        }
    }

    /**
     * Lightweight header-only dimension probe (reads <= 64 KiB max) to filter out tiny
     * tracking pixels and decorative icons without allocating pixel buffers.
     */
    internal fun probeImageDimensions(file: File, ext: String): Pair<Int, Int>? {
        return runCatching {
            file.inputStream().use { input ->
                when (ext) {
                    "png" -> {
                        val hdr = ByteArray(24)
                        if (input.read(hdr) < 24) return null
                        if (hdr[0] != 0x89.toByte() || hdr[1] != 0x50.toByte()) return null
                        val w = readBeInt(hdr, 16)
                        val h = readBeInt(hdr, 20)
                        w to h
                    }
                    "gif" -> {
                        val hdr = ByteArray(10)
                        if (input.read(hdr) < 10) return null
                        if (hdr[0] != 'G'.code.toByte() || hdr[1] != 'I'.code.toByte()) return null
                        val w = (hdr[6].toInt() and 0xFF) or ((hdr[7].toInt() and 0xFF) shl 8)
                        val h = (hdr[8].toInt() and 0xFF) or ((hdr[9].toInt() and 0xFF) shl 8)
                        w to h
                    }
                    "jpg" -> probeJpegDimensions(input)
                    "webp" -> {
                        val hdr = ByteArray(30)
                        if (input.read(hdr) < 30) return null
                        val chunk = String(hdr, 12, 4, Charsets.ISO_8859_1)
                        when (chunk) {
                            "VP8X" -> {
                                val w = 1 + ((hdr[24].toInt() and 0xFF) or ((hdr[25].toInt() and 0xFF) shl 8) or ((hdr[26].toInt() and 0xFF) shl 16))
                                val h = 1 + ((hdr[27].toInt() and 0xFF) or ((hdr[28].toInt() and 0xFF) shl 8) or ((hdr[29].toInt() and 0xFF) shl 16))
                                w to h
                            }
                            "VP8 " -> {
                                val w = ((hdr[26].toInt() and 0xFF) or ((hdr[27].toInt() and 0xFF) shl 8)) and 0x3FFF
                                val h = ((hdr[28].toInt() and 0xFF) or ((hdr[29].toInt() and 0xFF) shl 8)) and 0x3FFF
                                w to h
                            }
                            "VP8L" -> {
                                val b0 = hdr[21].toInt() and 0xFF
                                val b1 = hdr[22].toInt() and 0xFF
                                val b2 = hdr[23].toInt() and 0xFF
                                val b3 = hdr[24].toInt() and 0xFF
                                val w = 1 + (b0 or ((b1 and 0x3F) shl 8))
                                val h = 1 + (((b1 and 0xC0) ushr 6) or (b2 shl 2) or ((b3 and 0x0F) shl 10))
                                w to h
                            }
                            else -> null
                        }
                    }
                    else -> null
                }
            }
        }.getOrNull()
    }

    private fun probeJpegDimensions(input: InputStream): Pair<Int, Int>? {
        if (input.read() != 0xFF || input.read() != 0xD8) return null
        var scanned = 2
        while (scanned < 64 * 1024) {
            var marker = input.read()
            if (marker < 0) return null
            scanned++
            while (marker != 0xFF) {
                marker = input.read()
                if (marker < 0) return null
                scanned++
            }
            var code = input.read()
            while (code == 0xFF) {
                code = input.read()
            }
            if (code < 0) return null
            scanned++
            if (code == 0xD9 || code == 0xDA) return null
            val hi = input.read()
            val lo = input.read()
            if (hi < 0 || lo < 0) return null
            val segLen = (hi shl 8) or lo
            if (segLen < 2) return null
            if (code in 0xC0..0xCF && code != 0xC4 && code != 0xC8 && code != 0xCC) {
                val buf = ByteArray(5)
                if (input.read(buf) < 5) return null
                val h = ((buf[1].toInt() and 0xFF) shl 8) or (buf[2].toInt() and 0xFF)
                val w = ((buf[3].toInt() and 0xFF) shl 8) or (buf[4].toInt() and 0xFF)
                return w to h
            }
            var skipRem = (segLen - 2).toLong()
            scanned += segLen
            while (skipRem > 0) {
                val s = input.skip(skipRem)
                if (s <= 0) {
                    if (input.read() < 0) return null
                    skipRem--
                } else {
                    skipRem -= s
                }
            }
        }
        return null
    }

    private fun readBeInt(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)
}

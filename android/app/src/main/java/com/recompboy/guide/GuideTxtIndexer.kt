package com.recompboy.guide

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Memory-bounded streaming indexer for plain-text GameFAQs guides (`.txt`).
 *
 * Reads via a fixed 32 KiB buffer, detects UTF-8/UTF-16/Windows-1252 encoding,
 * extracts GameFAQs section headers into the Table of Contents, and groups lines
 * into bounded monospace blocks while preserving ASCII art/map spacing.
 */
object GuideTxtIndexer {
    private const val SNIFF_BYTES = 32 * 1024
    private val BRACKET_TAG_REGEX = Regex("""^\[[A-Za-z0-9._\- /]{1,24}\]\s*\S.*$|^.*\S\s*\[[A-Za-z0-9._\- /]{1,24}\]$""")
    private val NUMBERED_HEADING_REGEX = Regex("""^(?:[0-9]{1,3}(?:\.[0-9]{1,2})?|[IVXLCDM]{1,6})[.)]\s+[A-Za-z0-9].*$""")

    fun index(
        input: InputStream,
        targetDir: File,
        fallbackTitle: String = "Guide"
    ): GuideIndexMeta {
        return GuideIndexCodec.buildAtomically(targetDir) { writer ->
            val bounded = BoundedDigestInputStream(input, GuideIndexLimits.MAX_TXT_BYTES)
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
                throw GuideIndexException("Text guide is empty.")
            }
            val hasUtf16Bom = sniffLen >= 2 && (
                (sniffBuf[0] == 0xFF.toByte() && sniffBuf[1] == 0xFE.toByte()) ||
                    (sniffBuf[0] == 0xFE.toByte() && sniffBuf[1] == 0xFF.toByte())
                )
            if (!hasUtf16Bom && GuideFormatDetector.looksBinary(sniffBuf, sniffLen)) {
                throw GuideIndexException("File appears to be binary rather than plain text.")
            }

            val (charset, bomBytes) = GuideIndexCodec.detectTextCharset(sniffBuf, sniffLen)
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

            val reader = BufferedReader(InputStreamReader(buffered, charset), GuideIndexLimits.STREAM_BUFFER_BYTES)

            var detectedTitle = ""
            var prevRawLine: String? = null
            var curLine: String? = reader.readLine()?.let(::normalizeLine)
            var nextLine: String? = if (curLine != null) reader.readLine()?.let(::normalizeLine) else null
            var curLineNum = 1
            var nonEmptyLineCount = 0

            val chunkBuilder = StringBuilder(2048)
            var chunkLines = 0
            var chunkStartLine = 1

            fun flushChunk() {
                if (chunkLines == 0) return
                // Trim trailing single newline added between lines.
                if (chunkBuilder.isNotEmpty() && chunkBuilder[chunkBuilder.length - 1] == '\n') {
                    chunkBuilder.setLength(chunkBuilder.length - 1)
                }
                if (chunkBuilder.isNotEmpty()) {
                    writer.appendBlock(
                        type = GuideBlockType.PREFORMATTED,
                        text = chunkBuilder.toString(),
                        aux = chunkStartLine
                    )
                }
                chunkBuilder.setLength(0)
                chunkLines = 0
            }

            fun appendToChunk(line: String, lineNum: Int) {
                if (chunkLines == 0) {
                    chunkStartLine = lineNum
                }
                val willExceedLines = chunkLines >= GuideIndexLimits.MAX_LINES_PER_TXT_BLOCK
                val willExceedChars = chunkBuilder.length + line.length + 1 > GuideIndexLimits.MAX_CHARS_PER_BLOCK
                val softBlankSplit = line.isBlank() && chunkLines >= GuideIndexLimits.SOFT_SPLIT_LINES_PER_TXT_BLOCK

                if (chunkLines > 0 && (willExceedLines || willExceedChars || softBlankSplit)) {
                    flushChunk()
                    chunkStartLine = lineNum
                    if (softBlankSplit) return
                }

                // If a single line is extremely long (e.g. unwrapped paragraph), split safely.
                if (line.length > GuideIndexLimits.MAX_CHARS_PER_BLOCK) {
                    flushChunk()
                    var start = 0
                    while (start < line.length) {
                        val end = minOf(start + GuideIndexLimits.MAX_CHARS_PER_BLOCK, line.length)
                        writer.appendBlock(
                            type = GuideBlockType.PREFORMATTED,
                            text = line.substring(start, end),
                            aux = lineNum
                        )
                        start = end
                    }
                    return
                }

                chunkBuilder.append(line).append('\n')
                chunkLines++
            }

            while (curLine != null) {
                val line = curLine
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    nonEmptyLineCount++
                    if (detectedTitle.isEmpty() && !isDividerLine(trimmed) && trimmed.length in 3..90) {
                        detectedTitle = trimmed
                    }
                }

                val headingLevel = detectHeadingLevel(prevRawLine, line, nextLine)
                if (headingLevel > 0) {
                    flushChunk()
                    val headingText = trimmed.trim('=', '-', '*', '#', '~', '+').trim().ifEmpty { trimmed }
                    val blockIdx = writer.appendBlock(
                        type = GuideBlockType.HEADING,
                        text = headingText,
                        headingLevel = headingLevel,
                        aux = curLineNum
                    )
                    writer.addTocEntry(headingText, blockIdx, headingLevel)

                    // If the next line is purely an underline divider for this heading, consume it cleanly.
                    if (nextLine != null && isDividerLine(nextLine.trim())) {
                        prevRawLine = nextLine
                        curLine = reader.readLine()?.let(::normalizeLine)
                        curLineNum += 2
                        nextLine = if (curLine != null) reader.readLine()?.let(::normalizeLine) else null
                        continue
                    }
                } else if (isDividerLine(trimmed) && trimmed.length >= 16 &&
                    prevRawLine?.isBlank() != false && nextLine?.isBlank() != false
                ) {
                    flushChunk()
                    writer.appendBlock(GuideBlockType.DIVIDER, "", aux = curLineNum)
                } else {
                    appendToChunk(line, curLineNum)
                }

                prevRawLine = line
                curLine = nextLine
                curLineNum++
                nextLine = if (curLine != null) reader.readLine()?.let(::normalizeLine) else null
            }

            flushChunk()

            // Drain any trailing bytes so SHA-256 covers the exact input stream.
            val drainBuf = ByteArray(4096)
            while (buffered.read(drainBuf) > 0) {
                // no-op
            }

            if (nonEmptyLineCount == 0 || writer.blockCount == 0) {
                throw GuideIndexException("Text guide contains no readable text.")
            }

            GuideIndexMeta(
                version = GuideIndexLimits.SCHEMA_VERSION,
                sourceSha256 = bounded.sha256Hex(),
                format = GuideFormat.TXT,
                detectedTitle = detectedTitle.ifBlank { fallbackTitle },
                blockCount = writer.blockCount,
                totalTextBytes = writer.totalTextBytes,
                imageCount = 0,
                extractedImageBytes = 0L,
                toc = writer.snapshotToc(),
                anchors = writer.snapshotAnchors()
            )
        }
    }

    private fun normalizeLine(raw: String): String {
        val noCr = if (raw.endsWith('\r')) raw.dropLast(1) else raw
        if (noCr.indexOf('\t') < 0) return noCr
        val sb = StringBuilder(noCr.length + 16)
        var col = 0
        for (c in noCr) {
            if (c == '\t') {
                val spaces = 4 - (col % 4)
                repeat(spaces) { sb.append(' ') }
                col += spaces
            } else {
                sb.append(c)
                col++
            }
        }
        return sb.toString()
    }

    private fun isDividerLine(trimmed: String): Boolean {
        if (trimmed.length < 6) return false
        var divChars = 0
        for (c in trimmed) {
            if (c in "=-*#~+_") {
                divChars++
            } else if (!c.isWhitespace()) {
                return false
            }
        }
        return divChars >= 6
    }

    private fun detectHeadingLevel(prevLine: String?, line: String, nextLine: String?): Int {
        val trimmed = line.trim()
        if (trimmed.length !in 3..84) return 0
        if (isDividerLine(trimmed)) return 0
        if (trimmed.none { it.isLetterOrDigit() }) return 0
        // Avoid misclassifying ASCII table rows with pipes.
        if (trimmed.count { it == '|' } >= 2) return 0

        val nextTrim = nextLine?.trim().orEmpty()
        val prevTrim = prevLine?.trim().orEmpty()

        // Underlined / boxed title (classic GameFAQs section banner)
        if (isDividerLine(nextTrim)) {
            val major = nextTrim.firstOrNull { !it.isWhitespace() } in setOf('=', '#', '*')
            return if (major || isDividerLine(prevTrim)) 1 else 2
        }

        // Bracketed GameFAQs section tag: e.g. "[1.0] Walkthrough" or "Walkthrough [WALK01]"
        if ((prevLine == null || prevTrim.isEmpty() || isDividerLine(prevTrim)) &&
            BRACKET_TAG_REGEX.matches(trimmed) &&
            !trimmed.contains("....")
        ) {
            return 2
        }

        // Clean numbered section heading surrounded by whitespace
        if (prevTrim.isEmpty() &&
            trimmed.length <= 72 &&
            NUMBERED_HEADING_REGEX.matches(trimmed) &&
            !trimmed.endsWith('.') &&
            !trimmed.contains("....") &&
            (nextLine == null || nextTrim.isEmpty() || isDividerLine(nextTrim))
        ) {
            return 2
        }

        return 0
    }
}

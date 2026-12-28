package com.recompboy

import com.recompboy.guide.GuideBlockType
import com.recompboy.guide.GuideDocumentReader
import com.recompboy.guide.GuideFormat
import com.recompboy.guide.GuideFormatDetector
import com.recompboy.guide.GuideIndexException
import com.recompboy.guide.GuideTxtIndexer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset

class GuideTxtIndexerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun indexesPlainTxtWithTocAndAsciiMapPreservation() {
        val faq = """
            ===============================================================================
            DUSK RELAY - PILOT HANDBOOK
            ===============================================================================

            [1.0] Introduction
            Fly east above the ridge. Pick up five lights before landing.

            [2.0] Beacon Route Map
            +-------+-------+
            | RIDGE | LIGHT |
            +-------+-------+
            | START |  PORT |
            +-------+-------+

            3. Final Approach

            Line up with the last beacon and hold altitude until it reaches you.
        """.trimIndent() + "\n"

        val indexDir = File(tmp.root, "faq_idx")
        val meta = GuideTxtIndexer.index(
            input = ByteArrayInputStream(faq.toByteArray(Charsets.UTF_8)),
            targetDir = indexDir,
            fallbackTitle = "Fallback"
        )

        assertEquals(GuideFormat.TXT, meta.format)
        assertEquals(64, meta.sourceSha256.length)
        assertTrue("Expected TOC entries, got ${meta.toc}", meta.toc.size >= 3)
        assertTrue(meta.toc.any { it.title.contains("Introduction") })
        assertTrue(meta.toc.any { it.title.contains("Beacon Route Map") })
        assertTrue(meta.toc.any { it.title.contains("Final Approach") })

        GuideDocumentReader.open(indexDir).use { reader ->
            val allText = (0 until reader.blockCount).joinToString("\n") { reader.readBlock(it).text }
            assertTrue(allText.contains("| RIDGE | LIGHT |"))
            assertTrue(allText.contains("| START |  PORT |"))

            val mapToc = reader.toc.first { it.title.contains("Beacon Route Map") }
            val headingBlock = reader.readBlock(mapToc.blockIndex)
            assertEquals(GuideBlockType.HEADING, headingBlock.type)
            assertTrue(headingBlock.text.contains("Beacon Route Map"))
        }
    }

    @Test
    fun decodesWindows1252PlainTextCleanly() {
        val cp1252 = Charset.forName("windows-1252")
        val text = "Café Run — Courier’s Guide\r\n==================\r\n“Don’t spill the coffee!”\r\n"
        val rawBytes = text.toByteArray(cp1252)
        // Ensure raw bytes are genuinely non-UTF-8
        assertFalse(String(rawBytes, Charsets.UTF_8).contains("Courier’s"))

        val indexDir = File(tmp.root, "cp1252_idx")
        val meta = GuideTxtIndexer.index(ByteArrayInputStream(rawBytes), indexDir, "Cafe")
        assertTrue(meta.blockCount >= 2)

        GuideDocumentReader.open(indexDir).use { reader ->
            val combined = (0 until reader.blockCount).joinToString("\n") { reader.readBlock(it).text }
            assertTrue("Expected decoded smart quotes and em-dash: $combined", combined.contains("Courier’s"))
            assertTrue(combined.contains("—"))
            assertTrue(combined.contains("Café"))
        }
    }

    @Test
    fun rejectsEmptyAndBinaryFiles() {
        val emptyErr = runCatching {
            GuideTxtIndexer.index(ByteArrayInputStream(ByteArray(0)), File(tmp.root, "empty"))
        }.exceptionOrNull()
        assertTrue(emptyErr is GuideIndexException)

        val binaryBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01)
        assertNull(GuideFormatDetector.detect("fake.txt", binaryBytes))
        val binErr = runCatching {
            GuideTxtIndexer.index(ByteArrayInputStream(binaryBytes), File(tmp.root, "bin"))
        }.exceptionOrNull()
        assertTrue(binErr is GuideIndexException)
    }

    @Test
    fun streamsLarge2MiBTextGuideIntoBoundedBlocks() {
        val lineBytes = "0123456789 ABCDEFGHIJKLMNOPQRSTUVWXYZ walkthrough step line.\n".toByteArray(Charsets.UTF_8)
        val totalLines = 36_000 // ~2.2 MiB
        val streamingInput = object : InputStream() {
            var lineIdx = 0
            var pos = 0
            override fun read(): Int {
                if (lineIdx >= totalLines) return -1
                val b = lineBytes[pos++].toInt() and 0xFF
                if (pos >= lineBytes.size) {
                    pos = 0
                    lineIdx++
                }
                return b
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (lineIdx >= totalLines) return -1
                var written = 0
                while (written < len && lineIdx < totalLines) {
                    val avail = lineBytes.size - pos
                    val toCopy = minOf(avail, len - written)
                    System.arraycopy(lineBytes, pos, b, off + written, toCopy)
                    pos += toCopy
                    written += toCopy
                    if (pos >= lineBytes.size) {
                        pos = 0
                        lineIdx++
                    }
                }
                return written
            }
        }

        val indexDir = File(tmp.root, "large_txt")
        val meta = GuideTxtIndexer.index(streamingInput, indexDir, "Huge FAQ")
        assertTrue("Expected >1000 chunked blocks, got ${meta.blockCount}", meta.blockCount > 1000)

        GuideDocumentReader.open(indexDir).use { reader ->
            val first = reader.readBlock(0)
            val last = reader.readBlock(reader.blockCount - 1)
            assertTrue(first.text.contains("walkthrough step line"))
            assertTrue(last.text.contains("walkthrough step line"))
            assertTrue("Block size must stay bounded", first.text.length <= 2600)
        }
    }
}

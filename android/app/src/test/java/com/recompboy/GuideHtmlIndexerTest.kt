package com.recompboy

import com.recompboy.guide.GuideBlockType
import com.recompboy.guide.GuideDocumentReader
import com.recompboy.guide.GuideFormat
import com.recompboy.guide.GuideHtmlIndexer
import com.recompboy.guide.GuideIndexException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater

class GuideHtmlIndexerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun indexesSingleFileHtmlWithImagesTablesAnchorsAndSkipsChrome() {
        val validPngB64 = Base64.getEncoder().encodeToString(createMinimalPng(32, 24))
        val tinyTrackerPngB64 = Base64.getEncoder().encodeToString(createMinimalPng(1, 1))
        val hugeStyle = "body { font-family: 'Fake'; src: url(data:font/woff2;base64,${"AAAA".repeat(2000)}); }"

        val html = """
            <!DOCTYPE html>
            <!-- Page saved with SingleFile url: https://example.com/guide -->
            <html lang="en">
            <head>
                <meta charset="utf-8">
                <title>Night Shift &mdash; Freight Guide</title>
                <style>$hugeStyle</style>
                <script>window.__secret_js_leak = "DO_NOT_SHOW";</script>
            </head>
            <body>
                <svg width="24" height="24"><text>SVG_IGNORE_ME</text></svg>
                <h1 id="top">Pilot&rsquo;s Log</h1>
                <p>Jump to <a href="#tower">Control Tower</a> for tips &amp; tricks.</p>
                <img src="data:image/png;base64,$tinyTrackerPngB64" width="1" height="1" alt="spacer">
                <img src="data:image/png;base64,$validPngB64" alt="East Hangar Map">
                <ul>
                    <li>Collect the Route Card at Stop E7</li>
                    <li>Send the landing signal</li>
                </ul>
                <pre>
            [W4] -- [E4]
                      |
                    [E7]
                </pre>
                <table>
                    <tr><th>Item</th><th>Location</th></tr>
                    <tr><td>Radio</td><td>Bay D8</td></tr>
                </table>
                <hr>
                <h2 id="tower">Control Tower</h2>
                <blockquote>Tune the radio &amp; wait for permission to land!</blockquote>
                <noscript>NOSCRIPT_IGNORE_ME</noscript>
            </body>
            </html>
        """.trimIndent()

        val indexDir = File(tmp.root, "singlefile_idx")
        val meta = GuideHtmlIndexer.index(
            input = ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)),
            targetDir = indexDir,
            fallbackTitle = "Fallback"
        )

        assertEquals(GuideFormat.HTML, meta.format)
        assertEquals("Night Shift — Freight Guide", meta.detectedTitle)
        assertEquals("Only the 32x24 map should be extracted; 1x1 tracker must be skipped", 1, meta.imageCount)
        assertTrue(meta.extractedImageBytes >= 128)
        assertEquals(2, meta.toc.size)
        assertEquals("Pilot’s Log", meta.toc[0].title)
        assertEquals("Control Tower", meta.toc[1].title)
        assertNotNull(meta.anchors["tower"])

        GuideDocumentReader.open(indexDir).use { reader ->
            val blocks = (0 until reader.blockCount).map { reader.readBlock(it) }
            val allText = blocks.joinToString("\n") { it.text }

            // Must strip JS/CSS/SVG/noscript completely
            assertFalse(allText.contains("DO_NOT_SHOW"))
            assertFalse(allText.contains("font-family"))
            assertFalse(allText.contains("SVG_IGNORE_ME"))
            assertFalse(allText.contains("NOSCRIPT_IGNORE_ME"))

            // Semantic blocks verified
            assertTrue(blocks.any { it.type == GuideBlockType.HEADING && it.text == "Pilot’s Log" })
            assertTrue(blocks.any { it.type == GuideBlockType.PARAGRAPH && it.linkAnchor == "tower" && it.text.contains("tips & tricks") })
            assertTrue(blocks.any { it.type == GuideBlockType.LIST_ITEM && it.text.contains("Route Card") })
            assertTrue(blocks.any { it.type == GuideBlockType.PREFORMATTED && it.text.contains("[W4] -- [E4]") })
            assertTrue(blocks.any { it.type == GuideBlockType.TABLE_ROW && it.text == "Radio | Bay D8" })
            assertTrue(blocks.any { it.type == GuideBlockType.DIVIDER })
            assertTrue(blocks.any { it.type == GuideBlockType.QUOTE && it.text.contains("Tune the radio") })

            val imgBlock = blocks.first { it.type == GuideBlockType.IMAGE }
            assertEquals("East Hangar Map", imgBlock.text)
            val imgFile = reader.resolveImageFile(imgBlock.imageRelativePath)
            assertNotNull(imgFile)
            assertTrue(imgFile!!.isFile && imgFile.length() >= 128)

            // Anchor resolution lands directly on Control Tower heading
            val towerBlockIdx = reader.resolveAnchor("#tower")
            assertNotNull(towerBlockIdx)
            assertEquals("Control Tower", reader.readBlock(towerBlockIdx!!).text)
        }
    }

    @Test
    fun recoversGracefullyFromMalformedHtmlAndSkipsExternalImages() {
        val malformed = """
            <html><body>
            <h1>Broken Guide
            <p>First paragraph with unclosed tags <b>bold <i>italic
            <img src="https://evil.example/tracker.png" alt="Remote Map">
            <p>Second paragraph &#65;&#x42; &unknownEntity;
        """.trimIndent()

        val indexDir = File(tmp.root, "malformed_idx")
        val meta = GuideHtmlIndexer.index(
            input = ByteArrayInputStream(malformed.toByteArray(Charsets.UTF_8)),
            targetDir = indexDir
        )
        assertEquals(0, meta.imageCount)
        GuideDocumentReader.open(indexDir).use { reader ->
            val combined = (0 until reader.blockCount).joinToString("\n") { reader.readBlock(it).text }
            assertTrue(combined.contains("Broken Guide"))
            assertTrue(combined.contains("First paragraph"))
            assertTrue(combined.contains("Second paragraph AB &unknownEntity;"))
        }
    }

    @Test
    fun rejectsEmptyHtmlDocument() {
        val err = runCatching {
            GuideHtmlIndexer.index(
                ByteArrayInputStream("<html><head><style>p{}</style></head><body></body></html>".toByteArray()),
                File(tmp.root, "empty_html")
            )
        }.exceptionOrNull()
        assertTrue(err is GuideIndexException)
    }

    @Test
    fun streamsMultiMegabyteSingleFileHtmlWithEmbeddedImages() {
        val bigPngB64 = Base64.getEncoder().encodeToString(createMinimalPng(64, 64, padBytes = 1500))
        val sb = StringBuilder(4 * 1024 * 1024)
        sb.append("<!doctype html><html><head><title>Large SingleFile</title><style>")
        repeat(5000) { sb.append(".cls$it{color:#fff;margin:0;padding:0;}") }
        sb.append("</style></head><body>")
        for (sec in 1..40) {
            sb.append("<h2 id=\"s$sec\">Chapter $sec</h2>")
            repeat(15) { p ->
                sb.append("<p>Chapter $sec paragraph $p describing enemies, treasures, and secrets in detail.</p>")
            }
            if (sec <= 5) {
                sb.append("<img src=\"data:image/png;base64,").append(bigPngB64).append("\" alt=\"Map $sec\">")
            }
        }
        sb.append("</body></html>")

        val indexDir = File(tmp.root, "huge_singlefile")
        val meta = GuideHtmlIndexer.index(
            input = ByteArrayInputStream(sb.toString().toByteArray(Charsets.UTF_8)),
            targetDir = indexDir
        )
        assertEquals(40, meta.toc.size)
        assertEquals(5, meta.imageCount)
        assertTrue(meta.blockCount > 600)
    }

    /** Generates a genuine, header-valid PNG byte array of size [width]×[height]. */
    private fun createMinimalPng(width: Int, height: Int, padBytes: Int = 160): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(width)
            putInt(height)
            put(8) // bit depth
            put(2) // RGB
            put(0) // compression
            put(0) // filter
            put(0) // interlace
        }.array()
        writeChunk(out, "IHDR", ihdr)

        // Minimal zlib-compressed scanlines (all black)
        val rawScanlines = ByteArray(height * (1 + width * 3))
        val deflater = Deflater()
        deflater.setInput(rawScanlines)
        deflater.finish()
        val idatBuf = ByteArrayOutputStream()
        val tmpBuf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(tmpBuf)
            if (n > 0) idatBuf.write(tmpBuf, 0, n)
        }
        deflater.end()
        writeChunk(out, "IDAT", idatBuf.toByteArray())

        if (padBytes > 0) {
            writeChunk(out, "tEXt", ByteArray(padBytes) { 'A'.code.toByte() })
        }
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        val lenBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array()
        out.write(lenBytes)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        val crcBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc.value.toInt()).array()
        out.write(crcBytes)
    }
}

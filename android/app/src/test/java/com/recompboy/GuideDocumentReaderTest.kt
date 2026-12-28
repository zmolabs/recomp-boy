package com.recompboy

import com.recompboy.guide.GuideBlockType
import com.recompboy.guide.GuideDocumentReader
import com.recompboy.guide.GuideFormat
import com.recompboy.guide.GuideIndexCodec
import com.recompboy.guide.GuideIndexLimits
import com.recompboy.guide.GuideIndexMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GuideDocumentReaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun randomAccessRespectsStrictLruCapAndStreamsSearchWithoutPollutingCache() {
        val indexDir = File(tmp.root, "reader_idx")
        GuideIndexCodec.buildAtomically(indexDir) { writer ->
            for (i in 0 until 2200) {
                val text = if (i % 500 == 0) {
                    "Signal Flare #$i launched over the ridge."
                } else {
                    "Block $i routine walkthrough instruction line."
                }
                val idx = writer.appendBlock(GuideBlockType.PARAGRAPH, text, aux = i)
                if (i == 1500) {
                    writer.addAnchor("waterfall_1500", idx)
                }
            }
            val (imgFile, relPath) = writer.allocateImageFile("png")
            imgFile.writeBytes(ByteArray(256) { 1 })
            writer.recordExtractedImage(256)
            writer.appendImageBlock(relPath, "Overworld Map")

            GuideIndexMeta(
                version = GuideIndexLimits.SCHEMA_VERSION,
                sourceSha256 = "a".repeat(64),
                format = GuideFormat.HTML,
                detectedTitle = "Test Reader Guide",
                blockCount = writer.blockCount,
                totalTextBytes = writer.totalTextBytes,
                imageCount = writer.imageCount,
                extractedImageBytes = writer.extractedImageBytes,
                toc = writer.snapshotToc(),
                anchors = writer.snapshotAnchors()
            )
        }

        // Put a sibling secret file outside images/ to verify path traversal guard
        File(indexDir, "meta.json").also { assertTrue(it.isFile) }

        GuideDocumentReader.open(indexDir, lruCapacity = 32).use { reader ->
            assertEquals(2201, reader.blockCount)

            // Random access across 500 distinct blocks must never exceed LRU cap of 32
            for (i in 0 until 500) {
                val b = reader.readBlock(i * 4)
                assertEquals(i * 4, b.index)
            }
            assertEquals(32, reader.cachedBlockCount)

            // Anchor lookup (case-insensitive & # stripped)
            assertEquals(1500, reader.resolveAnchor("#WATERFALL_1500"))
            assertNull(reader.resolveAnchor("nonexistent"))

            // Image resolution blocks path traversal
            val imgBlock = reader.readBlock(2200)
            assertEquals(GuideBlockType.IMAGE, imgBlock.type)
            assertEquals("Overworld Map", imgBlock.text)
            assertTrue(reader.resolveImageFile(imgBlock.imageRelativePath)!!.isFile)
            assertNull(reader.resolveImageFile("../meta.json"))
            assertNull(reader.resolveImageFile("images/../../meta.json"))

            // Streaming search finds all 5 Signal Flare matches without growing block LRU
            val lruBeforeSearch = reader.cachedBlockCount
            val matches = reader.search("signal flare", maxResults = 10)
            assertEquals(5, matches.size)
            assertEquals(listOf(0, 500, 1000, 1500, 2000), matches.map { it.blockIndex })
            assertEquals(lruBeforeSearch, reader.cachedBlockCount)

            // Search respects maxResults cap & cancellation
            assertEquals(2, reader.search("signal flare", maxResults = 2).size)
            assertEquals(0, reader.search("signal flare", isCancelled = { true }).size)

            reader.clearCache()
            assertEquals(0, reader.cachedBlockCount)
        }
    }
}

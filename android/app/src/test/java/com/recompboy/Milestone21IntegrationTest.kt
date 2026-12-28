package com.recompboy

import com.recompboy.guide.GuideDocumentReader
import com.recompboy.guide.GuideFormat
import com.recompboy.guide.GuideHtmlIndexer
import com.recompboy.guide.GuideIndexCodec
import com.recompboy.guide.GuideTxtIndexer
import com.recompboy.input.GuideNavAction
import com.recompboy.input.HotkeyAction
import com.recompboy.input.InputProfile
import com.recompboy.input.InputRouter
import com.recompboy.input.InputTrigger
import com.recompboy.storage.AttachedGuide
import com.recompboy.storage.CartGuideLibrary
import com.recompboy.storage.GuideLibraryStore
import com.recompboy.storage.GuidePosition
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
import java.nio.charset.Charset
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater

class Milestone21IntegrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun multiGuideTxtAndSingleFileHtmlIndexSwitchSearchAndPersistPositions() {
        val durableDir = File(tmp.root, "saf_guides_cart").apply { mkdirs() }
        val cacheRoot = File(tmp.root, "guide_cache_cart").apply { mkdirs() }

        // 1. Fictional CP1252 .txt guide with ASCII map and TOC
        val cp1252 = Charset.forName("windows-1252")
        val txtBytes = (
            "NIGHT SHIFT — FREIGHT GUIDE\r\n" +
                "=================================\r\n\r\n" +
                "[1.0] Harbor\r\n" +
                "Collect the pilot’s route card from the dock.\r\n\r\n" +
                "[2.0] North Hangar\r\n" +
                "+----+----+\r\n" +
                "| W4 | E4 |\r\n" +
                "+----+----+\r\n" +
                "Find the Skyhook beside the cargo lift.\r\n"
            ).toByteArray(cp1252)
        val txtFile = File(durableDir, "g_walk.txt").apply { writeBytes(txtBytes) }
        val txtCache = File(cacheRoot, "g_walk")
        val txtMeta = GuideTxtIndexer.index(txtFile.inputStream(), txtCache, "Walkthrough")

        // 2. SingleFile HTML guide with embedded PNG map, table, and #anchor
        val pngB64 = Base64.getEncoder().encodeToString(minimalPng(32, 32))
        val htmlBytes = """
            <!DOCTYPE html>
            <!-- Page saved with SingleFile -->
            <html><head><title>Signal Beacons Map</title><style>body{background:#000}</style></head>
            <body>
            <h1 id="intro">Signal Beacons</h1>
            <p>See <a href="#harbor">Harbor Beacons</a> below.</p>
            <img src="data:image/png;base64,$pngB64" alt="Beacon Route Map">
            <h2 id="harbor">Harbor Beacons</h2>
            <table><tr><th>#</th><th>Spot</th></tr><tr><td>1</td><td>Radio Mast roof</td></tr></table>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val htmlFile = File(durableDir, "g_beacons.html").apply { writeBytes(htmlBytes) }
        val htmlCache = File(cacheRoot, "g_beacons")
        val htmlMeta = GuideHtmlIndexer.index(htmlFile.inputStream(), htmlCache, "Beacons")

        // Attach both guides to the same cartridge and persist manifest
        var lib = CartGuideLibrary()
        lib = GuideLibraryStore.addGuide(
            lib,
            AttachedGuide(
                id = "g_walk",
                title = txtMeta.detectedTitle,
                format = GuideFormat.TXT,
                fileName = txtFile.name,
                sourceName = "freight_guide.txt",
                sizeBytes = txtFile.length(),
                sha256 = txtMeta.sourceSha256,
                addedAtMs = 1000L
            )
        ).getOrThrow()
        lib = GuideLibraryStore.addGuide(
            lib,
            AttachedGuide(
                id = "g_beacons",
                title = htmlMeta.detectedTitle,
                format = GuideFormat.HTML,
                fileName = htmlFile.name,
                sourceName = "beacons_singlefile.html",
                sizeBytes = htmlFile.length(),
                sha256 = htmlMeta.sourceSha256,
                addedAtMs = 2000L
            )
        ).getOrThrow()

        // Scroll in guide 1, switch to guide 2, scroll in guide 2, persist JSON
        lib = GuideLibraryStore.updatePosition(lib, "g_walk", GuidePosition(blockIndex = 2, offsetPx = -12, percentTenths = 667, updatedAtMs = 3000L))
        lib = GuideLibraryStore.updatePosition(lib, "g_beacons", GuidePosition(blockIndex = 3, offsetPx = -4, percentTenths = 500, updatedAtMs = 4000L))
        val manifestFile = File(durableDir, GuideLibraryStore.MANIFEST_FILE)
        manifestFile.writeText(GuideLibraryStore.toJsonString(lib), Charsets.UTF_8)

        // Simulate app restart: reload manifest and confirm independent positions + last active guide
        val reloaded = GuideLibraryStore.fromJsonString(manifestFile.readText(Charsets.UTF_8))
        assertEquals("g_beacons", reloaded.lastGuideId)
        assertEquals(2, reloaded.findById("g_walk")!!.position.blockIndex)
        assertEquals(-12, reloaded.findById("g_walk")!!.position.offsetPx)
        assertEquals(3, reloaded.findById("g_beacons")!!.position.blockIndex)

        // Simulate reinstall/cache eviction: delete local cache and rebuild transparently from durable SAF copy
        GuideIndexCodec.deleteRecursivelySafe(htmlCache)
        assertFalse(GuideIndexCodec.isCacheValid(htmlCache, reloaded.findById("g_beacons")!!.sha256))
        val rebuiltMeta = GuideHtmlIndexer.index(htmlFile.inputStream(), htmlCache, "Beacons")
        assertTrue(GuideIndexCodec.isCacheValid(htmlCache, reloaded.findById("g_beacons")!!.sha256))
        assertEquals(1, rebuiltMeta.imageCount)

        // Verify reader opens, resolves anchor, finds search match, and clears LRU on close
        GuideDocumentReader.open(htmlCache).use { reader ->
            val harborIdx = reader.resolveAnchor("#harbor")
            assertNotNull(harborIdx)
            assertEquals("Harbor Beacons", reader.readBlock(harborIdx!!).text)
            val hits = reader.search("Radio Mast")
            assertEquals(1, hits.size)
        }
        GuideDocumentReader.open(txtCache).use { reader ->
            val hits = reader.search("Skyhook")
            assertEquals(1, hits.size)
            assertTrue(reader.toc.any { it.title.contains("North Hangar") })
        }
    }

    @Test
    fun endToEndHotkeySessionIsolatesGameplayAndGatesExitButtons() {
        val router = InputRouter(InputProfile.DEFAULT)

        // Gameplay active before guide opens
        router.onKeyEvent(InputTrigger.KEYCODE_DPAD_RIGHT, down = true)
        assertEquals(InputRouter.BIT_RIGHT, router.gameplayInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_DPAD_RIGHT, down = false)

        // Select + B opens guide
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val openRes = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = true)
        assertEquals(listOf(HotkeyAction.GUIDE), openRes.triggeredHotkeys)
        router.onGuideOverlayEntered()
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)

        assertEquals(0, router.gameplayInputMask())
        assertEquals(0, router.turboInputMask())
        assertFalse(router.canResume(cartLoaded = true, activityResumed = true, drawerOpen = false))

        // Navigate sections, switch guides, open TOC, dismiss via Select + B
        assertEquals(listOf(GuideNavAction.PAGE_DOWN), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = true).guideNavActions)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = false)
        assertEquals(listOf(GuideNavAction.NEXT_GUIDE), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true).guideNavActions)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)
        assertEquals(listOf(GuideNavAction.OPEN_TOC), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = true).guideNavActions)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = false)

        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val closeRes = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = true)
        assertEquals(listOf(HotkeyAction.GUIDE), closeRes.triggeredHotkeys)
        router.onGuideOverlayExited()

        // While Select and B are still physically held at dismiss, zero gameplay bits leak
        assertEquals(0, router.gameplayInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        assertEquals(0, router.consumePendingPulseMask())
        assertTrue(router.canResume(cartLoaded = true, activityResumed = true, drawerOpen = false))
    }

    private fun minimalPng(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(width); putInt(height); put(8); put(2); put(0); put(0); put(0)
        }.array()
        writeChunk(out, "IHDR", ihdr)
        val raw = ByteArray(height * (1 + width * 3))
        val deflater = Deflater().apply { setInput(raw); finish() }
        val idat = ByteArrayOutputStream()
        val buf = ByteArray(512)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) idat.write(buf, 0, n)
        }
        deflater.end()
        writeChunk(out, "IDAT", idat.toByteArray())
        writeChunk(out, "tEXt", ByteArray(140) { 'X'.code.toByte() })
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val tb = type.toByteArray(Charsets.ISO_8859_1)
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array())
        out.write(tb)
        out.write(data)
        val crc = CRC32().apply { update(tb); update(data) }
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc.value.toInt()).array())
    }
}

package com.recompboy

import com.recompboy.guide.GuideFormat
import com.recompboy.storage.AttachedGuide
import com.recompboy.storage.CartGuideLibrary
import com.recompboy.storage.GuideLibraryStore
import com.recompboy.storage.GuidePosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideLibraryStoreTest {

    private fun sampleGuide(id: String, title: String, format: GuideFormat = GuideFormat.TXT): AttachedGuide =
        AttachedGuide(
            id = id,
            title = title,
            format = format,
            fileName = "$id.${format.extension}",
            sourceName = "$title.${format.extension}",
            sizeBytes = 12_345L,
            sha256 = id.padEnd(64, 'a').take(64),
            addedAtMs = 1_700_000_000_000L
        )

    @Test
    fun multiGuideAttachRenameReorderPositionAndRemoveRoundTrip() {
        var lib = CartGuideLibrary()
        assertEquals("No guides attached", GuideLibraryStore.formatHubSummary(lib))
        assertNull(lib.resolveActiveGuide())

        val g1 = sampleGuide("g_1", "Main Walkthrough", GuideFormat.TXT)
        val g2 = sampleGuide("g_2", "Route Maps", GuideFormat.HTML)
        val g3 = sampleGuide("g_3", "Beacon Log", GuideFormat.TXT)

        lib = GuideLibraryStore.addGuide(lib, g1).getOrThrow()
        assertEquals("g_1", lib.lastGuideId)
        assertEquals("Main Walkthrough • TXT", GuideLibraryStore.formatHubSummary(lib))

        lib = GuideLibraryStore.addGuide(lib, g2).getOrThrow()
        lib = GuideLibraryStore.addGuide(lib, g3).getOrThrow()
        assertEquals(listOf("g_1", "g_2", "g_3"), lib.guides.map { it.id })

        // Independent per-guide positions
        lib = GuideLibraryStore.updatePosition(lib, "g_1", GuidePosition(blockIndex = 42, offsetPx = -18, percentTenths = 450, updatedAtMs = 100L))
        lib = GuideLibraryStore.updatePosition(lib, "g_2", GuidePosition(blockIndex = 12, offsetPx = -5, percentTenths = 300, updatedAtMs = 200L))
        assertEquals("g_2", lib.lastGuideId)
        assertEquals(42, lib.findById("g_1")!!.position.blockIndex)
        assertEquals(12, lib.findById("g_2")!!.position.blockIndex)
        assertEquals("3 guides • Route Maps (30%)", GuideLibraryStore.formatHubSummary(lib))

        // Rename & reorder
        lib = GuideLibraryStore.renameGuide(lib, "g_2", "  Night Shift Route Maps\n ")
        assertEquals("Night Shift Route Maps", lib.findById("g_2")!!.title)
        lib = GuideLibraryStore.moveGuide(lib, "g_3", -2)
        assertEquals(listOf("g_3", "g_1", "g_2"), lib.guides.map { it.id })

        // JSON round-trip preserves exact order, titles, sha256, and positions
        val json = GuideLibraryStore.toJsonString(lib)
        val restored = GuideLibraryStore.fromJsonString(json)
        assertEquals(lib, restored)

        // Reset position does not change active guide
        val reset = GuideLibraryStore.resetPosition(restored, "g_1")
        assertEquals(0, reset.findById("g_1")!!.position.blockIndex)
        assertEquals("g_2", reset.lastGuideId)

        // Removing active guide falls back cleanly to first remaining guide
        val afterRemove = GuideLibraryStore.removeGuide(reset, "g_2")
        assertEquals(listOf("g_3", "g_1"), afterRemove.guides.map { it.id })
        assertEquals("g_3", afterRemove.lastGuideId)
    }

    @Test
    fun enforcesMaxGuidesCapAndRecoversFromCorruptJson() {
        var lib = CartGuideLibrary()
        for (i in 1..GuideLibraryStore.MAX_GUIDES_PER_CART) {
            lib = GuideLibraryStore.addGuide(lib, sampleGuide("g_$i", "Guide $i")).getOrThrow()
        }
        val overflow = GuideLibraryStore.addGuide(lib, sampleGuide("g_extra", "Too Many"))
        assertTrue(overflow.isFailure)

        assertEquals(CartGuideLibrary(), GuideLibraryStore.fromJsonString(null))
        assertEquals(CartGuideLibrary(), GuideLibraryStore.fromJsonString(""))
        assertEquals(CartGuideLibrary(), GuideLibraryStore.fromJsonString("{corrupt"))
        assertEquals(CartGuideLibrary(), GuideLibraryStore.fromJsonString("""{"guides":"nope"}"""))
    }
}

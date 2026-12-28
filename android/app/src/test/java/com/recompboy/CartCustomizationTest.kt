package com.recompboy

import com.recompboy.storage.ArtworkChange
import com.recompboy.storage.ArtworkFitMode
import com.recompboy.storage.CartCustomization
import com.recompboy.storage.CartCustomizationFields
import com.recompboy.storage.RecoverableFileOps
import com.recompboy.storage.RomHeaderInspector
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CartCustomizationTest {

    private class MemoryFileOps(var failWrites: Boolean = false) : RecoverableFileOps {
        val files = linkedMapOf<String, ByteArray>()

        override fun exists(name: String): Boolean = files.containsKey(name)
        override fun read(name: String): ByteArray? = files[name]?.copyOf()
        override fun write(name: String, data: ByteArray): Boolean {
            if (failWrites) return false
            files[name] = data.copyOf()
            return true
        }
        override fun rename(fromName: String, toName: String): Boolean {
            val data = files.remove(fromName) ?: return false
            files[toName] = data
            return true
        }
        override fun delete(name: String): Boolean {
            files.remove(name)
            return true
        }
    }

    @Test
    fun firstInstall_defaultAndCustomTitleWithArtwork() {
        val ops1 = MemoryFileOps()
        val f1 = CartCustomization.applyCustomization(
            ops = ops1,
            existing = null,
            romHeaderTitle = "TETRIS",
            customTitle = null,
            artworkChange = ArtworkChange.Keep,
            nowMs = 100L
        )
        assertEquals("TETRIS", f1.title)
        assertEquals("TETRIS", f1.romTitle)
        assertEquals("", f1.artworkFile)
        assertEquals(ArtworkFitMode.CROP, f1.artworkFitMode)
        assertEquals(0L, f1.artworkUpdatedAt)

        val ops2 = MemoryFileOps()
        val png = byteArrayOf(1, 2, 3, 4)
        val f2 = CartCustomization.applyCustomization(
            ops = ops2,
            existing = null,
            romHeaderTitle = "TETRIS",
            customTitle = "  Tetris DX  ",
            artworkChange = ArtworkChange.Replace(png, ArtworkFitMode.FIT),
            nowMs = 200L
        )
        assertEquals("Tetris DX", f2.title)
        assertEquals("TETRIS", f2.romTitle)
        assertEquals(CartCustomization.ARTWORK_FILE_NAME, f2.artworkFile)
        assertEquals(ArtworkFitMode.FIT, f2.artworkFitMode)
        assertEquals(200L, f2.artworkUpdatedAt)
        assertArrayEquals(png, ops2.files[CartCustomization.ARTWORK_FILE_NAME])
    }

    @Test
    fun recompile_keepUpdateFitReplaceAndClear() {
        val ops = MemoryFileOps()
        val png1 = byteArrayOf(10, 20, 30)
        val initial = CartCustomization.applyCustomization(
            ops = ops,
            existing = null,
            romHeaderTitle = "ZELDA",
            customTitle = "Link's Awakening",
            artworkChange = ArtworkChange.Replace(png1, ArtworkFitMode.CROP),
            nowMs = 1000L
        )

        // Keep preserves title, artwork, fit mode, timestamp
        val kept = CartCustomization.applyCustomization(
            ops = ops,
            existing = initial,
            romHeaderTitle = "ZELDA",
            customTitle = null,
            artworkChange = ArtworkChange.Keep,
            nowMs = 2000L
        )
        assertEquals("Link's Awakening", kept.title)
        assertEquals(CartCustomization.ARTWORK_FILE_NAME, kept.artworkFile)
        assertEquals(ArtworkFitMode.CROP, kept.artworkFitMode)
        assertEquals(1000L, kept.artworkUpdatedAt)

        // UpdateFitOnly updates fit mode and timestamp while keeping file
        val refit = CartCustomization.applyCustomization(
            ops = ops,
            existing = kept,
            romHeaderTitle = "ZELDA",
            customTitle = null,
            artworkChange = ArtworkChange.UpdateFitOnly(ArtworkFitMode.FIT),
            nowMs = 3000L
        )
        assertEquals(CartCustomization.ARTWORK_FILE_NAME, refit.artworkFile)
        assertEquals(ArtworkFitMode.FIT, refit.artworkFitMode)
        assertEquals(3000L, refit.artworkUpdatedAt)

        // Replace swaps bytes
        val png2 = byteArrayOf(99, 98, 97, 96)
        val replaced = CartCustomization.applyCustomization(
            ops = ops,
            existing = refit,
            romHeaderTitle = "ZELDA",
            customTitle = "Zelda DX",
            artworkChange = ArtworkChange.Replace(png2, ArtworkFitMode.CROP),
            nowMs = 4000L
        )
        assertEquals("Zelda DX", replaced.title)
        assertArrayEquals(png2, ops.files[CartCustomization.ARTWORK_FILE_NAME])
        assertEquals(4000L, replaced.artworkUpdatedAt)

        // Clear removes file and resets fields
        val cleared = CartCustomization.applyCustomization(
            ops = ops,
            existing = replaced,
            romHeaderTitle = "ZELDA",
            customTitle = null,
            artworkChange = ArtworkChange.Clear,
            nowMs = 5000L
        )
        assertEquals("", cleared.artworkFile)
        assertEquals(ArtworkFitMode.CROP, cleared.artworkFitMode)
        assertEquals(5000L, cleared.artworkUpdatedAt)
        assertFalse(ops.exists(CartCustomization.ARTWORK_FILE_NAME))
    }

    @Test
    fun missingArtworkFile_clearsArtworkFieldOnKeepAndUpdateFit() {
        val ops = MemoryFileOps()
        val stale = CartCustomizationFields(
            title = "My Cart",
            romTitle = "CART",
            artworkFile = CartCustomization.ARTWORK_FILE_NAME,
            artworkFitMode = ArtworkFitMode.FIT,
            artworkUpdatedAt = 500L
        )
        val kept = CartCustomization.applyCustomization(
            ops = ops,
            existing = stale,
            romHeaderTitle = "CART",
            customTitle = null,
            artworkChange = ArtworkChange.Keep,
            nowMs = 600L
        )
        assertEquals("", kept.artworkFile)

        val refit = CartCustomization.applyCustomization(
            ops = ops,
            existing = stale,
            romHeaderTitle = "CART",
            customTitle = null,
            artworkChange = ArtworkChange.UpdateFitOnly(ArtworkFitMode.CROP),
            nowMs = 700L
        )
        assertEquals("", refit.artworkFile)
        assertEquals(ArtworkFitMode.CROP, refit.artworkFitMode)
    }

    @Test
    fun replaceFailure_throwsAndPreservesPreviousArtwork() {
        val ops = MemoryFileOps()
        val original = byteArrayOf(1, 2, 3)
        ops.write(CartCustomization.ARTWORK_FILE_NAME, original)
        ops.failWrites = true

        try {
            CartCustomization.applyCustomization(
                ops = ops,
                existing = null,
                romHeaderTitle = "TEST",
                customTitle = null,
                artworkChange = ArtworkChange.Replace(byteArrayOf(4, 5, 6), ArtworkFitMode.FIT),
                nowMs = 100L
            )
            fail("Expected IllegalStateException when artwork write fails")
        } catch (_: IllegalStateException) {
            assertArrayEquals(original, ops.files[CartCustomization.ARTWORK_FILE_NAME])
        }
    }

    @Test
    fun formatPatchedTitle_isIdempotentAndClamped() {
        assertEquals("Pokemon Red (Patched)", CartCustomization.formatPatchedTitle("Pokemon Red"))
        assertEquals("Pokemon Red (Patched)", CartCustomization.formatPatchedTitle("Pokemon Red (Patched)"))
        assertEquals("Pokemon Red (patched)", CartCustomization.formatPatchedTitle("Pokemon Red (patched)"))

        val longTitle = "X".repeat(80)
        val patched = CartCustomization.formatPatchedTitle(longTitle)
        assertEquals(RomHeaderInspector.MAX_TITLE_LENGTH, patched.length)
        assertTrue(patched.endsWith(" (Patched)"))
    }

    @Test
    fun copyArtwork_copiesAcrossOpsAndHandlesMissing() {
        val src = MemoryFileOps()
        val dst = MemoryFileOps()
        assertFalse(CartCustomization.copyArtwork(src, dst, CartCustomization.ARTWORK_FILE_NAME))

        val png = byteArrayOf(7, 8, 9)
        src.write(CartCustomization.ARTWORK_FILE_NAME, png)
        assertTrue(CartCustomization.copyArtwork(src, dst, CartCustomization.ARTWORK_FILE_NAME))
        assertArrayEquals(png, dst.files[CartCustomization.ARTWORK_FILE_NAME])
    }
}

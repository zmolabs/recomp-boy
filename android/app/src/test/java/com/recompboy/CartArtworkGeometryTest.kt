package com.recompboy

import com.recompboy.storage.ArtworkFitMode
import com.recompboy.storage.CartArtworkGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CartArtworkGeometryTest {

    @Test
    fun artworkFitMode_fromKeyDefaultsAndIgnoresCase() {
        assertEquals(ArtworkFitMode.CROP, ArtworkFitMode.fromKey("crop"))
        assertEquals(ArtworkFitMode.CROP, ArtworkFitMode.fromKey(" CROP "))
        assertEquals(ArtworkFitMode.FIT, ArtworkFitMode.fromKey("fit"))
        assertEquals(ArtworkFitMode.FIT, ArtworkFitMode.fromKey("FiT"))
        assertEquals(ArtworkFitMode.CROP, ArtworkFitMode.fromKey(null))
        assertEquals(ArtworkFitMode.CROP, ArtworkFitMode.fromKey("unknown"))
    }

    @Test
    fun computeSampleSize_powersOfTwoAndGuards() {
        assertEquals(1, CartArtworkGeometry.computeSampleSize(0, 0))
        assertEquals(1, CartArtworkGeometry.computeSampleSize(-10, 500))
        assertEquals(1, CartArtworkGeometry.computeSampleSize(128, 128))
        assertEquals(1, CartArtworkGeometry.computeSampleSize(512, 512))
        assertEquals(2, CartArtworkGeometry.computeSampleSize(1024, 1024))
        assertEquals(4, CartArtworkGeometry.computeSampleSize(4000, 3000))
        assertEquals(8, CartArtworkGeometry.computeSampleSize(8000, 600))
    }

    @Test
    fun computeScaledDimensions_preservesAspectWithoutUpscaling() {
        assertEquals(128 to 128, CartArtworkGeometry.computeScaledDimensions(128, 128))
        assertEquals(512 to 256, CartArtworkGeometry.computeScaledDimensions(512, 256))
        assertEquals(512 to 384, CartArtworkGeometry.computeScaledDimensions(4000, 3000))
        assertEquals(384 to 512, CartArtworkGeometry.computeScaledDimensions(3000, 4000))
        assertEquals(512 to 1, CartArtworkGeometry.computeScaledDimensions(10000, 1))
    }

    @Test
    fun computeLabelDrawRects_cropFillsDestinationAndCentersSource() {
        val l = CartArtworkGeometry.LABEL_LEFT
        val t = CartArtworkGeometry.LABEL_TOP
        val r = CartArtworkGeometry.LABEL_RIGHT
        val b = CartArtworkGeometry.LABEL_BOTTOM
        val dstAspect = (r - l) / (b - t)

        // Exact window aspect (72:43)
        val exact = CartArtworkGeometry.computeLabelDrawRects(720, 430, l, t, r, b, ArtworkFitMode.CROP)
        assertEquals(0, exact.srcRect.left)
        assertEquals(0, exact.srcRect.top)
        assertEquals(720, exact.srcRect.right)
        assertEquals(430, exact.srcRect.bottom)
        assertEquals(l, exact.dstRect.left, 0.001f)
        assertEquals(r, exact.dstRect.right, 0.001f)

        // Landscape 16:9 (wider than 72:43 -> crops sides)
        val wide = CartArtworkGeometry.computeLabelDrawRects(1600, 900, l, t, r, b, ArtworkFitMode.CROP)
        assertEquals(0, wide.srcRect.top)
        assertEquals(900, wide.srcRect.bottom)
        assertTrue(wide.srcRect.left > 0)
        assertEquals(dstAspect, wide.srcRect.width.toFloat() / wide.srcRect.height, 0.02f)

        // Portrait 2:3 (taller than 72:43 -> crops top/bottom)
        val tall = CartArtworkGeometry.computeLabelDrawRects(200, 300, l, t, r, b, ArtworkFitMode.CROP)
        assertEquals(0, tall.srcRect.left)
        assertEquals(200, tall.srcRect.right)
        assertTrue(tall.srcRect.top > 0)
        assertEquals(dstAspect, tall.srcRect.width.toFloat() / tall.srcRect.height, 0.02f)

        // Square 1:1
        val sq = CartArtworkGeometry.computeLabelDrawRects(512, 512, l, t, r, b, ArtworkFitMode.CROP)
        assertEquals(0, sq.srcRect.left)
        assertEquals(512, sq.srcRect.right)
        assertEquals(dstAspect, sq.srcRect.width.toFloat() / sq.srcRect.height, 0.02f)
    }

    @Test
    fun computeLabelDrawRects_fitShowsEntireSourceInsideWindow() {
        val l = CartArtworkGeometry.LABEL_LEFT
        val t = CartArtworkGeometry.LABEL_TOP
        val r = CartArtworkGeometry.LABEL_RIGHT
        val b = CartArtworkGeometry.LABEL_BOTTOM

        // Square 1:1 -> pillarboxed horizontally
        val sq = CartArtworkGeometry.computeLabelDrawRects(512, 512, l, t, r, b, ArtworkFitMode.FIT)
        assertEquals(0, sq.srcRect.left)
        assertEquals(0, sq.srcRect.top)
        assertEquals(512, sq.srcRect.right)
        assertEquals(512, sq.srcRect.bottom)
        assertEquals(t, sq.dstRect.top, 0.001f)
        assertEquals(b, sq.dstRect.bottom, 0.001f)
        assertEquals(sq.dstRect.width, sq.dstRect.height, 0.01f)
        assertTrue(sq.dstRect.left > l && sq.dstRect.right < r)

        // Wide 2:1 -> letterboxed vertically
        val wide = CartArtworkGeometry.computeLabelDrawRects(1000, 500, l, t, r, b, ArtworkFitMode.FIT)
        assertEquals(l, wide.dstRect.left, 0.001f)
        assertEquals(r, wide.dstRect.right, 0.001f)
        assertTrue(wide.dstRect.top > t && wide.dstRect.bottom < b)
        assertEquals(2f, wide.dstRect.width / wide.dstRect.height, 0.01f)

        // Portrait 2:3 -> pillarboxed horizontally
        val tall = CartArtworkGeometry.computeLabelDrawRects(200, 300, l, t, r, b, ArtworkFitMode.FIT)
        assertEquals(t, tall.dstRect.top, 0.001f)
        assertEquals(b, tall.dstRect.bottom, 0.001f)
        assertEquals(2f / 3f, tall.dstRect.width / tall.dstRect.height, 0.01f)

        // Exact window 72:43
        val exact = CartArtworkGeometry.computeLabelDrawRects(72, 43, l, t, r, b, ArtworkFitMode.FIT)
        assertEquals(l, exact.dstRect.left, 0.001f)
        assertEquals(t, exact.dstRect.top, 0.001f)
        assertEquals(r, exact.dstRect.right, 0.001f)
        assertEquals(b, exact.dstRect.bottom, 0.001f)
    }
}

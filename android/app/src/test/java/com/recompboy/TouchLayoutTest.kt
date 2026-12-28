package com.recompboy

import com.recompboy.nativebridge.NativeEngine
import com.recompboy.ui.dpadMask
import com.recompboy.ui.portraitControls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchLayoutTest {
    @Test
    fun phoneControlsFitBelowTheImageAndClearTheBottomEdge() {
        for (height in listOf(1920, 2340)) {
            val layout = requireNotNull(portraitControls(1080, height, 103, 0, 3f))
            assertEquals(972, layout.gameHeight)
            assertEquals(144, layout.rowHeight)
            assertTrue(103 + layout.gameHeight < layout.hudTop)
            val radius = layout.unit * .155f
            assertTrue(layout.hudTop + layout.rowHeight < layout.padY - radius)
            assertTrue(layout.padY + radius < layout.pillY)
            assertTrue(layout.pillY + layout.rowHeight <= height - 36)
            assertTrue(layout.padY < height - 325)
        }
    }

    @Test
    fun shorterPortraitReservesControlSpaceAndRespectsBothCutouts() {
        val layout = requireNotNull(portraitControls(1080, 1600, 90, 60, 3f))
        assertTrue(layout.gameHeight in 1 until 972)
        assertTrue(layout.gameHeight + 90 <= layout.hudTop)
        assertTrue(layout.pillY + layout.rowHeight <= 1600 - 60)
    }

    @Test
    fun landscapeAndSquareKeepTheExistingOverlay() {
        assertNull(portraitControls(2340, 1080, 0, 0, 3f))
        assertNull(portraitControls(720, 720, 0, 0, 2f))
    }

    @Test
    fun driftOnEachArmStaysCardinalAndCornersStillCombine() {
        for ((x, horizontal) in listOf(-1 to NativeEngine.INPUT_LEFT, 1 to NativeEngine.INPUT_RIGHT)) {
            for ((y, vertical) in listOf(-1 to NativeEngine.INPUT_UP, 1 to NativeEngine.INPUT_DOWN)) {
                assertEquals(horizontal, dpadMask(x * 80f, y * 42f, 100f))
                assertEquals(vertical, dpadMask(x * 42f, y * 80f, 100f))
                assertEquals(horizontal or vertical, dpadMask(x * 70f, y * 60f, 100f))
            }
        }
    }

    @Test
    fun centerAndOutsideAreNeutral() {
        assertEquals(0, dpadMask(0f, 0f, 100f))
        assertEquals(0, dpadMask(20f, -20f, 100f))
        assertEquals(0, dpadMask(-146f, 0f, 100f))
        assertEquals(NativeEngine.INPUT_UP, dpadMask(0f, -140f, 100f))
    }
}

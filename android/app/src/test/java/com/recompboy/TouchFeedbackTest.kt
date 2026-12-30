package com.recompboy

import android.view.HapticFeedbackConstants
import com.recompboy.ui.TouchFeedback
import com.recompboy.ui.touchHapticEffect
import org.junit.Assert.assertEquals
import org.junit.Test

class TouchFeedbackTest {
    private var ticks = 0
    private val feedback = TouchFeedback { ticks++; false }

    @Test fun galaxyA15UsesItsSupportedSystemPulse() {
        assertEquals(HapticFeedbackConstants.LONG_PRESS, touchHapticEffect("samsung", "a15x"))
    }

    @Test fun otherDevicesKeepVirtualKeyFeedback() {
        assertEquals(HapticFeedbackConstants.VIRTUAL_KEY, touchHapticEffect("samsung", "other"))
        assertEquals(HapticFeedbackConstants.VIRTUAL_KEY, touchHapticEffect("other", "a15x"))
    }

    @Test fun simultaneousBitsAndMovementTickOncePerAcquisition() {
        feedback.update(3, down = true)
        feedback.update(3)
        feedback.update(1)
        assertEquals(1, ticks)
        feedback.update(5)
        feedback.update(2)
        assertEquals(3, ticks)
    }

    @Test fun releaseAndStaleEventsStayQuietUntilFreshDown() {
        feedback.update(1, down = true)
        feedback.update(2, releasing = true)
        feedback.cancel()
        feedback.update(4)
        assertEquals(0, feedback.mask)
        assertEquals(1, ticks)
        feedback.update(1, down = true)
        assertEquals(2, ticks)
    }

    @Test fun disabledTracksHeldInputWithoutReplayingIt() {
        feedback.enabled = false
        feedback.update(1, down = true)
        feedback.shortcut(true)
        feedback.enabled = true
        feedback.update(1)
        assertEquals(0, ticks)
        feedback.update(0)
        feedback.update(1)
        assertEquals(1, ticks)
    }

    @Test fun onlyTouchClicksTickAndUnavailableFeedbackIsNotRetried() {
        feedback.shortcut(false)
        feedback.shortcut(true)
        feedback.shortcut(true)
        assertEquals(2, ticks)
    }
}

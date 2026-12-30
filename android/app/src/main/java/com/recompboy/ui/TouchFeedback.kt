package com.recompboy.ui

import android.view.HapticFeedbackConstants

// The Galaxy A15 5G reports VIRTUAL_KEY as unsupported. Its LONG_PRESS effect
// plays one 45 ms pulse immediately and still respects Android touch settings.
internal fun touchHapticEffect(manufacturer: String, device: String): Int =
    if (manufacturer.equals("samsung", ignoreCase = true) && device == "a15x") {
        HapticFeedbackConstants.LONG_PRESS
    } else {
        HapticFeedbackConstants.VIRTUAL_KEY
    }

/** Only a fresh down can start a stream after a modal or geometry change. */
internal class TouchFeedback(private val tick: () -> Boolean) {
    var enabled = true
    var mask = 0
        private set
    private var tracking = false

    fun update(next: Int, down: Boolean = false, releasing: Boolean = false) {
        if (down) tracking = true
        if (!tracking) return
        val added = next and mask.inv()
        mask = next
        if (enabled && !releasing && added != 0) tick()
    }

    fun cancel() {
        tracking = false
        mask = 0
    }

    fun shortcut(fromTouch: Boolean) {
        if (enabled && fromTouch) tick()
    }
}

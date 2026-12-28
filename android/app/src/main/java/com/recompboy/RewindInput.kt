package com.recompboy

/**
 * Pure Kotlin controller input helper for the rewind filmstrip overlay.
 *
 * Tracks combined L2 trigger state (digital key + max of left trigger / brake
 * axes), horizontal navigation state (D-pad keys/hat preferred over left stick),
 * confirm/cancel press deduplication, and gameplay input suppression so held
 * overlay controls never leak back into gameplay before release.
 */
class RewindInput {

    companion object {
        const val PRESS_THRESHOLD = 0.6f
        const val RELEASE_THRESHOLD = 0.3f

        private fun sanitizeAxis(value: Float): Float =
            if (value.isNaN() || value.isInfinite()) 0f else value

        private fun updateAxisDirection(current: Int, rawValue: Float): Int {
            val value = sanitizeAxis(rawValue)
            return when {
                value >= PRESS_THRESHOLD -> 1
                value <= -PRESS_THRESHOLD -> -1
                current == 1 && value > RELEASE_THRESHOLD -> 1
                current == -1 && value < -RELEASE_THRESHOLD -> -1
                else -> 0
            }
        }
    }

    var overlayActive: Boolean = false
        private set

    private var l2KeyDown = false
    private var lTriggerValue = 0f
    private var brakeValue = 0f
    private var l2AnalogPressed = false
    private var l2Pressed = false

    private var dpadLeftKeyDown = false
    private var dpadRightKeyDown = false
    private var hatDirection = 0
    private var stickDirection = 0
    private var activeDirection = 0

    private val confirmKeysDown = mutableSetOf<Int>()
    private val cancelKeysDown = mutableSetOf<Int>()
    private val stepKeysDown = mutableSetOf<Int>()

    private val rawHeldKeys = mutableMapOf<Int, Int>()
    private val suppressedKeys = mutableSetOf<Int>()
    private var rawAxisMask = 0
    private var suppressedAxisMask = 0
    private var rawTouchMask = 0
    private var suppressTouchUntilRelease = false

    val isL2Pressed: Boolean
        get() = l2Pressed

    val currentDirection: Int
        get() = activeDirection

    /** Updates the digital L2 key state. Returns true on a new combined press. */
    fun onL2Key(down: Boolean): Boolean {
        l2KeyDown = down
        return updateCombinedL2()
    }

    /**
     * Updates the analog left trigger and brake axis values.
     * Uses max(lTrigger, brake) with hysteresis thresholds [PRESS_THRESHOLD] and
     * [RELEASE_THRESHOLD]. Returns true on a new combined press.
     */
    fun onTriggerAxes(lTrigger: Float, brake: Float): Boolean {
        lTriggerValue = sanitizeAxis(lTrigger).coerceAtLeast(0f)
        brakeValue = sanitizeAxis(brake).coerceAtLeast(0f)
        val combined = maxOf(lTriggerValue, brakeValue)
        l2AnalogPressed = when {
            !l2AnalogPressed && combined >= PRESS_THRESHOLD -> true
            l2AnalogPressed && combined <= RELEASE_THRESHOLD -> false
            else -> l2AnalogPressed
        }
        return updateCombinedL2()
    }

    /** Updates D-pad left key state. Returns -1 or +1 on a new direction, else 0. */
    fun onDpadLeftKey(down: Boolean): Int {
        dpadLeftKeyDown = down
        return updateCombinedDirection()
    }

    /** Updates D-pad right key state. Returns -1 or +1 on a new direction, else 0. */
    fun onDpadRightKey(down: Boolean): Int {
        dpadRightKeyDown = down
        return updateCombinedDirection()
    }

    /**
     * Updates hat X and left stick X axis values.
     * Prefers D-pad (keys or hat) over stick. Returns -1 or +1 on a new
     * direction, else 0.
     */
    fun onHorizontalAxes(hatX: Float, stickX: Float): Int {
        hatDirection = updateAxisDirection(hatDirection, hatX)
        stickDirection = updateAxisDirection(stickDirection, stickX)
        return updateCombinedDirection()
    }

    /** Tracks confirm keys and returns true only on a fresh press. */
    fun onConfirmKey(keyCode: Int, down: Boolean): Boolean =
        updateActionKey(confirmKeysDown, keyCode, down)

    /** Tracks cancel keys and returns true only on a fresh press. */
    fun onCancelKey(keyCode: Int, down: Boolean): Boolean =
        updateActionKey(cancelKeysDown, keyCode, down)

    /** Tracks auxiliary step keys (e.g. L1/R1, keyboard A/D) and returns true only on a fresh press. */
    fun onStepKey(keyCode: Int, down: Boolean): Boolean =
        updateActionKey(stepKeysDown, keyCode, down)

    /** Marks the rewind overlay as active, blocking gameplay input. */
    fun onOverlayEntered() {
        overlayActive = true
    }

    /**
     * Marks the rewind overlay as inactive.
     * Requires release of any controls held at exit before forwarding them to
     * gameplay again. Preserves L2 trigger state so a held trigger cannot
     * immediately reopen the overlay.
     */
    fun onOverlayExited() {
        overlayActive = false
        suppressedKeys.addAll(rawHeldKeys.keys)
        suppressedAxisMask = rawAxisMask
        suppressTouchUntilRelease = rawTouchMask != 0
    }

    /** Tracks a gameplay-mapped key press or release across overlay transitions. */
    fun onGameplayKey(keyCode: Int, gameplayBit: Int, down: Boolean) {
        if (gameplayBit == 0) return
        if (down) {
            rawHeldKeys[keyCode] = gameplayBit
        } else {
            rawHeldKeys.remove(keyCode)
            suppressedKeys.remove(keyCode)
        }
    }

    /** Tracks the raw directional axis bitmask across overlay transitions. */
    fun onGameplayAxisMask(mask: Int) {
        rawAxisMask = mask
        suppressedAxisMask = suppressedAxisMask and mask
    }

    /** Tracks the raw touch control bitmask across overlay transitions. */
    fun onTouchMask(mask: Int) {
        rawTouchMask = mask
        if (mask == 0) {
            suppressTouchUntilRelease = false
        }
    }

    /**
     * Computes the effective gameplay input bitmask.
     * Always neutral (0) while the rewind overlay or any drawer is open, and
     * masks out any controls still held from an overlay session.
     */
    fun gameplayInputMask(drawerOpen: Boolean = false): Int {
        if (overlayActive || drawerOpen) return 0
        var keyMask = 0
        for ((code, bit) in rawHeldKeys) {
            if (code !in suppressedKeys) {
                keyMask = keyMask or bit
            }
        }
        val axisMask = rawAxisMask and suppressedAxisMask.inv()
        val touchMask = if (suppressTouchUntilRelease) 0 else rawTouchMask
        return touchMask or keyMask or axisMask
    }

    /** Returns true only when emulation is permitted to resume. */
    fun canResume(
        cartLoaded: Boolean,
        activityResumed: Boolean,
        drawerOpen: Boolean
    ): Boolean = cartLoaded && activityResumed && !drawerOpen && !overlayActive

    /**
     * Clears stale controller state (e.g. on controller disconnect).
     * Leaves [overlayActive] and touch state intact.
     */
    fun resetController() {
        l2KeyDown = false
        lTriggerValue = 0f
        brakeValue = 0f
        l2AnalogPressed = false
        l2Pressed = false

        dpadLeftKeyDown = false
        dpadRightKeyDown = false
        hatDirection = 0
        stickDirection = 0
        activeDirection = 0

        confirmKeysDown.clear()
        cancelKeysDown.clear()
        stepKeysDown.clear()

        rawHeldKeys.clear()
        suppressedKeys.clear()
        rawAxisMask = 0
        suppressedAxisMask = 0
    }

    /**
     * Clears all stale controller and touch state (e.g. on pause or focus loss).
     * Leaves [overlayActive] intact so a paused overlay stays open.
     */
    fun resetAll() {
        resetController()
        rawTouchMask = 0
        suppressTouchUntilRelease = false
    }

    private fun updateCombinedL2(): Boolean {
        val nextPressed = l2KeyDown || l2AnalogPressed
        val toggled = !l2Pressed && nextPressed
        l2Pressed = nextPressed
        return toggled
    }

    private fun updateCombinedDirection(): Int {
        val keyDirection = when {
            dpadLeftKeyDown && !dpadRightKeyDown -> -1
            dpadRightKeyDown && !dpadLeftKeyDown -> 1
            else -> 0
        }
        val dpadDirection = when {
            dpadLeftKeyDown || dpadRightKeyDown -> keyDirection
            else -> hatDirection
        }
        val nextDirection = if (dpadDirection != 0) dpadDirection else stickDirection
        val previous = activeDirection
        activeDirection = nextDirection
        return if (nextDirection != 0 && nextDirection != previous) nextDirection else 0
    }

    private fun updateActionKey(heldSet: MutableSet<Int>, keyCode: Int, down: Boolean): Boolean =
        if (down) heldSet.add(keyCode) else {
            heldSet.remove(keyCode)
            false
        }
}

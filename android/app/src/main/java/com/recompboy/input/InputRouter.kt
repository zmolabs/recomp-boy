package com.recompboy.input

enum class GuideNavAction {
    SCROLL_UP,
    SCROLL_DOWN,
    PAGE_UP,
    PAGE_DOWN,
    PAN_LEFT,
    PAN_RIGHT,
    PREV_GUIDE,
    NEXT_GUIDE,
    OPEN_TOC,
    OPEN_TOOLS,
    ACTIVATE,
    DISMISS
}

data class RouterEventResult(
    val triggeredHotkeys: List<HotkeyAction> = emptyList(),
    val rewindStep: Int = 0,
    val rewindConfirm: Boolean = false,
    val rewindCancel: Boolean = false,
    val consumed: Boolean = false,
    /**
     * True when a discrete toggle action flipped the latched fast-forward state
     * (TOGGLE-mode direct trigger or TOGGLE-mode unbound Space fallback).
     */
    val fastForwardToggled: Boolean = false,
    val guideNavActions: List<GuideNavAction> = emptyList()
)

/**
 * Pure Kotlin controller and keyboard input router supporting custom action
 * bindings (A, B, Turbo A, Turbo B), unified digital/analog L2 & R2 triggers,
 * Hotkey Enable + combination hotkeys with shared-key tap pulse support, and
 * full rewind overlay isolation & release gating.
 */
class InputRouter(initialProfile: InputProfile = InputProfile.DEFAULT) {

    companion object {
        // Active-HIGH joypad bitmask (matches NativeEngine.INPUT_* / recomp_gbrt_bridge.h)
        const val BIT_RIGHT = 1 shl 0
        const val BIT_LEFT = 1 shl 1
        const val BIT_UP = 1 shl 2
        const val BIT_DOWN = 1 shl 3
        const val BIT_A = 1 shl 4
        const val BIT_B = 1 shl 5
        const val BIT_SELECT = 1 shl 6
        const val BIT_START = 1 shl 7

        const val TRIGGER_PRESS_THRESHOLD = 0.6f
        const val TRIGGER_RELEASE_THRESHOLD = 0.3f
        const val AXIS_NAV_PRESS_THRESHOLD = 0.6f
        const val AXIS_NAV_RELEASE_THRESHOLD = 0.3f
        const val GAMEPLAY_STICK_DEADZONE = 0.35f
        const val GAMEPLAY_HAT_DEADZONE = 0.5f

        private fun sanitizeAxis(value: Float): Float =
            if (value.isNaN() || value.isInfinite()) 0f else value

        private fun updateAxisDirection(current: Int, rawValue: Float): Int {
            val value = sanitizeAxis(rawValue)
            return when {
                value >= AXIS_NAV_PRESS_THRESHOLD -> 1
                value <= -AXIS_NAV_PRESS_THRESHOLD -> -1
                current == 1 && value > AXIS_NAV_RELEASE_THRESHOLD -> 1
                current == -1 && value < -AXIS_NAV_RELEASE_THRESHOLD -> -1
                else -> 0
            }
        }
    }

    var profile: InputProfile = initialProfile
        private set

    var overlayActive: Boolean = false
        private set

    var guideOverlayActive: Boolean = false
        private set

    private val anyOverlayActive: Boolean
        get() = overlayActive || guideOverlayActive

    private val heldDigitalKeys = mutableSetOf<Int>()
    private val heldTriggers = mutableSetOf<InputTrigger>()
    private val suppressedTriggers = mutableSetOf<InputTrigger>()

    // Unified L2 / R2 digital + analog trigger tracking
    private var l2KeyDown = false
    private var l2AnalogPressed = false
    private var l2Pressed = false

    private var r2KeyDown = false
    private var r2AnalogPressed = false
    private var r2Pressed = false

    // Hotkey Enable modifier state
    private var hotkeyEnableDown = false
    private var hotkeyEnableConsumed = false
    private var pendingPulseMask = 0

    // Fast-forward Hold / Toggle state
    private var fastForwardDirectHeld = false
    private var fastForwardKeyHeld = false
    private var fastForwardToggled = false

    // Rewind & guide overlay navigation & deduplication state
    private var dpadLeftKeyDown = false
    private var dpadRightKeyDown = false
    private var hatDirection = 0
    private var stickDirection = 0
    private var activeDirection = 0
    private var hatYDirection = 0
    private var stickYDirection = 0
    private var activeYDirection = 0
    private val confirmKeysDown = mutableSetOf<Int>()
    private val cancelKeysDown = mutableSetOf<Int>()
    private val stepKeysDown = mutableSetOf<Int>()
    private val guideActionKeysDown = mutableSetOf<Int>()

    // Directional axis and touch state
    private var rawAxisMask = 0
    private var suppressedAxisMask = 0
    private var rawTouchMask = 0
    private var suppressTouchUntilRelease = false

    val isL2Pressed: Boolean get() = l2Pressed
    val isR2Pressed: Boolean get() = r2Pressed
    val isHotkeyEnablePressed: Boolean get() = hotkeyEnableDown
    /** True when the latched fast-forward toggle is currently ON. */
    val isFastForwardToggled: Boolean get() = fastForwardToggled
    val currentRewindDirection: Int get() = activeDirection
    val currentGuideVerticalDirection: Int get() = activeYDirection

    /** True while fast forward should be applied (never during rewind/guide overlay or drawer). */
    fun isFastForwardActive(drawerOpen: Boolean = false): Boolean {
        if (anyOverlayActive || drawerOpen) return false
        return fastForwardDirectHeld || fastForwardKeyHeld || fastForwardToggled
    }

    /** Flips the latched fast-forward toggle and returns the new state; no-op while overlay is open. */
    fun toggleFastForward(): Boolean {
        if (anyOverlayActive) return false
        fastForwardToggled = !fastForwardToggled
        return fastForwardToggled
    }

    /** Forces the latched fast-forward toggle (ignored while overlay is open). */
    fun setFastForwardToggled(enabled: Boolean) {
        fastForwardToggled = enabled && !anyOverlayActive
    }

    /** Clears all fast-forward state (direct hold, Space hold, and latched toggle). */
    fun clearFastForward() {
        fastForwardDirectHeld = false
        fastForwardKeyHeld = false
        fastForwardToggled = false
    }

    /** Updates active bindings and suppresses currently held triggers until released. */
    fun updateProfile(newProfile: InputProfile) {
        val switchedToHold = profile.fastForwardMode != newProfile.fastForwardMode &&
            newProfile.fastForwardMode == FastForwardMode.HOLD
        profile = newProfile
        hotkeyEnableDown = false
        hotkeyEnableConsumed = false
        pendingPulseMask = 0
        fastForwardDirectHeld = false
        fastForwardKeyHeld = false
        if (switchedToHold) {
            fastForwardToggled = false
        }
        suppressedTriggers.addAll(heldTriggers)
    }

    /** Processes a digital key down or key up event. */
    fun onKeyEvent(keyCode: Int, down: Boolean, repeatCount: Int = 0): RouterEventResult {
        // Track rewind overlay navigation / confirm / cancel keys regardless of trigger binding.
        val dpadDelta = when (keyCode) {
            InputTrigger.KEYCODE_DPAD_LEFT -> {
                dpadLeftKeyDown = down
                updateCombinedDirection()
            }
            InputTrigger.KEYCODE_DPAD_RIGHT -> {
                dpadRightKeyDown = down
                updateCombinedDirection()
            }
            else -> 0
        }
        val confirmFresh = when (keyCode) {
            InputTrigger.KEYCODE_BUTTON_A,
            InputTrigger.KEYCODE_ENTER,
            InputTrigger.KEYCODE_DPAD_CENTER -> updateHeldSet(confirmKeysDown, keyCode, down)
            else -> false
        }
        val cancelFresh = when (keyCode) {
            InputTrigger.KEYCODE_BUTTON_B,
            InputTrigger.KEYCODE_BACK -> updateHeldSet(cancelKeysDown, keyCode, down)
            else -> false
        }
        val stepFresh = when (keyCode) {
            InputTrigger.KEYCODE_BUTTON_L1,
            InputTrigger.KEYCODE_BUTTON_R1,
            InputTrigger.KEYCODE_A,
            InputTrigger.KEYCODE_D -> updateHeldSet(stepKeysDown, keyCode, down)
            else -> false
        }
        val guideActionFresh = when (keyCode) {
            InputTrigger.KEYCODE_BUTTON_Y,
            InputTrigger.KEYCODE_BUTTON_X,
            InputTrigger.KEYCODE_BUTTON_START,
            InputTrigger.KEYCODE_MENU -> updateHeldSet(guideActionKeysDown, keyCode, down)
            else -> false
        }

        // Handle unified digital L2/R2 transitions through the combined trigger state.
        val triggeredHotkeys = mutableListOf<HotkeyAction>()
        val prevFfToggled = fastForwardToggled
        var triggerHandled = false
        var freshDigital = false
        var l2Edge = 0
        var r2Edge = 0
        if (keyCode == InputTrigger.KEYCODE_BUTTON_L2) {
            l2KeyDown = down
            l2Edge = updateCombinedL2()
            if (l2Edge != 0) {
                triggerHandled = handleTriggerTransition(
                    InputTrigger.TriggerL2,
                    down = l2Edge > 0,
                    outHotkeys = triggeredHotkeys
                )
            } else {
                triggerHandled = isTriggerKnown(InputTrigger.TriggerL2)
            }
        } else if (keyCode == InputTrigger.KEYCODE_BUTTON_R2) {
            r2KeyDown = down
            r2Edge = updateCombinedR2()
            if (r2Edge != 0) {
                triggerHandled = handleTriggerTransition(
                    InputTrigger.TriggerR2,
                    down = r2Edge > 0,
                    outHotkeys = triggeredHotkeys
                )
            } else {
                triggerHandled = isTriggerKnown(InputTrigger.TriggerR2)
            }
        } else {
            val trigger = InputTrigger.fromKeyCode(keyCode)
            if (trigger != null) {
                if (down) {
                    freshDigital = repeatCount == 0 && heldDigitalKeys.add(keyCode)
                    if (freshDigital) {
                        triggerHandled = handleTriggerTransition(
                            trigger,
                            down = true,
                            outHotkeys = triggeredHotkeys
                        )
                    } else {
                        triggerHandled = isTriggerKnown(trigger) || hotkeyEnableDown
                    }
                } else {
                    val wasHeld = heldDigitalKeys.remove(keyCode)
                    if (wasHeld || trigger in heldTriggers || trigger in suppressedTriggers ||
                        (profile.hotkeyEnable == trigger && hotkeyEnableDown)
                    ) {
                        triggerHandled = handleTriggerTransition(
                            trigger,
                            down = false,
                            outHotkeys = triggeredHotkeys
                        )
                    }
                }
            }
        }
        val didToggleFastForward = fastForwardToggled != prevFfToggled

        if (!down && fastForwardKeyHeld && keyCode == InputTrigger.KEYCODE_SPACE &&
            !isTriggerExplicitlyBound(InputTrigger.Key(InputTrigger.KEYCODE_SPACE))
        ) {
            fastForwardKeyHeld = false
            triggerHandled = true
        }

        if (guideOverlayActive) {
            if (triggeredHotkeys.isNotEmpty()) {
                return RouterEventResult(
                    triggeredHotkeys = triggeredHotkeys,
                    consumed = true
                )
            }
            if (!down) {
                return RouterEventResult(consumed = true)
            }
            val trig = InputTrigger.fromKeyCode(keyCode)
            if (keyCode == InputTrigger.KEYCODE_G && repeatCount == 0 && !hotkeyEnableDown && !isTriggerExplicitlyBound(trig)) {
                return RouterEventResult(
                    triggeredHotkeys = listOf(HotkeyAction.GUIDE),
                    consumed = true
                )
            }
            val nav = mutableListOf<GuideNavAction>()
            when (keyCode) {
                InputTrigger.KEYCODE_DPAD_UP, InputTrigger.KEYCODE_W -> nav.add(GuideNavAction.SCROLL_UP)
                InputTrigger.KEYCODE_DPAD_DOWN, InputTrigger.KEYCODE_S -> nav.add(GuideNavAction.SCROLL_DOWN)
                InputTrigger.KEYCODE_DPAD_LEFT, InputTrigger.KEYCODE_A -> nav.add(GuideNavAction.PAN_LEFT)
                InputTrigger.KEYCODE_DPAD_RIGHT, InputTrigger.KEYCODE_D -> nav.add(GuideNavAction.PAN_RIGHT)
                InputTrigger.KEYCODE_BUTTON_L1 -> nav.add(GuideNavAction.PAGE_UP)
                InputTrigger.KEYCODE_BUTTON_R1 -> nav.add(GuideNavAction.PAGE_DOWN)
                InputTrigger.KEYCODE_BUTTON_L2 -> if (l2Edge > 0 && !hotkeyEnableDown) nav.add(GuideNavAction.PREV_GUIDE)
                InputTrigger.KEYCODE_BUTTON_R2 -> if (r2Edge > 0 && !hotkeyEnableDown) nav.add(GuideNavAction.NEXT_GUIDE)
                InputTrigger.KEYCODE_BUTTON_Y -> if (guideActionFresh && repeatCount == 0 && !hotkeyEnableDown) nav.add(GuideNavAction.OPEN_TOC)
                InputTrigger.KEYCODE_BUTTON_X,
                InputTrigger.KEYCODE_BUTTON_START,
                InputTrigger.KEYCODE_MENU -> if (guideActionFresh && repeatCount == 0 && !hotkeyEnableDown) nav.add(GuideNavAction.OPEN_TOOLS)
                InputTrigger.KEYCODE_BUTTON_A,
                InputTrigger.KEYCODE_ENTER,
                InputTrigger.KEYCODE_DPAD_CENTER -> if (confirmFresh && repeatCount == 0 && !hotkeyEnableDown) nav.add(GuideNavAction.ACTIVATE)
                InputTrigger.KEYCODE_BUTTON_B,
                InputTrigger.KEYCODE_BACK -> if (cancelFresh && repeatCount == 0 && !hotkeyEnableDown) nav.add(GuideNavAction.DISMISS)
            }
            return RouterEventResult(
                guideNavActions = nav,
                consumed = true
            )
        }

        if (overlayActive) {
            // If a hotkey chord fired (e.g., REWIND toggle or OPEN_MENU), report it first.
            if (triggeredHotkeys.isNotEmpty()) {
                return RouterEventResult(
                    triggeredHotkeys = triggeredHotkeys,
                    consumed = true
                )
            }
            if (!down) {
                return RouterEventResult(consumed = true)
            }
            val step = when (keyCode) {
                InputTrigger.KEYCODE_DPAD_LEFT, InputTrigger.KEYCODE_DPAD_RIGHT -> dpadDelta
                InputTrigger.KEYCODE_A -> if (stepFresh && repeatCount == 0) -1 else 0
                InputTrigger.KEYCODE_D -> if (stepFresh && repeatCount == 0) 1 else 0
                InputTrigger.KEYCODE_BUTTON_L1 -> if (stepFresh && repeatCount == 0) -5 else 0
                InputTrigger.KEYCODE_BUTTON_R1 -> if (stepFresh && repeatCount == 0) 5 else 0
                else -> 0
            }
            val confirm = confirmFresh && repeatCount == 0
            val cancel = cancelFresh && repeatCount == 0
            return RouterEventResult(
                rewindStep = step,
                rewindConfirm = confirm,
                rewindCancel = cancel,
                consumed = true
            )
        }

        if (triggeredHotkeys.isNotEmpty()) {
            return RouterEventResult(
                triggeredHotkeys = triggeredHotkeys,
                consumed = true,
                fastForwardToggled = didToggleFastForward
            )
        }

        // Preserve non-conflicting hardware Menu, keyboard R, and Space fast-forward shortcuts.
        if (down && !hotkeyEnableDown) {
            val trig = InputTrigger.fromKeyCode(keyCode)
            if (keyCode == InputTrigger.KEYCODE_SPACE && !isTriggerExplicitlyBound(trig)) {
                var spaceToggled = false
                if (freshDigital) {
                    if (profile.fastForwardMode == FastForwardMode.HOLD) {
                        fastForwardKeyHeld = true
                    } else {
                        fastForwardToggled = !fastForwardToggled
                        spaceToggled = true
                    }
                }
                return RouterEventResult(
                    consumed = true,
                    fastForwardToggled = spaceToggled
                )
            }
            if (repeatCount == 0) {
                if (keyCode == InputTrigger.KEYCODE_MENU && !isTriggerExplicitlyBound(trig)) {
                    return RouterEventResult(
                        triggeredHotkeys = listOf(HotkeyAction.OPEN_MENU),
                        consumed = true
                    )
                }
                if (keyCode == InputTrigger.KEYCODE_R && !isTriggerExplicitlyBound(trig)) {
                    return RouterEventResult(
                        triggeredHotkeys = listOf(HotkeyAction.REWIND),
                        consumed = true
                    )
                }
                if (keyCode == InputTrigger.KEYCODE_G && !isTriggerExplicitlyBound(trig)) {
                    return RouterEventResult(
                        triggeredHotkeys = listOf(HotkeyAction.GUIDE),
                        consumed = true
                    )
                }
            }
        }

        return RouterEventResult(
            consumed = triggerHandled,
            fastForwardToggled = didToggleFastForward
        )
    }

    /** Processes controller joystick, hat, and analog trigger axes. */
    fun onMotionAxes(
        hatX: Float = 0f,
        hatY: Float = 0f,
        stickX: Float = 0f,
        stickY: Float = 0f,
        lTrigger: Float = 0f,
        brake: Float = 0f,
        rTrigger: Float = 0f,
        gas: Float = 0f
    ): RouterEventResult {
        val hx = sanitizeAxis(hatX)
        val hy = sanitizeAxis(hatY)
        val lx = sanitizeAxis(stickX)
        val ly = sanitizeAxis(stickY)

        var axisMask = 0
        if (hx < -GAMEPLAY_HAT_DEADZONE || lx < -GAMEPLAY_STICK_DEADZONE) axisMask = axisMask or BIT_LEFT
        if (hx > GAMEPLAY_HAT_DEADZONE || lx > GAMEPLAY_STICK_DEADZONE) axisMask = axisMask or BIT_RIGHT
        if (hy < -GAMEPLAY_HAT_DEADZONE || ly < -GAMEPLAY_STICK_DEADZONE) axisMask = axisMask or BIT_UP
        if (hy > GAMEPLAY_HAT_DEADZONE || ly > GAMEPLAY_STICK_DEADZONE) axisMask = axisMask or BIT_DOWN
        rawAxisMask = axisMask
        suppressedAxisMask = suppressedAxisMask and axisMask

        val triggeredHotkeys = mutableListOf<HotkeyAction>()
        val prevFfToggled = fastForwardToggled

        val lCombined = maxOf(sanitizeAxis(lTrigger).coerceAtLeast(0f), sanitizeAxis(brake).coerceAtLeast(0f))
        l2AnalogPressed = updateAnalogTrigger(l2AnalogPressed, lCombined)
        val l2Edge = updateCombinedL2()
        if (l2Edge != 0) {
            handleTriggerTransition(InputTrigger.TriggerL2, down = l2Edge > 0, outHotkeys = triggeredHotkeys)
        }

        val rCombined = maxOf(sanitizeAxis(rTrigger).coerceAtLeast(0f), sanitizeAxis(gas).coerceAtLeast(0f))
        r2AnalogPressed = updateAnalogTrigger(r2AnalogPressed, rCombined)
        val r2Edge = updateCombinedR2()
        if (r2Edge != 0) {
            handleTriggerTransition(InputTrigger.TriggerR2, down = r2Edge > 0, outHotkeys = triggeredHotkeys)
        }
        val didToggleFastForward = fastForwardToggled != prevFfToggled

        hatDirection = updateAxisDirection(hatDirection, hx)
        stickDirection = updateAxisDirection(stickDirection, lx)
        val navDelta = updateCombinedDirection()

        hatYDirection = updateAxisDirection(hatYDirection, hy)
        stickYDirection = updateAxisDirection(stickYDirection, ly)
        val navYDelta = updateCombinedVerticalDirection()

        if (triggeredHotkeys.isNotEmpty()) {
            return RouterEventResult(
                triggeredHotkeys = triggeredHotkeys,
                consumed = true,
                fastForwardToggled = didToggleFastForward
            )
        }
        if (guideOverlayActive) {
            val nav = mutableListOf<GuideNavAction>()
            if (navYDelta < 0) nav.add(GuideNavAction.SCROLL_UP)
            if (navYDelta > 0) nav.add(GuideNavAction.SCROLL_DOWN)
            if (navDelta < 0) nav.add(GuideNavAction.PAN_LEFT)
            if (navDelta > 0) nav.add(GuideNavAction.PAN_RIGHT)
            if (l2Edge > 0 && !hotkeyEnableDown) nav.add(GuideNavAction.PREV_GUIDE)
            if (r2Edge > 0 && !hotkeyEnableDown) nav.add(GuideNavAction.NEXT_GUIDE)
            return RouterEventResult(guideNavActions = nav, consumed = true)
        }
        if (overlayActive) {
            return RouterEventResult(rewindStep = navDelta, consumed = true)
        }
        return RouterEventResult(consumed = true, fastForwardToggled = didToggleFastForward)
    }

    /** Tracks the raw touch control bitmask across overlay transitions. */
    fun onTouchMask(mask: Int) {
        rawTouchMask = mask
        if (mask == 0) {
            suppressTouchUntilRelease = false
        }
    }

    /** Marks the rewind overlay as active, blocking gameplay, turbo, and fast-forward input. */
    fun onOverlayEntered() {
        overlayActive = true
        pendingPulseMask = 0
        fastForwardDirectHeld = false
        fastForwardKeyHeld = false
        fastForwardToggled = false
        if (hotkeyEnableDown) {
            hotkeyEnableConsumed = true
        }
    }

    /**
     * Marks the rewind overlay as inactive.
     * Requires release of any controls held at exit before forwarding them to
     * gameplay or turbo again.
     */
    fun onOverlayExited() {
        overlayActive = false
        suppressedTriggers.addAll(heldTriggers)
        if (hotkeyEnableDown) {
            hotkeyEnableConsumed = true
        }
        suppressedAxisMask = rawAxisMask
        suppressTouchUntilRelease = rawTouchMask != 0
    }

    /** Marks the guide overlay as active, blocking gameplay, turbo, and fast-forward input. */
    fun onGuideOverlayEntered() {
        guideOverlayActive = true
        pendingPulseMask = 0
        fastForwardDirectHeld = false
        fastForwardKeyHeld = false
        fastForwardToggled = false
        if (hotkeyEnableDown) {
            hotkeyEnableConsumed = true
        }
    }

    /**
     * Marks the guide overlay as inactive.
     * Requires release of any controls held at exit before forwarding them to
     * gameplay or turbo again.
     */
    fun onGuideOverlayExited() {
        guideOverlayActive = false
        suppressedTriggers.addAll(heldTriggers)
        if (hotkeyEnableDown) {
            hotkeyEnableConsumed = true
        }
        suppressedAxisMask = rawAxisMask
        suppressTouchUntilRelease = rawTouchMask != 0
    }

    /** Computes the effective normal gameplay input bitmask. */
    fun gameplayInputMask(drawerOpen: Boolean = false): Int {
        if (anyOverlayActive || drawerOpen) return 0
        val enable = profile.hotkeyEnable
        var keyMask = 0
        for (trigger in heldTriggers) {
            if (trigger in suppressedTriggers) continue
            if (enable != null && trigger == enable) continue
            keyMask = keyMask or gameplayBitForTrigger(trigger)
        }
        val axisMask = rawAxisMask and suppressedAxisMask.inv()
        val touchMask = if (suppressTouchUntilRelease) 0 else rawTouchMask
        return touchMask or keyMask or axisMask
    }

    /** Computes the effective turbo bitmask (bits to pulse via native TurboInputState). */
    fun turboInputMask(drawerOpen: Boolean = false): Int {
        if (anyOverlayActive || drawerOpen) return 0
        val enable = profile.hotkeyEnable
        var mask = 0
        for (trigger in heldTriggers) {
            if (trigger in suppressedTriggers) continue
            if (enable != null && trigger == enable) continue
            mask = mask or turboBitForTrigger(trigger)
        }
        return mask
    }

    /**
     * Drains any pending one-shot gameplay pulse bitmask (e.g., tapping a shared
     * Hotkey Enable + SELECT key without firing a hotkey).
     */
    fun consumePendingPulseMask(drawerOpen: Boolean = false): Int {
        if (anyOverlayActive || drawerOpen) {
            pendingPulseMask = 0
            return 0
        }
        val out = pendingPulseMask
        pendingPulseMask = 0
        return out
    }

    /** Returns true only when emulation is permitted to resume. */
    fun canResume(
        cartLoaded: Boolean,
        activityResumed: Boolean,
        drawerOpen: Boolean
    ): Boolean = cartLoaded && activityResumed && !drawerOpen && !anyOverlayActive

    /** Clears stale controller state (e.g. on controller disconnect); preserves touch & overlayActive. */
    fun resetController() {
        heldDigitalKeys.clear()
        heldTriggers.clear()
        suppressedTriggers.clear()

        l2KeyDown = false
        l2AnalogPressed = false
        l2Pressed = false
        r2KeyDown = false
        r2AnalogPressed = false
        r2Pressed = false

        hotkeyEnableDown = false
        hotkeyEnableConsumed = false
        pendingPulseMask = 0
        fastForwardDirectHeld = false
        fastForwardKeyHeld = false

        dpadLeftKeyDown = false
        dpadRightKeyDown = false
        hatDirection = 0
        stickDirection = 0
        activeDirection = 0
        hatYDirection = 0
        stickYDirection = 0
        activeYDirection = 0
        confirmKeysDown.clear()
        cancelKeysDown.clear()
        stepKeysDown.clear()
        guideActionKeysDown.clear()

        rawAxisMask = 0
        suppressedAxisMask = 0
    }

    /** Clears all controller and touch state (e.g. on pause, focus loss, or drawer open). */
    fun resetAll() {
        resetController()
        rawTouchMask = 0
        suppressTouchUntilRelease = false
    }

    private fun handleTriggerTransition(
        trigger: InputTrigger,
        down: Boolean,
        outHotkeys: MutableList<HotkeyAction>
    ): Boolean {
        val enable = profile.hotkeyEnable

        if (down) {
            heldTriggers.add(trigger)

            if (enable != null && trigger == enable) {
                hotkeyEnableDown = true
                hotkeyEnableConsumed = anyOverlayActive
                return true
            }

            if (enable != null && hotkeyEnableDown) {
                val matched = matchingHotkeyAction(trigger)
                if (matched != null) {
                    hotkeyEnableConsumed = true
                    suppressedTriggers.add(trigger)
                    val allowedInOverlay = when {
                        overlayActive -> matched == HotkeyAction.REWIND || matched == HotkeyAction.OPEN_MENU
                        guideOverlayActive -> matched == HotkeyAction.GUIDE || matched == HotkeyAction.OPEN_MENU
                        else -> true
                    }
                    if (allowedInOverlay) {
                        outHotkeys.add(matched)
                    }
                    return true
                }
            }

            if (!hotkeyEnableDown && profile.directGuide != null && trigger == profile.directGuide) {
                suppressedTriggers.add(trigger)
                if (!overlayActive) {
                    outHotkeys.add(HotkeyAction.GUIDE)
                }
                return true
            }

            if (!hotkeyEnableDown && profile.directRewind != null && trigger == profile.directRewind) {
                suppressedTriggers.add(trigger)
                if (!guideOverlayActive) {
                    outHotkeys.add(HotkeyAction.REWIND)
                }
                return true
            }

            if (!hotkeyEnableDown && profile.directFastForward != null && trigger == profile.directFastForward) {
                suppressedTriggers.add(trigger)
                if (!anyOverlayActive) {
                    if (profile.fastForwardMode == FastForwardMode.HOLD) {
                        fastForwardDirectHeld = true
                    } else {
                        fastForwardToggled = !fastForwardToggled
                    }
                }
                return true
            }

            return isTriggerKnown(trigger)
        } else {
            val wasHeld = heldTriggers.remove(trigger)
            val wasSuppressed = suppressedTriggers.remove(trigger)

            if (profile.directFastForward != null && trigger == profile.directFastForward) {
                fastForwardDirectHeld = false
            }

            if (enable != null && trigger == enable) {
                val wasEnableDown = hotkeyEnableDown
                val wasConsumed = hotkeyEnableConsumed
                hotkeyEnableDown = false
                hotkeyEnableConsumed = false
                if (wasEnableDown && !wasConsumed && !anyOverlayActive) {
                    val sharedBit = gameplayBitForTrigger(enable)
                    if (sharedBit != 0) {
                        pendingPulseMask = pendingPulseMask or sharedBit
                    }
                }
                return true
            }

            return wasHeld || wasSuppressed || isTriggerKnown(trigger)
        }
    }

    private fun matchingHotkeyAction(trigger: InputTrigger): HotkeyAction? =
        HotkeyAction.entries.firstOrNull { profile.hotkeyBinding(it) == trigger }

    private fun isTriggerExplicitlyBound(trigger: InputTrigger?): Boolean {
        if (trigger == null) return false
        if (trigger == profile.buttonA || trigger == profile.buttonB ||
            trigger == profile.turboA || trigger == profile.turboB ||
            trigger == profile.directRewind || trigger == profile.directFastForward ||
            trigger == profile.directGuide || trigger == profile.hotkeyEnable
        ) {
            return true
        }
        return HotkeyAction.entries.any { profile.hotkeyBinding(it) == trigger }
    }

    private fun isTriggerKnown(trigger: InputTrigger): Boolean =
        gameplayBitForTrigger(trigger) != 0 ||
            turboBitForTrigger(trigger) != 0 ||
            trigger == profile.directRewind ||
            trigger == profile.directFastForward ||
            trigger == profile.directGuide ||
            trigger == profile.hotkeyEnable ||
            matchingHotkeyAction(trigger) != null

    private fun gameplayBitForTrigger(trigger: InputTrigger): Int {
        if (trigger == profile.buttonA) return BIT_A
        if (trigger == profile.buttonB) return BIT_B
        if (trigger == profile.turboA || trigger == profile.turboB ||
            trigger == profile.directRewind || trigger == profile.directFastForward ||
            trigger == profile.directGuide
        ) return 0
        val key = trigger as? InputTrigger.Key ?: return 0
        return when (key.keyCode) {
            InputTrigger.KEYCODE_DPAD_RIGHT, InputTrigger.KEYCODE_D -> BIT_RIGHT
            InputTrigger.KEYCODE_DPAD_LEFT, InputTrigger.KEYCODE_A -> BIT_LEFT
            InputTrigger.KEYCODE_DPAD_UP, InputTrigger.KEYCODE_W -> BIT_UP
            InputTrigger.KEYCODE_DPAD_DOWN, InputTrigger.KEYCODE_S -> BIT_DOWN
            InputTrigger.KEYCODE_BUTTON_SELECT, InputTrigger.KEYCODE_SHIFT_RIGHT -> BIT_SELECT
            InputTrigger.KEYCODE_BUTTON_START, InputTrigger.KEYCODE_ENTER -> BIT_START
            InputTrigger.KEYCODE_Z, InputTrigger.KEYCODE_K -> BIT_A
            InputTrigger.KEYCODE_X, InputTrigger.KEYCODE_J -> BIT_B
            else -> 0
        }
    }

    private fun turboBitForTrigger(trigger: InputTrigger): Int = when (trigger) {
        profile.turboA -> BIT_A
        profile.turboB -> BIT_B
        else -> 0
    }

    private fun updateAnalogTrigger(current: Boolean, combined: Float): Boolean = when {
        !current && combined >= TRIGGER_PRESS_THRESHOLD -> true
        current && combined <= TRIGGER_RELEASE_THRESHOLD -> false
        else -> current
    }

    private fun updateCombinedL2(): Int {
        val next = l2KeyDown || l2AnalogPressed
        val prev = l2Pressed
        l2Pressed = next
        return when {
            !prev && next -> 1
            prev && !next -> -1
            else -> 0
        }
    }

    private fun updateCombinedR2(): Int {
        val next = r2KeyDown || r2AnalogPressed
        val prev = r2Pressed
        r2Pressed = next
        return when {
            !prev && next -> 1
            prev && !next -> -1
            else -> 0
        }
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

    private fun updateCombinedVerticalDirection(): Int {
        val nextDirection = if (hatYDirection != 0) hatYDirection else stickYDirection
        val previous = activeYDirection
        activeYDirection = nextDirection
        return if (nextDirection != 0 && nextDirection != previous) nextDirection else 0
    }

    private fun updateHeldSet(heldSet: MutableSet<Int>, keyCode: Int, down: Boolean): Boolean =
        if (down) heldSet.add(keyCode) else {
            heldSet.remove(keyCode)
            false
        }
}

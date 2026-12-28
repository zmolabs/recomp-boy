package com.recompboy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RewindInputTest {

    private companion object {
        const val KEY_DPAD_LEFT = 21
        const val KEY_DPAD_RIGHT = 22
        const val KEY_BUTTON_A = 96
        const val KEY_BUTTON_B = 97
        const val KEY_BUTTON_L1 = 102
        const val KEY_BUTTON_R1 = 103
        const val KEY_ENTER = 66
        const val KEY_BACK = 4
        const val KEY_Z = 54

        const val BIT_RIGHT = 1 shl 0
        const val BIT_LEFT = 1 shl 1
        const val BIT_A = 1 shl 4
        const val BIT_B = 1 shl 5
        const val BIT_START = 1 shl 7
    }

    // 12.02: Single L2 press recognition

    @Test
    fun l2KeyOnlyPressRepeatReleaseAndRepress() {
        val input = RewindInput()

        assertTrue(input.onL2Key(down = true))
        assertTrue(input.isL2Pressed)
        // Repeated key down events must not re-toggle.
        assertFalse(input.onL2Key(down = true))
        assertFalse(input.onL2Key(down = true))

        // Release emits no toggle.
        assertFalse(input.onL2Key(down = false))
        assertFalse(input.isL2Pressed)

        // Second press emits exactly one toggle.
        assertTrue(input.onL2Key(down = true))
        assertFalse(input.onL2Key(down = true))
    }

    @Test
    fun l2AnalogTriggerAndBrakeWithHysteresisJitter() {
        val input = RewindInput()

        assertFalse(input.onTriggerAxes(lTrigger = 0.0f, brake = 0.0f))
        assertFalse(input.onTriggerAxes(lTrigger = 0.59f, brake = 0.0f))
        assertTrue(input.onTriggerAxes(lTrigger = 0.60f, brake = 0.0f))

        // Jitter between release (0.3) and press (0.6) stays pressed.
        assertFalse(input.onTriggerAxes(lTrigger = 0.31f, brake = 0.0f))
        assertTrue(input.isL2Pressed)
        assertFalse(input.onTriggerAxes(lTrigger = 0.95f, brake = 0.0f))
        assertFalse(input.onTriggerAxes(lTrigger = 0.35f, brake = 0.0f))

        // Release at <= 0.3.
        assertFalse(input.onTriggerAxes(lTrigger = 0.30f, brake = 0.0f))
        assertFalse(input.isL2Pressed)
        assertFalse(input.onTriggerAxes(lTrigger = 0.59f, brake = 0.0f))

        // Second press via brake axis.
        assertTrue(input.onTriggerAxes(lTrigger = 0.0f, brake = 0.60f))
        assertTrue(input.isL2Pressed)

        // Max of lTrigger and brake keeps state pressed until both drop <= 0.3.
        assertFalse(input.onTriggerAxes(lTrigger = 0.8f, brake = 0.9f))
        assertFalse(input.onTriggerAxes(lTrigger = 0.0f, brake = 0.7f))
        assertTrue(input.isL2Pressed)
        assertFalse(input.onTriggerAxes(lTrigger = 0.0f, brake = 0.3f))
        assertFalse(input.isL2Pressed)
    }

    @Test
    fun l2CombinedKeyAndAnalogBothOrdersEmitOneToggle() {
        // Order 1: key then analog.
        val keyFirst = RewindInput()
        assertTrue(keyFirst.onL2Key(down = true))
        assertFalse(keyFirst.onTriggerAxes(lTrigger = 0.9f, brake = 0.0f))
        // Releasing key while analog is held keeps pressed.
        assertFalse(keyFirst.onL2Key(down = false))
        assertTrue(keyFirst.isL2Pressed)
        assertFalse(keyFirst.onTriggerAxes(lTrigger = 0.8f, brake = 0.0f))
        // Releasing analog allows a fresh press.
        assertFalse(keyFirst.onTriggerAxes(lTrigger = 0.2f, brake = 0.0f))
        assertFalse(keyFirst.isL2Pressed)
        assertTrue(keyFirst.onL2Key(down = true))

        // Order 2: analog then key.
        val analogFirst = RewindInput()
        assertTrue(analogFirst.onTriggerAxes(lTrigger = 0.0f, brake = 0.75f))
        assertFalse(analogFirst.onL2Key(down = true))
        // Releasing analog while key is held keeps pressed.
        assertFalse(analogFirst.onTriggerAxes(lTrigger = 0.0f, brake = 0.0f))
        assertTrue(analogFirst.isL2Pressed)
        assertFalse(analogFirst.onTriggerAxes(lTrigger = 0.0f, brake = 0.9f))
        // Release both then press analog again.
        assertFalse(analogFirst.onTriggerAxes(lTrigger = 0.0f, brake = 0.0f))
        assertFalse(analogFirst.onL2Key(down = false))
        assertTrue(analogFirst.onTriggerAxes(lTrigger = 0.65f, brake = 0.0f))
    }

    @Test
    fun l2SanitizesInvalidAxisValues() {
        val input = RewindInput()
        assertFalse(input.onTriggerAxes(Float.NaN, Float.NEGATIVE_INFINITY))
        assertFalse(input.onTriggerAxes(Float.POSITIVE_INFINITY, -1.0f))
        assertFalse(input.isL2Pressed)
    }

    // 12.03: Horizontal navigation

    @Test
    fun horizontalAxesBothSignsDriftHysteresisAndReversal() {
        val input = RewindInput()

        // Drift below press threshold produces neutral.
        assertEquals(0, input.onHorizontalAxes(hatX = 0f, stickX = 0.59f))
        assertEquals(0, input.onHorizontalAxes(hatX = 0f, stickX = -0.59f))
        assertEquals(0, input.currentDirection)

        // Positive press at threshold, hold with jitter, release at 0.30.
        assertEquals(1, input.onHorizontalAxes(hatX = 0f, stickX = 0.60f))
        assertEquals(0, input.onHorizontalAxes(hatX = 0f, stickX = 0.85f))
        assertEquals(0, input.onHorizontalAxes(hatX = 0f, stickX = 0.31f))
        assertEquals(1, input.currentDirection)
        assertEquals(0, input.onHorizontalAxes(hatX = 0f, stickX = 0.30f))
        assertEquals(0, input.currentDirection)

        // Negative press and direct reversal to positive.
        assertEquals(-1, input.onHorizontalAxes(hatX = 0f, stickX = -0.60f))
        assertEquals(0, input.onHorizontalAxes(hatX = 0f, stickX = -0.31f))
        assertEquals(1, input.onHorizontalAxes(hatX = 0f, stickX = 0.80f))
        assertEquals(-1, input.onHorizontalAxes(hatX = 0f, stickX = -0.80f))

        // Crossing into mild opposite drift releases without triggering opposite direction.
        assertEquals(0, input.onHorizontalAxes(hatX = 0f, stickX = 0.40f))
        assertEquals(0, input.currentDirection)
    }

    @Test
    fun dpadPreferredOverStickAndDuplicateKeyHatDeduplicated() {
        val input = RewindInput()

        // Stick held right emits +1; D-pad left overrides it and emits -1.
        assertEquals(1, input.onHorizontalAxes(hatX = 0f, stickX = 0.9f))
        assertEquals(-1, input.onDpadLeftKey(down = true))

        // Duplicate hat report in the same direction emits nothing extra.
        assertEquals(0, input.onHorizontalAxes(hatX = -1.0f, stickX = 0.9f))
        // Releasing key while hat is still left keeps D-pad left active without bounce.
        assertEquals(0, input.onDpadLeftKey(down = false))
        assertEquals(-1, input.currentDirection)
        // Re-pressing key while hat is still left emits nothing extra.
        assertEquals(0, input.onDpadLeftKey(down = true))
        // Releasing hat while key is still down keeps D-pad left active.
        assertEquals(0, input.onHorizontalAxes(hatX = 0f, stickX = 0f))
        assertEquals(-1, input.currentDirection)
        // Releasing key returns neutral.
        assertEquals(0, input.onDpadLeftKey(down = false))
        assertEquals(0, input.currentDirection)

        // Hat-first then key-second right.
        assertEquals(1, input.onHorizontalAxes(hatX = 1.0f, stickX = 0f))
        assertEquals(0, input.onDpadRightKey(down = true))
        assertEquals(0, input.onHorizontalAxes(hatX = 0f, stickX = 0f))
        assertEquals(1, input.currentDirection)
        assertEquals(0, input.onDpadRightKey(down = false))
        assertEquals(0, input.currentDirection)
    }

    @Test
    fun conflictingDpadKeysYieldNeutralUntilOneReleased() {
        val input = RewindInput()
        assertEquals(-1, input.onDpadLeftKey(down = true))
        assertEquals(0, input.onDpadRightKey(down = true))
        assertEquals(0, input.currentDirection)
        assertEquals(1, input.onDpadLeftKey(down = false))
        assertEquals(0, input.onDpadRightKey(down = false))
    }

    @Test
    fun resetClearsNavigationAndTriggerState() {
        val input = RewindInput()
        assertTrue(input.onL2Key(down = true))
        assertFalse(input.onTriggerAxes(0.9f, 0.0f))
        assertEquals(-1, input.onDpadLeftKey(down = true))
        assertEquals(0, input.onHorizontalAxes(hatX = -1f, stickX = -1f))
        assertTrue(input.onConfirmKey(KEY_BUTTON_A, down = true))
        assertTrue(input.onCancelKey(KEY_BUTTON_B, down = true))

        input.resetController()

        assertFalse(input.isL2Pressed)
        assertEquals(0, input.currentDirection)
        assertTrue(input.onL2Key(down = true))
        assertEquals(-1, input.onDpadLeftKey(down = true))
        assertTrue(input.onConfirmKey(KEY_BUTTON_A, down = true))
        assertTrue(input.onCancelKey(KEY_BUTTON_B, down = true))
    }

    // 12.04: Action sequences

    @Test
    fun openMoveConfirmSequenceAndHeldTriggerAcrossClose() {
        val input = RewindInput()
        val actions = mutableListOf<String>()

        // Open via analog L2 trigger.
        if (input.onTriggerAxes(lTrigger = 0.85f, brake = 0f)) {
            input.onOverlayEntered()
            actions.add("open")
        }
        assertTrue(input.overlayActive)

        // Move left twice using D-pad key then hat/stick reversal right.
        val step1 = input.onDpadLeftKey(down = true)
        if (step1 != 0) actions.add("step:$step1")
        // Duplicate key repeat ignored.
        assertEquals(0, input.onDpadLeftKey(down = true))
        input.onDpadLeftKey(down = false)

        val step2 = input.onHorizontalAxes(hatX = 0f, stickX = 0.9f)
        if (step2 != 0) actions.add("step:$step2")

        // L1/R1 step keys deduplicated.
        assertTrue(input.onStepKey(KEY_BUTTON_L1, down = true))
        actions.add("step:-5")
        assertFalse(input.onStepKey(KEY_BUTTON_L1, down = true))
        input.onStepKey(KEY_BUTTON_L1, down = false)

        // Confirm via A; duplicate confirm ignored.
        assertTrue(input.onConfirmKey(KEY_BUTTON_A, down = true))
        assertFalse(input.onConfirmKey(KEY_BUTTON_A, down = true))
        input.onOverlayExited()
        actions.add("confirm")

        assertEquals(listOf("open", "step:-1", "step:1", "step:-5", "confirm"), actions)
        assertFalse(input.overlayActive)

        // Trigger is still held across close (even with jitter above 0.3): must not reopen.
        assertFalse(input.onTriggerAxes(lTrigger = 0.45f, brake = 0f))
        assertFalse(input.onTriggerAxes(lTrigger = 0.95f, brake = 0f))

        // Release to <= 0.3 and press again to reopen.
        assertFalse(input.onTriggerAxes(lTrigger = 0.25f, brake = 0f))
        assertTrue(input.onTriggerAxes(lTrigger = 0.70f, brake = 0f))
    }

    @Test
    fun openMoveCancelSequenceAndFreshL2Cancel() {
        val input = RewindInput()

        // Open via L2 key.
        assertTrue(input.onL2Key(down = true))
        input.onOverlayEntered()
        // Move right via hat.
        assertEquals(1, input.onHorizontalAxes(hatX = 1.0f, stickX = 0f))
        // Cancel via B; repeated B down ignored.
        assertTrue(input.onCancelKey(KEY_BUTTON_B, down = true))
        assertFalse(input.onCancelKey(KEY_BUTTON_B, down = true))
        input.onOverlayExited()
        input.onCancelKey(KEY_BUTTON_B, down = false)

        // Held L2 key across cancel must not reopen.
        assertFalse(input.onL2Key(down = true))
        input.onL2Key(down = false)

        // Reopen with fresh L2 key press, then cancel with another fresh L2 press.
        assertTrue(input.onL2Key(down = true))
        input.onOverlayEntered()
        assertFalse(input.onL2Key(down = true))
        input.onL2Key(down = false)
        assertTrue(input.onL2Key(down = true))
        input.onOverlayExited()
        assertFalse(input.overlayActive)
    }

    // 12.05: Overlay isolation, release gating, disconnect, pause/resume

    @Test
    fun heldACannotLeakIntoGameplayUntilReleased() {
        val input = RewindInput()

        input.onOverlayEntered()
        input.onGameplayKey(KEY_BUTTON_A, BIT_A, down = true)
        assertTrue(input.onConfirmKey(KEY_BUTTON_A, down = true))
        // Neutral while browsing.
        assertEquals(0, input.gameplayInputMask())

        input.onOverlayExited()
        // A is still held right after close -> suppressed.
        assertEquals(0, input.gameplayInputMask())
        input.onGameplayKey(KEY_BUTTON_A, BIT_A, down = true)
        assertEquals(0, input.gameplayInputMask())

        // Unrelated button pressed fresh works while A remains suppressed.
        input.onGameplayKey(KEY_BUTTON_B, BIT_B, down = true)
        assertEquals(BIT_B, input.gameplayInputMask())

        // Releasing A clears suppression; next press forwards INPUT_A.
        input.onGameplayKey(KEY_BUTTON_A, BIT_A, down = false)
        input.onConfirmKey(KEY_BUTTON_A, down = false)
        assertEquals(BIT_B, input.gameplayInputMask())
        input.onGameplayKey(KEY_BUTTON_A, BIT_A, down = true)
        assertEquals(BIT_A or BIT_B, input.gameplayInputMask())
    }

    @Test
    fun heldDirectionAndTouchRequireReleaseAfterOverlayExit() {
        val input = RewindInput()

        // Duplicate key binding to the same bit (A and Z both map to BIT_A) tracked per keyCode.
        input.onGameplayKey(KEY_BUTTON_A, BIT_A, down = true)
        input.onGameplayKey(KEY_DPAD_LEFT, BIT_LEFT, down = true)
        input.onGameplayAxisMask(BIT_LEFT)
        input.onTouchMask(BIT_START)

        input.onOverlayEntered()
        assertEquals(0, input.gameplayInputMask())
        // Touch updates while browsing remain neutral.
        input.onTouchMask(BIT_START)
        assertEquals(0, input.gameplayInputMask())

        input.onOverlayExited()
        assertEquals(0, input.gameplayInputMask())

        // Releasing Z does not unblock still-held BUTTON_A; pressing Z fresh does work.
        input.onGameplayKey(KEY_Z, BIT_A, down = false)
        assertEquals(0, input.gameplayInputMask())

        // Releasing D-pad key alone does not clear suppressed axis left.
        input.onGameplayKey(KEY_DPAD_LEFT, BIT_LEFT, down = false)
        assertEquals(0, input.gameplayInputMask())

        // Axis returning to neutral clears axis suppression; fresh right works immediately.
        input.onGameplayAxisMask(0)
        assertEquals(0, input.gameplayInputMask())
        input.onGameplayAxisMask(BIT_RIGHT)
        assertEquals(BIT_RIGHT, input.gameplayInputMask())

        // Touch stays suppressed until released to 0.
        input.onTouchMask(BIT_START or BIT_B)
        assertEquals(BIT_RIGHT, input.gameplayInputMask())
        input.onTouchMask(0)
        input.onTouchMask(BIT_START)
        assertEquals(BIT_RIGHT or BIT_START, input.gameplayInputMask())

        // Releasing BUTTON_A allows fresh press.
        input.onGameplayKey(KEY_BUTTON_A, BIT_A, down = false)
        input.onGameplayKey(KEY_BUTTON_A, BIT_A, down = true)
        assertEquals(BIT_RIGHT or BIT_START or BIT_A, input.gameplayInputMask())
    }

    @Test
    fun disconnectAndPauseDuringRewindClearStaleInputsWithoutClosingOverlay() {
        val input = RewindInput()

        input.onOverlayEntered()
        input.onL2Key(down = true)
        input.onDpadLeftKey(down = true)
        input.onGameplayKey(KEY_BUTTON_A, BIT_A, down = true)
        input.onGameplayAxisMask(BIT_LEFT)
        input.onTouchMask(BIT_B)

        // Disconnect clears controller state while leaving overlay open and touch untouched.
        input.resetController()
        assertTrue(input.overlayActive)
        assertFalse(input.isL2Pressed)
        assertEquals(0, input.currentDirection)
        assertEquals(0, input.gameplayInputMask())
        assertFalse(input.canResume(cartLoaded = true, activityResumed = true, drawerOpen = false))

        // Pause / focus loss clears touch too, still leaving overlay open.
        input.resetAll()
        assertTrue(input.overlayActive)
        input.onOverlayExited()
        // Nothing stale remains suppressed after disconnect/pause reset.
        assertEquals(0, input.gameplayInputMask())

        // Resume gating during pause and after return.
        assertFalse(input.canResume(cartLoaded = true, activityResumed = false, drawerOpen = false))
        assertTrue(input.canResume(cartLoaded = true, activityResumed = true, drawerOpen = false))

        // Confirm key pressed with Enter (mapped to START in gameplay) is suppressed if held across close.
        input.onOverlayEntered()
        input.onGameplayKey(KEY_ENTER, BIT_START, down = true)
        assertTrue(input.onConfirmKey(KEY_ENTER, down = true))
        input.onOverlayExited()
        assertEquals(0, input.gameplayInputMask())
        input.onGameplayKey(KEY_ENTER, BIT_START, down = false)
        input.onConfirmKey(KEY_ENTER, down = false)
    }

    @Test
    fun canResumeCoversAllGuardConditionsIncludingEmptyHistoryAndDrawer() {
        val input = RewindInput()

        // Normal gameplay: resumes only when all guards allow it.
        assertTrue(input.canResume(cartLoaded = true, activityResumed = true, drawerOpen = false))
        assertFalse(input.canResume(cartLoaded = false, activityResumed = true, drawerOpen = false))
        assertFalse(input.canResume(cartLoaded = true, activityResumed = false, drawerOpen = false))
        assertFalse(input.canResume(cartLoaded = true, activityResumed = true, drawerOpen = true))

        // Drawer open forces neutral gameplay input even when overlay is inactive (e.g. empty history).
        input.onGameplayKey(KEY_BUTTON_A, BIT_A, down = true)
        assertEquals(0, input.gameplayInputMask(drawerOpen = true))
        assertEquals(BIT_A, input.gameplayInputMask(drawerOpen = false))

        // Overlay active always blocks resume.
        input.onOverlayEntered()
        assertFalse(input.canResume(cartLoaded = true, activityResumed = true, drawerOpen = false))
    }

    @Test
    fun cancelViaBackKeyIsDeduplicated() {
        val input = RewindInput()
        input.onOverlayEntered()
        assertTrue(input.onCancelKey(KEY_BACK, down = true))
        assertFalse(input.onCancelKey(KEY_BACK, down = true))
        assertFalse(input.onCancelKey(KEY_BACK, down = false))
        assertTrue(input.onCancelKey(KEY_BACK, down = true))
    }
}

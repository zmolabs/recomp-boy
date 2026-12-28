package com.recompboy

import com.recompboy.input.ActionSlot
import com.recompboy.input.DisplayCycle
import com.recompboy.input.FastForwardMode
import com.recompboy.input.FastForwardSpeed
import com.recompboy.input.GuideNavAction
import com.recompboy.input.HotkeyAction
import com.recompboy.input.InputProfile
import com.recompboy.input.InputRouter
import com.recompboy.input.InputTrigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputRouterTest {

    // 15.04: Action, turbo, unified L2/R2 triggers, and keyboard fallbacks

    @Test
    fun swappedABAndCustomTurboTriggersWorkWithAnalogAndDigital() {
        val profile = InputProfile.DEFAULT
            .bindAction(ActionSlot.A, InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B)).profile
            .bindAction(ActionSlot.TURBO_A, InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_X)).profile
            .bindAction(ActionSlot.TURBO_B, InputTrigger.TriggerR2).profile
        val router = InputRouter(profile)

        // BUTTON_B now drives BIT_A; BUTTON_A now drives BIT_B.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = true)
        assertEquals(InputRouter.BIT_A, router.gameplayInputMask())
        assertEquals(0, router.turboInputMask())

        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = true)
        assertEquals(InputRouter.BIT_A or InputRouter.BIT_B, router.gameplayInputMask())

        // Turbo A via BUTTON_X sets BIT_A in turbo mask only (does not set gameplay BIT_A).
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = true)
        assertEquals(0, router.gameplayInputMask())
        assertEquals(InputRouter.BIT_A, router.turboInputMask())

        // Turbo B via analog R2 trigger (hysteresis 0.6 press / 0.3 release).
        router.onMotionAxes(rTrigger = 0.55f)
        assertEquals(InputRouter.BIT_A, router.turboInputMask())
        router.onMotionAxes(rTrigger = 0.65f)
        assertEquals(InputRouter.BIT_A or InputRouter.BIT_B, router.turboInputMask())
        // Jitter down to 0.35 stays pressed.
        router.onMotionAxes(rTrigger = 0.35f)
        assertEquals(InputRouter.BIT_A or InputRouter.BIT_B, router.turboInputMask())
        // Drop to 0.30 releases Turbo B.
        router.onMotionAxes(rTrigger = 0.30f)
        assertEquals(InputRouter.BIT_A, router.turboInputMask())

        // Release Turbo A.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = false)
        assertEquals(0, router.turboInputMask())
    }

    @Test
    fun keyboardFallbacksAndUnboundXYDoNotGhostIntoAB() {
        val router = InputRouter(InputProfile.DEFAULT)

        // Default profile leaves X and Y unbound as gameplay buttons (X is Menu hotkey).
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = true)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = true)
        assertEquals(0, router.gameplayInputMask())
        assertEquals(0, router.turboInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = false)

        // Keyboard fallbacks W/A/S/D, Z/X, Enter, Shift_Right remain functional.
        router.onKeyEvent(InputTrigger.KEYCODE_Z, down = true)
        router.onKeyEvent(InputTrigger.KEYCODE_D, down = true)
        assertEquals(InputRouter.BIT_A or InputRouter.BIT_RIGHT, router.gameplayInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_Z, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_D, down = false)
        assertEquals(0, router.gameplayInputMask())
    }

    // 15.05: Hotkey Enable + all 6 chords + shared SELECT tap pulse

    @Test
    fun allSixHotkeyChordsFireOnceAndSuppressSecondaryKeys() {
        val router = InputRouter(InputProfile.DEFAULT)

        // Hold SELECT (Hotkey Enable). Gameplay SELECT must be held back.
        val enableDown = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        assertTrue(enableDown.triggeredHotkeys.isEmpty())
        assertEquals(0, router.gameplayInputMask())

        // 1. Open Menu (Select + X)
        val menu = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = true)
        assertEquals(listOf(HotkeyAction.OPEN_MENU), menu.triggeredHotkeys)
        // Repeat does not re-fire.
        assertTrue(router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = true, repeatCount = 1).triggeredHotkeys.isEmpty())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = false)

        // 2. Quick Save (Select + R1)
        val save = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = true)
        assertEquals(listOf(HotkeyAction.QUICK_SAVE), save.triggeredHotkeys)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = false)

        // 3. Cycle Scaling (Select + L1)
        val scale = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L1, down = true)
        assertEquals(listOf(HotkeyAction.CYCLE_SCALING), scale.triggeredHotkeys)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L1, down = false)

        // 4. Cycle Shader (Select + analog R2 + duplicate digital R2)
        val shader = router.onMotionAxes(rTrigger = 0.85f)
        assertEquals(listOf(HotkeyAction.CYCLE_SHADER), shader.triggeredHotkeys)
        // Duplicate digital R2 while analog R2 is already held must not re-fire.
        assertTrue(router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true).triggeredHotkeys.isEmpty())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)
        router.onMotionAxes(rTrigger = 0.10f)

        // 5. Rewind (Select + analog L2)
        val rewind = router.onMotionAxes(brake = 0.75f)
        assertEquals(listOf(HotkeyAction.REWIND), rewind.triggeredHotkeys)
        router.onMotionAxes(brake = 0.0f)

        // 6. Exit Game (Select + Start) — Start must NOT leak into gameplay even if Select releases first!
        val exit = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_START, down = true)
        assertEquals(listOf(HotkeyAction.EXIT_GAME), exit.triggeredHotkeys)
        assertEquals(0, router.gameplayInputMask())

        // Release Select while Start is still held -> no Select pulse and Start stays suppressed!
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        assertEquals(0, router.consumePendingPulseMask())
        assertEquals(0, router.gameplayInputMask())

        // Releasing Start clears suppression; a fresh Start press now works normally.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_START, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_START, down = true)
        assertEquals(InputRouter.BIT_START, router.gameplayInputMask())
    }

    @Test
    fun tappingSharedSelectEmitsOneShotPulseWhileNonSharedEnablePassesSelectThrough() {
        // Default Hotkey Enable = SELECT.
        val router = InputRouter(InputProfile.DEFAULT)

        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        assertEquals(0, router.gameplayInputMask())
        assertEquals(0, router.consumePendingPulseMask())

        // Release SELECT with no hotkey triggered -> emits one-shot BIT_SELECT pulse.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        assertEquals(InputRouter.BIT_SELECT, router.consumePendingPulseMask())
        // Consumed once.
        assertEquals(0, router.consumePendingPulseMask())

        // Rebind Hotkey Enable to L2 -> SELECT now passes immediately through gameplayInputMask.
        val l2Enable = InputProfile.DEFAULT.bindHotkeyEnable(InputTrigger.TriggerL2).profile
        router.updateProfile(l2Enable)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        assertEquals(InputRouter.BIT_SELECT, router.gameplayInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        assertEquals(0, router.consumePendingPulseMask())

        // Analog L2 + R1 fires Quick Save.
        router.onMotionAxes(lTrigger = 0.8f)
        assertTrue(router.isHotkeyEnablePressed)
        val save = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = true)
        assertEquals(listOf(HotkeyAction.QUICK_SAVE), save.triggeredHotkeys)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = false)
        router.onMotionAxes(lTrigger = 0.0f)
        assertFalse(router.isHotkeyEnablePressed)
    }

    @Test
    fun hotkeyRequiresEnableHeldFirstAndDisabledEnableFiresNothing() {
        val router = InputRouter(InputProfile.DEFAULT)

        // Pressing R1 first, then pressing Select must NOT fire Quick Save.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = true)
        val afterSelect = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        assertTrue(afterSelect.triggeredHotkeys.isEmpty())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = false)

        // Unbinding Hotkey Enable disables all combination hotkeys cleanly.
        val noHotkeys = InputProfile.DEFAULT.bindHotkeyEnable(null).profile
        router.updateProfile(noHotkeys)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        assertEquals(InputRouter.BIT_SELECT, router.gameplayInputMask())
        assertTrue(router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = true).triggeredHotkeys.isEmpty())
    }

    // 15.06: Rewind overlay isolation, release gating, disconnect/pause resets

    @Test
    fun rewindOverlayBlocksGameplayAndTurboAndGatesHeldButtonsOnExit() {
        val profile = InputProfile.DEFAULT
            .bindAction(ActionSlot.TURBO_A, InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y)).profile
        val router = InputRouter(profile)

        // Hold Turbo A and Left stick before entering rewind via Select + L2.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = true)
        router.onMotionAxes(stickX = -0.9f)
        assertEquals(InputRouter.BIT_LEFT, router.gameplayInputMask())
        assertEquals(InputRouter.BIT_A, router.turboInputMask())

        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val open = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = true)
        assertEquals(listOf(HotkeyAction.REWIND), open.triggeredHotkeys)
        router.onOverlayEntered()

        // Neutral gameplay and turbo while overlay is open.
        assertEquals(0, router.gameplayInputMask())
        assertEquals(0, router.turboInputMask())

        // Stick was already held left before entering rewind, so stepping right reverses cleanly.
        val stepRight = router.onKeyEvent(InputTrigger.KEYCODE_DPAD_RIGHT, down = true)
        assertEquals(1, stepRight.rewindStep)
        router.onKeyEvent(InputTrigger.KEYCODE_DPAD_RIGHT, down = false)
        // Releasing stick back to neutral and pressing D-Pad left steps -1.
        router.onMotionAxes(stickX = 0f)
        val stepLeft = router.onKeyEvent(InputTrigger.KEYCODE_DPAD_LEFT, down = true)
        assertEquals(-1, stepLeft.rewindStep)
        router.onKeyEvent(InputTrigger.KEYCODE_DPAD_LEFT, down = false)
        // Hold stick left again across exit to verify axis release gating.
        router.onMotionAxes(stickX = -0.9f)

        val confirm = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = true)
        assertTrue(confirm.rewindConfirm)
        // Repeat confirm ignored.
        assertFalse(router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = true, repeatCount = 1).rewindConfirm)

        router.onOverlayExited()

        // Held A, Turbo A (Y), Stick Left, and Select must all remain suppressed until released!
        assertEquals(0, router.gameplayInputMask())
        assertEquals(0, router.turboInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        assertEquals(0, router.consumePendingPulseMask())

        // Releasing A and pressing fresh works while Turbo A (Y) stays suppressed.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = true)
        assertEquals(InputRouter.BIT_A, router.gameplayInputMask())
        assertEquals(0, router.turboInputMask())

        // Releasing Turbo A (Y) and pressing fresh restores Turbo A.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = true)
        assertEquals(InputRouter.BIT_A, router.turboInputMask())

        // Rewind chord while overlay is active emits REWIND toggle to close it.
        router.onOverlayEntered()
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val close = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = true)
        assertEquals(listOf(HotkeyAction.REWIND), close.triggeredHotkeys)
    }

    @Test
    fun disconnectPauseAndUpdateProfileClearStaleInputSafely() {
        val profile = InputProfile.DEFAULT
            .bindAction(ActionSlot.TURBO_B, InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y)).profile
        val router = InputRouter(profile)

        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = true)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = true)
        router.onTouchMask(InputRouter.BIT_START)
        assertEquals(InputRouter.BIT_A or InputRouter.BIT_START, router.gameplayInputMask())
        assertEquals(InputRouter.BIT_B, router.turboInputMask())

        // Drawer open forces both masks to 0.
        assertEquals(0, router.gameplayInputMask(drawerOpen = true))
        assertEquals(0, router.turboInputMask(drawerOpen = true))

        // Controller disconnect clears controller + turbo while preserving touch.
        router.resetController()
        assertEquals(InputRouter.BIT_START, router.gameplayInputMask())
        assertEquals(0, router.turboInputMask())

        // Pause / focus loss clears touch too.
        router.resetAll()
        assertEquals(0, router.gameplayInputMask())
        assertEquals(0, router.turboInputMask())

        // NaN / Infinity axes are sanitized safely.
        router.onMotionAxes(
            hatX = Float.NaN,
            stickX = Float.POSITIVE_INFINITY,
            lTrigger = Float.NaN,
            rTrigger = Float.NEGATIVE_INFINITY
        )
        assertFalse(router.isL2Pressed)
        assertFalse(router.isR2Pressed)
        assertEquals(0, router.gameplayInputMask())

        // Profile update while button is held suppresses until released.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = true)
        assertEquals(InputRouter.BIT_A, router.gameplayInputMask())
        router.updateProfile(InputProfile.DEFAULT.bindAction(ActionSlot.A, InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B)).profile)
        assertEquals(0, router.gameplayInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = true)
        assertEquals(InputRouter.BIT_B, router.gameplayInputMask())
    }

    @Test
    fun directRewindOpensAndCancelsWithoutHotkeyAndCanBeReboundOrCleared() {
        val router = InputRouter(InputProfile.DEFAULT)

        // Default directRewind is L2: analog pull opens Rewind without holding Select.
        val openAnalog = router.onMotionAxes(lTrigger = 0.8f)
        assertEquals(listOf(HotkeyAction.REWIND), openAnalog.triggeredHotkeys)
        router.onOverlayEntered()

        // Duplicate digital L2 while analog L2 is still held does not bounce-close.
        assertTrue(router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = true).triggeredHotkeys.isEmpty())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = false)
        // Jitter above 0.3 stays pressed without re-triggering.
        assertTrue(router.onMotionAxes(lTrigger = 0.45f).triggeredHotkeys.isEmpty())

        // Release L2 below 0.3, then fresh press toggles/cancels Rewind.
        assertTrue(router.onMotionAxes(lTrigger = 0.1f).triggeredHotkeys.isEmpty())
        val closeDigital = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = true)
        assertEquals(listOf(HotkeyAction.REWIND), closeDigital.triggeredHotkeys)
        router.onOverlayExited()
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = false)

        // Rebind directRewind to Y -> Y opens Rewind without leaking into gameplay, L2 no longer opens directly.
        val customY = InputProfile.DEFAULT.bindDirectRewind(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y)).profile
        router.updateProfile(customY)
        assertTrue(router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = true).triggeredHotkeys.isEmpty())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = false)
        val openY = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = true)
        assertEquals(listOf(HotkeyAction.REWIND), openY.triggeredHotkeys)
        assertEquals(0, router.gameplayInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = false)

        // Clearing directRewind disables single-button rewind while Select + L2 chord still works.
        val cleared = InputProfile.DEFAULT.bindDirectRewind(null).profile
        router.updateProfile(cleared)
        assertTrue(router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = true).triggeredHotkeys.isEmpty())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val chord = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L2, down = true)
        assertEquals(listOf(HotkeyAction.REWIND), chord.triggeredHotkeys)
    }

    @Test
    fun displayCycleAdvancesScalingAndWrapsCompatibleShaders() {
        var mode = DisplayCycle.SCALE_ASPECT
        val visited = mutableListOf(mode)
        repeat(4) {
            mode = DisplayCycle.nextScalingMode(mode)
            visited.add(mode)
        }
        assertEquals(
            listOf(
                DisplayCycle.SCALE_ASPECT,
                DisplayCycle.SCALE_STRETCH,
                DisplayCycle.SCALE_INTEGER_UNDERSCALE,
                DisplayCycle.SCALE_INTEGER_OVERSCALE,
                DisplayCycle.SCALE_ASPECT
            ),
            visited
        )
        assertEquals("Integer fit", DisplayCycle.scalingLabel(DisplayCycle.SCALE_INTEGER_UNDERSCALE))

        val presets = listOf("none", "dmg-dot-matrix", "gbc-color-grid")
        assertEquals("dmg-dot-matrix", DisplayCycle.nextPreset(presets) { it == "none" })
        assertEquals("gbc-color-grid", DisplayCycle.nextPreset(presets) { it == "dmg-dot-matrix" })
        assertEquals("none", DisplayCycle.nextPreset(presets) { it == "gbc-color-grid" })
        assertEquals("none", DisplayCycle.nextPreset(presets) { it == "missing" })
        assertEquals(null, DisplayCycle.nextPreset(emptyList<String>()) { false })
    }

    // 16.07: Hold/Toggle fast-forward routing and edge cases

    @Test
    fun holdModeDirectFastForwardWorksOnDigitalAndAnalogR2() {
        val router = InputRouter(InputProfile.DEFAULT)
        assertFalse(router.isFastForwardActive())

        // Digital R2 hold activates fast forward without leaking into gameplay.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(router.isFastForwardActive())
        assertFalse(router.isFastForwardToggled)
        assertEquals(0, router.gameplayInputMask())
        assertEquals(0, router.turboInputMask())

        // Release deactivates.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)
        assertFalse(router.isFastForwardActive())

        // Analog R2 with hysteresis (0.6 press / 0.3 release).
        router.onMotionAxes(rTrigger = 0.55f)
        assertFalse(router.isFastForwardActive())
        router.onMotionAxes(rTrigger = 0.65f)
        assertTrue(router.isFastForwardActive())
        // Jitter above the release threshold stays held.
        router.onMotionAxes(rTrigger = 0.35f)
        assertTrue(router.isFastForwardActive())
        // Drop to 0.30 releases.
        router.onMotionAxes(rTrigger = 0.30f)
        assertFalse(router.isFastForwardActive())

        // GAS axis feeds the same combined R2 trigger.
        router.onMotionAxes(gas = 0.8f)
        assertTrue(router.isFastForwardActive())
        router.onMotionAxes(gas = 0.0f)
        assertFalse(router.isFastForwardActive())
    }

    @Test
    fun toggleModeDirectFastForwardLatchesWithoutKeyRepeatBounce() {
        val router = InputRouter(InputProfile.DEFAULT.withFastForwardMode(FastForwardMode.TOGGLE))

        val press = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(press.fastForwardToggled)
        assertTrue(router.isFastForwardToggled)
        assertTrue(router.isFastForwardActive())

        // Key repeat does not re-toggle.
        val repeat = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true, repeatCount = 1)
        assertFalse(repeat.fastForwardToggled)
        assertTrue(router.isFastForwardToggled)

        // Release does not clear the latch.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)
        assertTrue(router.isFastForwardActive())
        assertTrue(router.isFastForwardToggled)

        // Fresh press toggles off.
        val press2 = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(press2.fastForwardToggled)
        assertFalse(router.isFastForwardToggled)
        assertFalse(router.isFastForwardActive())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)

        // Analog R2 press toggles ON once; duplicate digital R2 while held does not bounce OFF.
        val analogOn = router.onMotionAxes(rTrigger = 0.8f)
        assertTrue(analogOn.fastForwardToggled)
        assertTrue(router.isFastForwardToggled)
        assertTrue(router.isFastForwardActive())

        val dupDigital = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertFalse(dupDigital.fastForwardToggled)
        assertTrue(router.isFastForwardToggled)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)
        router.onMotionAxes(rTrigger = 0.1f)
        assertTrue(router.isFastForwardActive())

        // Non-R2 digital direct binding ignores key repeats without bouncing Toggle.
        val r1Toggle = InputProfile.DEFAULT
            .withFastForwardMode(FastForwardMode.TOGGLE)
            .bindDirectFastForward(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_R1)).profile
        router.updateProfile(r1Toggle)
        router.clearFastForward()
        val r1Press = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = true, repeatCount = 0)
        assertTrue(r1Press.fastForwardToggled)
        assertTrue(router.isFastForwardToggled)
        val r1Repeat = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = true, repeatCount = 1)
        assertFalse(r1Repeat.fastForwardToggled)
        assertTrue(router.isFastForwardToggled)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = false)
    }

    @Test
    fun hotkeyEnableChordTakesPrecedenceOverDirectFastForward() {
        val router = InputRouter(InputProfile.DEFAULT)

        // Select + R2 fires Cycle Shader without activating fast forward,
        // even if Select releases before R2.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val shader = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertEquals(listOf(HotkeyAction.CYCLE_SHADER), shader.triggeredHotkeys)
        assertFalse(router.isFastForwardActive())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        assertFalse(router.isFastForwardActive())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)
        assertFalse(router.isFastForwardActive())

        // A fresh R2 press now activates fast forward.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(router.isFastForwardActive())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)

        // Select + Y emits HotkeyAction.FAST_FORWARD; the router does not double-toggle.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val ff = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = true)
        assertEquals(listOf(HotkeyAction.FAST_FORWARD), ff.triggeredHotkeys)
        assertFalse(ff.fastForwardToggled)
        assertFalse(router.isFastForwardActive())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)

        // Host-side handling: toggleFastForward flips the latch and reports the new state.
        assertTrue(router.toggleFastForward())
        assertTrue(router.isFastForwardActive())
        assertFalse(router.toggleFastForward())
        assertFalse(router.isFastForwardActive())
    }

    @Test
    fun unboundSpaceFallbackHonorsHoldAndToggleButYieldsToExplicitBindings() {
        // HOLD mode: Space activates while held.
        val router = InputRouter(InputProfile.DEFAULT)
        router.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true)
        assertTrue(router.isFastForwardActive())
        // Repeat consumes without re-activating.
        assertTrue(router.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true, repeatCount = 1).consumed)
        assertTrue(router.isFastForwardActive())
        // Releasing Space while Hotkey Enable (Select) is held must still clear Hold.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        router.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        assertFalse(router.isFastForwardActive())

        // Pressing Space while Hotkey Enable is held does not activate fallback or leak state.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        router.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true)
        assertFalse(router.isFastForwardActive())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = false)
        assertFalse(router.isFastForwardActive())

        // TOGGLE mode: fresh Space press toggles, repeats and duplicate downs do not re-toggle.
        val toggleRouter = InputRouter(InputProfile.DEFAULT.withFastForwardMode(FastForwardMode.TOGGLE))
        val t1 = toggleRouter.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true)
        assertTrue(t1.fastForwardToggled)
        assertTrue(toggleRouter.isFastForwardActive())
        val t2 = toggleRouter.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true, repeatCount = 1)
        assertFalse(t2.fastForwardToggled)
        assertTrue(toggleRouter.isFastForwardToggled)
        val tDup = toggleRouter.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true, repeatCount = 0)
        assertFalse(tDup.fastForwardToggled)
        assertTrue(toggleRouter.isFastForwardToggled)
        // Release is consumed and keeps the latch.
        assertTrue(toggleRouter.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = false).consumed)
        assertTrue(toggleRouter.isFastForwardActive())

        // Explicitly bound Space keeps its normal binding and never fast-forwards
        // (even after earlier Select+Space interaction on the same router).
        val boundSpace = InputProfile.DEFAULT
            .bindAction(ActionSlot.TURBO_A, InputTrigger.Key(InputTrigger.KEYCODE_SPACE)).profile
        router.updateProfile(boundSpace)
        router.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true)
        assertFalse(router.isFastForwardActive())
        assertEquals(InputRouter.BIT_A, router.turboInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = false)
        assertEquals(0, router.turboInputMask())
    }

    @Test
    fun rewindOverlayClearsHoldAndToggleAndGatesHeldTriggerOnExit() {
        // Hold mode: entering the overlay clears the hold.
        val router = InputRouter(InputProfile.DEFAULT)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(router.isFastForwardActive())
        router.onOverlayEntered()
        assertFalse(router.isFastForwardActive())
        assertFalse(router.isFastForwardToggled)

        // Toggle mode: entering the overlay clears the latch.
        val toggleRouter = InputRouter(InputProfile.DEFAULT.withFastForwardMode(FastForwardMode.TOGGLE))
        toggleRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(toggleRouter.isFastForwardToggled)
        toggleRouter.onOverlayEntered()
        assertFalse(toggleRouter.isFastForwardToggled)
        assertFalse(toggleRouter.isFastForwardActive())

        // Direct fast forward, Select+Y hotkey, and unbound Space are blocked while overlay is open.
        val overlayRouter = InputRouter(InputProfile.DEFAULT)
        overlayRouter.onOverlayEntered()
        val press = overlayRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(press.consumed)
        assertFalse(overlayRouter.isFastForwardActive())

        overlayRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val ffChord = overlayRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = true)
        assertTrue(ffChord.triggeredHotkeys.isEmpty())
        overlayRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = false)
        overlayRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)

        val spaceInOverlay = overlayRouter.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true)
        assertTrue(spaceInOverlay.consumed)
        assertFalse(overlayRouter.isFastForwardActive())
        overlayRouter.setFastForwardToggled(true)
        assertFalse(overlayRouter.isFastForwardToggled)

        // Exiting with R2 and Space still held suppresses them until released and pressed fresh.
        overlayRouter.onOverlayExited()
        assertFalse(overlayRouter.isFastForwardActive())
        overlayRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)
        assertFalse(overlayRouter.isFastForwardActive())
        overlayRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(overlayRouter.isFastForwardActive())
        overlayRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)

        // Releasing Space after overlay exit cleans up held/suppressed state without leaking on rebind.
        overlayRouter.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = false)
        val boundSpace = InputProfile.DEFAULT
            .bindAction(ActionSlot.TURBO_A, InputTrigger.Key(InputTrigger.KEYCODE_SPACE)).profile
        overlayRouter.updateProfile(boundSpace)
        overlayRouter.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true)
        assertEquals(InputRouter.BIT_A, overlayRouter.turboInputMask())
    }

    @Test
    fun resetsClearHoldButPreserveToggleAcrossPauseDrawer() {
        // Hold mode: disconnect and pause clear both direct R2 and Space holds.
        val router = InputRouter(InputProfile.DEFAULT)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(router.isFastForwardActive())
        router.resetController()
        assertFalse(router.isFastForwardActive())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(router.isFastForwardActive())
        router.resetAll()
        assertFalse(router.isFastForwardActive())

        router.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true)
        assertTrue(router.isFastForwardActive())
        router.resetController()
        assertFalse(router.isFastForwardActive())
        router.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true)
        assertTrue(router.isFastForwardActive())
        router.resetAll()
        assertFalse(router.isFastForwardActive())

        // Drawer open forces isFastForwardActive to false without clearing state.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(router.isFastForwardActive())
        assertFalse(router.isFastForwardActive(drawerOpen = true))
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)

        // Toggle mode: latch survives resetController and resetAll (pause drawer).
        val toggleRouter = InputRouter(InputProfile.DEFAULT.withFastForwardMode(FastForwardMode.TOGGLE))
        toggleRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(toggleRouter.isFastForwardToggled)
        toggleRouter.resetController()
        assertTrue(toggleRouter.isFastForwardToggled)
        assertTrue(toggleRouter.isFastForwardActive())
        toggleRouter.resetAll()
        assertTrue(toggleRouter.isFastForwardToggled)
        assertTrue(toggleRouter.isFastForwardActive())

        // clearFastForward resets everything (cart load/unload).
        toggleRouter.clearFastForward()
        assertFalse(toggleRouter.isFastForwardToggled)
        assertFalse(toggleRouter.isFastForwardActive())

        // setFastForwardToggled forces the latch; overlay blocks it.
        toggleRouter.setFastForwardToggled(true)
        assertTrue(toggleRouter.isFastForwardActive())
        toggleRouter.setFastForwardToggled(false)
        assertFalse(toggleRouter.isFastForwardActive())
        toggleRouter.onOverlayEntered()
        assertFalse(toggleRouter.toggleFastForward())
        assertFalse(toggleRouter.isFastForwardToggled)
    }

    @Test
    fun profileSwitchFromToggleToHoldClearsLatchedToggle() {
        // TOGGLE -> TOGGLE profile update (e.g. changing speed) preserves latched toggle.
        val toggleRouter = InputRouter(InputProfile.DEFAULT.withFastForwardMode(FastForwardMode.TOGGLE))
        toggleRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(toggleRouter.isFastForwardToggled)
        toggleRouter.updateProfile(
            toggleRouter.profile.withFastForwardSpeed(FastForwardSpeed.X8)
        )
        assertTrue(toggleRouter.isFastForwardToggled)
        assertTrue(toggleRouter.isFastForwardActive())

        // Switching back to HOLD clears the latch immediately.
        toggleRouter.updateProfile(InputProfile.DEFAULT)
        assertFalse(toggleRouter.isFastForwardToggled)
        assertFalse(toggleRouter.isFastForwardActive())

        // Profile update also clears any held fast-forward state.
        toggleRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)
        toggleRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(toggleRouter.isFastForwardActive())
        toggleRouter.updateProfile(InputProfile.DEFAULT.withFastForwardMode(FastForwardMode.TOGGLE))
        assertFalse(toggleRouter.isFastForwardActive())

        // HOLD -> TOGGLE clears active Hold without unexpectedly latching Toggle.
        val holdRouter = InputRouter(InputProfile.DEFAULT)
        holdRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertTrue(holdRouter.isFastForwardActive())
        holdRouter.updateProfile(InputProfile.DEFAULT.withFastForwardMode(FastForwardMode.TOGGLE))
        assertFalse(holdRouter.isFastForwardActive())
        assertFalse(holdRouter.isFastForwardToggled)
    }

    @Test
    fun directFastForwardReboundToGameplayKeyIsIsolated() {
        // Rebind direct fast forward to W (a gameplay fallback key) -> no BIT_UP leak.
        val wFF = InputProfile.DEFAULT.bindDirectFastForward(InputTrigger.Key(InputTrigger.KEYCODE_W)).profile
        val router = InputRouter(wFF)
        router.onKeyEvent(InputTrigger.KEYCODE_W, down = true)
        assertTrue(router.isFastForwardActive())
        assertEquals(0, router.gameplayInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_W, down = false)
        assertFalse(router.isFastForwardActive())

        // Cleared direct fast forward: R2 no longer fast-forwards, Space fallback still works.
        val cleared = InputProfile.DEFAULT.bindDirectFastForward(null).profile
        val clearedRouter = InputRouter(cleared)
        clearedRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = true)
        assertFalse(clearedRouter.isFastForwardActive())
        clearedRouter.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R2, down = false)
        clearedRouter.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = true)
        assertTrue(clearedRouter.isFastForwardActive())
        clearedRouter.onKeyEvent(InputTrigger.KEYCODE_SPACE, down = false)
        assertFalse(clearedRouter.isFastForwardActive())
    }

    // 21.09: Guide overlay hotkey open/dismiss, controller navigation, and release gating

    @Test
    fun guideHotkeyOpensNavigatesDismissesAndGatesHeldInputs() {
        val router = InputRouter(InputProfile.DEFAULT)

        // Default Select + B fires HotkeyAction.GUIDE without leaking BIT_B or SELECT pulse.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val open = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = true)
        assertEquals(listOf(HotkeyAction.GUIDE), open.triggeredHotkeys)
        assertEquals(0, router.gameplayInputMask())
        router.onGuideOverlayEntered()

        // Release Select and B while guide is open -> no SELECT pulse and canResume stays false.
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        assertEquals(0, router.consumePendingPulseMask())
        assertFalse(router.canResume(cartLoaded = true, activityResumed = true, drawerOpen = false))
        assertFalse(router.isFastForwardActive())

        // Controller navigation inside guide
        assertEquals(listOf(GuideNavAction.SCROLL_DOWN), router.onKeyEvent(InputTrigger.KEYCODE_DPAD_DOWN, down = true).guideNavActions)
        assertEquals(listOf(GuideNavAction.SCROLL_DOWN), router.onKeyEvent(InputTrigger.KEYCODE_DPAD_DOWN, down = true, repeatCount = 1).guideNavActions)
        router.onKeyEvent(InputTrigger.KEYCODE_DPAD_DOWN, down = false)
        assertEquals(listOf(GuideNavAction.PAGE_DOWN), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = true).guideNavActions)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_R1, down = false)
        assertEquals(listOf(GuideNavAction.PAGE_UP), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L1, down = true).guideNavActions)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_L1, down = false)
        assertEquals(listOf(GuideNavAction.NEXT_GUIDE), router.onMotionAxes(rTrigger = 0.8f).guideNavActions)
        router.onMotionAxes(rTrigger = 0.0f)
        assertEquals(listOf(GuideNavAction.PREV_GUIDE), router.onMotionAxes(lTrigger = 0.8f).guideNavActions)
        router.onMotionAxes(lTrigger = 0.0f)
        assertEquals(listOf(GuideNavAction.OPEN_TOC), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = true).guideNavActions)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_Y, down = false)
        assertEquals(listOf(GuideNavAction.OPEN_TOOLS), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = true).guideNavActions)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_X, down = false)
        assertEquals(listOf(GuideNavAction.ACTIVATE), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = true).guideNavActions)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_A, down = false)

        // Pressing B emits DISMISS; holding B across exit must NOT leak BIT_B into gameplay.
        val dismiss = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = true)
        assertEquals(listOf(GuideNavAction.DISMISS), dismiss.guideNavActions)
        router.onGuideOverlayExited()
        assertEquals(0, router.gameplayInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = true)
        assertEquals(InputRouter.BIT_B, router.gameplayInputMask())
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = false)

        // Select + B while guide is open fires HotkeyAction.GUIDE to dismiss cleanly.
        router.onGuideOverlayEntered()
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = true)
        val toggleClose = router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = true)
        assertEquals(listOf(HotkeyAction.GUIDE), toggleClose.triggeredHotkeys)
        router.onGuideOverlayExited()
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_B, down = false)
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_SELECT, down = false)
        assertEquals(0, router.consumePendingPulseMask())
        assertEquals(0, router.gameplayInputMask())

        // Direct Guide shortcut and unbound keyboard G fallback both open and close.
        val directProfile = InputProfile.DEFAULT.bindDirectGuide(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_THUMBL)).profile
        router.updateProfile(directProfile)
        assertEquals(listOf(HotkeyAction.GUIDE), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_THUMBL, down = true).triggeredHotkeys)
        router.onGuideOverlayEntered()
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_THUMBL, down = false)
        assertEquals(listOf(HotkeyAction.GUIDE), router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_THUMBL, down = true).triggeredHotkeys)
        router.onGuideOverlayExited()
        router.onKeyEvent(InputTrigger.KEYCODE_BUTTON_THUMBL, down = false)

        assertEquals(listOf(HotkeyAction.GUIDE), router.onKeyEvent(InputTrigger.KEYCODE_G, down = true).triggeredHotkeys)
        router.onGuideOverlayEntered()
        router.onKeyEvent(InputTrigger.KEYCODE_G, down = false)
        assertEquals(listOf(HotkeyAction.GUIDE), router.onKeyEvent(InputTrigger.KEYCODE_G, down = true).triggeredHotkeys)
        router.onGuideOverlayExited()
        router.onKeyEvent(InputTrigger.KEYCODE_G, down = false)
    }
}

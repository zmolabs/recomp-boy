package com.recompboy

import com.recompboy.input.ActionSlot
import com.recompboy.input.FastForwardAudioMode
import com.recompboy.input.FastForwardMode
import com.recompboy.input.FastForwardSpeed
import com.recompboy.input.HotkeyAction
import com.recompboy.input.InputProfile
import com.recompboy.input.InputTrigger
import com.recompboy.input.TurboSpeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputProfileTest {

    @Test
    fun triggerCanonicalizationAndSystemKeyRejection() {
        assertEquals(InputTrigger.TriggerL2, InputTrigger.fromKeyCode(InputTrigger.KEYCODE_BUTTON_L2))
        assertEquals(InputTrigger.TriggerR2, InputTrigger.fromKeyCode(InputTrigger.KEYCODE_BUTTON_R2))
        assertEquals(InputTrigger.TriggerL2, InputTrigger.parse("L2"))
        assertEquals(InputTrigger.TriggerL2, InputTrigger.parse("KEY:104"))
        assertEquals(InputTrigger.TriggerR2, InputTrigger.parse("R2"))
        assertEquals(InputTrigger.TriggerR2, InputTrigger.parse("KEY:105"))

        assertNull(InputTrigger.fromKeyCode(InputTrigger.KEYCODE_UNKNOWN))
        assertNull(InputTrigger.fromKeyCode(InputTrigger.KEYCODE_BACK))
        assertNull(InputTrigger.fromKeyCode(InputTrigger.KEYCODE_HOME))
        assertNull(InputTrigger.fromKeyCode(InputTrigger.KEYCODE_VOLUME_UP))
        assertNull(InputTrigger.fromKeyCode(InputTrigger.KEYCODE_VOLUME_DOWN))
        assertNull(InputTrigger.fromKeyCode(InputTrigger.KEYCODE_POWER))
        assertNull(InputTrigger.fromKeyCode(InputTrigger.KEYCODE_VOLUME_MUTE))
        assertNull(InputTrigger.parse("KEY:4"))
        assertNull(InputTrigger.parse("BOGUS"))

        assertEquals("A", InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_A).displayLabel())
        assertEquals("Select", InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_SELECT).displayLabel())
        assertEquals("L2", InputTrigger.TriggerL2.displayLabel())
        assertEquals("R2", InputTrigger.TriggerR2.displayLabel())
        assertEquals("D-Pad Up", InputTrigger.Key(InputTrigger.KEYCODE_DPAD_UP).displayLabel())
        assertEquals("Key #250", InputTrigger.Key(250).displayLabel())
    }

    @Test
    fun defaultProfileValuesAndChordFormatting() {
        val d = InputProfile.DEFAULT
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_A), d.buttonA)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B), d.buttonB)
        assertNull(d.turboA)
        assertNull(d.turboB)
        assertEquals(TurboSpeed.MEDIUM, d.turboSpeed)
        assertEquals(InputTrigger.TriggerL2, d.directRewind)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_SELECT), d.hotkeyEnable)
        assertEquals("Select + X", d.formatHotkeyChord(HotkeyAction.OPEN_MENU))
        assertEquals("Select + L2", d.formatHotkeyChord(HotkeyAction.REWIND))
        assertEquals("Select + R1", d.formatHotkeyChord(HotkeyAction.QUICK_SAVE))
        assertEquals("Select + L1", d.formatHotkeyChord(HotkeyAction.CYCLE_SCALING))
        assertEquals("Select + R2", d.formatHotkeyChord(HotkeyAction.CYCLE_SHADER))
        assertEquals("Select + Start", d.formatHotkeyChord(HotkeyAction.EXIT_GAME))
    }

    @Test
    fun actionBindingSwapsABAndHandlesTurboConflicts() {
        val keyA = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_A)
        val keyB = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B)
        val keyX = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_X)
        val keyY = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y)

        // Cannot unbind A or B.
        val unbindA = InputProfile.DEFAULT.bindAction(ActionSlot.A, null)
        assertEquals(keyA, unbindA.profile.buttonA)
        assertNotNull(unbindA.notice)

        // Binding A to B's trigger swaps A and B.
        val swapped = InputProfile.DEFAULT.bindAction(ActionSlot.A, keyB)
        assertEquals(keyB, swapped.profile.buttonA)
        assertEquals(keyA, swapped.profile.buttonB)
        assertEquals("Swapped A and B", swapped.notice)

        // Bind Turbo A to X, Turbo B to Y.
        val withTurbo = swapped.profile
            .bindAction(ActionSlot.TURBO_A, keyX).profile
            .bindAction(ActionSlot.TURBO_B, keyY).profile
        assertEquals(keyX, withTurbo.turboA)
        assertEquals(keyY, withTurbo.turboB)

        // Moving Turbo B's trigger into Turbo A clears Turbo B.
        val movedTurbo = withTurbo.bindAction(ActionSlot.TURBO_A, keyY)
        assertEquals(keyY, movedTurbo.profile.turboA)
        assertNull(movedTurbo.profile.turboB)
        assertEquals("Moved from Turbo B", movedTurbo.notice)

        // Trying to assign A's trigger to Turbo B is rejected without altering A.
        val rejected = movedTurbo.profile.bindAction(ActionSlot.TURBO_B, keyB)
        assertEquals(keyB, rejected.profile.buttonA)
        assertNull(rejected.profile.turboB)
        assertNotNull(rejected.notice)

        // Assigning B to Turbo A's trigger moves it from Turbo A.
        val stolenFromTurbo = movedTurbo.profile.bindAction(ActionSlot.B, keyY)
        assertEquals(keyY, stolenFromTurbo.profile.buttonB)
        assertNull(stolenFromTurbo.profile.turboA)
        assertEquals("Moved from Turbo A", stolenFromTurbo.notice)
    }

    @Test
    fun hotkeyConflictRulesRejectEnableMatchAndMoveDuplicates() {
        val keySelect = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_SELECT)
        val keyR1 = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_R1)

        // Reject action == Hotkey Enable.
        val bad = InputProfile.DEFAULT.bindHotkeyAction(HotkeyAction.OPEN_MENU, keySelect)
        assertEquals(InputProfile.DEFAULT, bad.profile)
        assertEquals("Cannot match Hotkey Enable", bad.notice)

        // Assigning R1 (Quick Save) to Open Menu clears Quick Save.
        val moved = InputProfile.DEFAULT.bindHotkeyAction(HotkeyAction.OPEN_MENU, keyR1)
        assertEquals(keyR1, moved.profile.hotkeyBinding(HotkeyAction.OPEN_MENU))
        assertNull(moved.profile.hotkeyBinding(HotkeyAction.QUICK_SAVE))
        assertEquals("Moved from Quick Save (Slot 0)", moved.notice)

        // Changing Hotkey Enable to L2 clears both direct Rewind and hotkey Rewind (both were L2).
        val newEnable = moved.profile.bindHotkeyEnable(InputTrigger.TriggerL2)
        assertEquals(InputTrigger.TriggerL2, newEnable.profile.hotkeyEnable)
        assertNull(newEnable.profile.directRewind)
        assertNull(newEnable.profile.hotkeyBinding(HotkeyAction.REWIND))
        assertNotNull(newEnable.notice)

        // Direct Rewind conflict rules: reject A/B/Hotkey Enable, move from Turbo, allow Clear.
        val rejectA = InputProfile.DEFAULT.bindDirectRewind(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_A))
        assertEquals(InputTrigger.TriggerL2, rejectA.profile.directRewind)
        assertNotNull(rejectA.notice)

        val rejectEnable = InputProfile.DEFAULT.bindDirectRewind(keySelect)
        assertEquals(InputTrigger.TriggerL2, rejectEnable.profile.directRewind)
        assertEquals("Cannot match Hotkey Enable", rejectEnable.notice)

        val withTurboY = InputProfile.DEFAULT
            .bindAction(ActionSlot.TURBO_A, InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y)).profile
        val movedFromTurbo = withTurboY.bindDirectRewind(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y))
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y), movedFromTurbo.profile.directRewind)
        assertNull(movedFromTurbo.profile.turboA)
        assertEquals("Moved from Turbo A", movedFromTurbo.notice)

        val clearedDirect = movedFromTurbo.profile.bindDirectRewind(null).profile
        assertNull(clearedDirect.directRewind)

        // Rebinding Turbo A to L2 clears default direct Rewind.
        val turboStoleL2 = InputProfile.DEFAULT.bindAction(ActionSlot.TURBO_A, InputTrigger.TriggerL2)
        assertEquals(InputTrigger.TriggerL2, turboStoleL2.profile.turboA)
        assertNull(turboStoleL2.profile.directRewind)
        assertEquals("Moved from Direct Rewind", turboStoleL2.notice)

        // Clearing Hotkey Enable updates chord display.
        val disabled = newEnable.profile.bindHotkeyEnable(null).profile
        assertNull(disabled.hotkeyEnable)
        assertEquals("Enable key not set", disabled.formatHotkeyChord(HotkeyAction.OPEN_MENU))
    }

    @Test
    fun jsonRoundTripAndCorruptRecovery() {
        val custom = InputProfile.DEFAULT
            .bindAction(ActionSlot.A, InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B)).profile
            .bindAction(ActionSlot.TURBO_A, InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_X)).profile
            .bindAction(ActionSlot.TURBO_B, InputTrigger.TriggerR2).profile
            .withTurboSpeed(TurboSpeed.FAST)
            .bindHotkeyEnable(InputTrigger.TriggerL2).profile
            .bindHotkeyAction(HotkeyAction.REWIND, InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y)).profile
            .bindHotkeyAction(HotkeyAction.CYCLE_SHADER, null).profile

        val json = custom.toJsonString()
        val restored = InputProfile.fromJsonString(json)
        assertEquals(custom, restored)

        // Corrupt / empty / truncated JSON recovers cleanly to defaults.
        assertEquals(InputProfile.DEFAULT, InputProfile.fromJsonString(null))
        assertEquals(InputProfile.DEFAULT, InputProfile.fromJsonString(""))
        assertEquals(InputProfile.DEFAULT, InputProfile.fromJsonString("{not valid json"))
        assertEquals(InputProfile.DEFAULT, InputProfile.fromJsonString("[]"))

        // Partial JSON with unknown keys and conflicting values sanitizes cleanly.
        val partial = """{"version":1,"unknown":{"nested":[1,2]},"button_a":"KEY:97","button_b":"KEY:97","turbo_speed":"slow","direct_rewind":null,"hotkey_enable":"L2","hotkey_rewind":"L2"}"""
        val recovered = InputProfile.fromJsonString(partial)
        assertEquals(InputProfile.DEFAULT_BUTTON_A, recovered.buttonA)
        assertEquals(InputProfile.DEFAULT_BUTTON_B, recovered.buttonB)
        assertEquals(TurboSpeed.SLOW, recovered.turboSpeed)
        assertNull(recovered.directRewind)
        assertEquals(InputTrigger.TriggerL2, recovered.hotkeyEnable)
        assertNull(recovered.hotkeyBinding(HotkeyAction.REWIND))
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_R1), recovered.hotkeyBinding(HotkeyAction.QUICK_SAVE))

        // Legacy saved JSON missing direct_rewind falls back to default L2.
        val legacy = """{"version":1,"button_a":"KEY:96","button_b":"KEY:97","hotkey_enable":"KEY:109"}"""
        assertEquals(InputTrigger.TriggerL2, InputProfile.fromJsonString(legacy).directRewind)
    }

    // 16.06: Fast-forward config, conflicts, and Milestone 15 JSON migration

    @Test
    fun fastForwardDefaultsAndEnumFallbacks() {
        val d = InputProfile.DEFAULT
        assertEquals(InputTrigger.TriggerR2, d.directFastForward)
        assertEquals(FastForwardSpeed.X3, d.fastForwardSpeed)
        assertEquals(FastForwardMode.HOLD, d.fastForwardMode)
        assertEquals(FastForwardAudioMode.MUTE, d.fastForwardAudio)
        assertTrue(d.showFastForwardIndicator)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y), d.hotkeyBinding(HotkeyAction.FAST_FORWARD))
        assertEquals("Select + Y", d.formatHotkeyChord(HotkeyAction.FAST_FORWARD))

        // Speed table: exact rational percent passed to native code (0 = uncapped).
        assertEquals(150, FastForwardSpeed.X1_5.speedPercent)
        assertEquals(200, FastForwardSpeed.X2.speedPercent)
        assertEquals(300, FastForwardSpeed.X3.speedPercent)
        assertEquals(400, FastForwardSpeed.X4.speedPercent)
        assertEquals(800, FastForwardSpeed.X8.speedPercent)
        assertEquals(0, FastForwardSpeed.MAX.speedPercent)
        assertEquals("Max (Uncapped)", FastForwardSpeed.MAX.label)
        assertEquals("MAX", FastForwardSpeed.MAX.badgeLabel)
        assertEquals("3×", FastForwardSpeed.X3.badgeLabel)
        assertEquals("1.5×", FastForwardSpeed.X1_5.badgeLabel)

        // fromKey fallbacks for missing / malformed keys.
        assertEquals(FastForwardSpeed.X3, FastForwardSpeed.fromKey(null))
        assertEquals(FastForwardSpeed.X3, FastForwardSpeed.fromKey("bogus"))
        assertEquals(FastForwardSpeed.X1_5, FastForwardSpeed.fromKey("1.5x"))
        assertEquals(FastForwardSpeed.X8, FastForwardSpeed.fromKey("8x"))
        assertEquals(FastForwardSpeed.MAX, FastForwardSpeed.fromKey("max"))
        assertEquals(FastForwardMode.HOLD, FastForwardMode.fromKey(null))
        assertEquals(FastForwardMode.HOLD, FastForwardMode.fromKey("bogus"))
        assertEquals(FastForwardMode.TOGGLE, FastForwardMode.fromKey("toggle"))
        assertEquals(FastForwardAudioMode.MUTE, FastForwardAudioMode.fromKey(null))
        assertEquals(FastForwardAudioMode.MUTE, FastForwardAudioMode.fromKey("bogus"))
        assertEquals(FastForwardAudioMode.PITCHED, FastForwardAudioMode.fromKey("pitched"))

        // JNI constants (NativeEngine.FAST_FORWARD_AUDIO_MUTE / _PITCHED).
        assertEquals(0, FastForwardAudioMode.MUTE.nativeMode)
        assertEquals(1, FastForwardAudioMode.PITCHED.nativeMode)
    }

    @Test
    fun fastForwardMutatorsAndJsonRoundTrip() {
        val custom = InputProfile.DEFAULT
            .withFastForwardSpeed(FastForwardSpeed.MAX)
            .withFastForwardMode(FastForwardMode.TOGGLE)
            .withFastForwardAudio(FastForwardAudioMode.PITCHED)
            .withShowFastForwardIndicator(false)
            .bindDirectFastForward(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_X)).profile

        assertEquals(FastForwardSpeed.MAX, custom.fastForwardSpeed)
        assertEquals(FastForwardMode.TOGGLE, custom.fastForwardMode)
        assertEquals(FastForwardAudioMode.PITCHED, custom.fastForwardAudio)
        assertFalse(custom.showFastForwardIndicator)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_X), custom.directFastForward)
        assertEquals(custom, InputProfile.fromJsonString(custom.toJsonString()))

        // Round-trip every speed/mode/audio/indicator combination.
        for (speed in FastForwardSpeed.entries) {
            for (mode in FastForwardMode.entries) {
                for (audio in FastForwardAudioMode.entries) {
                    for (indicator in listOf(true, false)) {
                        val p = InputProfile.DEFAULT
                            .withFastForwardSpeed(speed)
                            .withFastForwardMode(mode)
                            .withFastForwardAudio(audio)
                            .withShowFastForwardIndicator(indicator)
                        assertEquals(p, InputProfile.fromJsonString(p.toJsonString()))
                    }
                }
            }
        }

        // Rebinding to the current trigger is a no-op; clearing works; sharing a
        // hotkey trigger (default R2 with Cycle Shader) is allowed.
        val same = InputProfile.DEFAULT.bindDirectFastForward(InputTrigger.TriggerR2)
        assertEquals(InputProfile.DEFAULT, same.profile)
        assertNull(same.notice)
        assertNull(InputProfile.DEFAULT.bindDirectFastForward(null).profile.directFastForward)
        val shared = InputProfile.DEFAULT.bindDirectFastForward(InputTrigger.TriggerR2)
        assertEquals(InputTrigger.TriggerR2, shared.profile.directFastForward)
        assertEquals(InputTrigger.TriggerR2, shared.profile.hotkeyBinding(HotkeyAction.CYCLE_SHADER))
    }

    @Test
    fun bindDirectFastForwardConflictRules() {
        val keyA = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_A)
        val keyB = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B)
        val keySelect = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_SELECT)
        val keyX = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_X)
        val keyY = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y)

        // Reject A, B, and Hotkey Enable with clear notices.
        val rejectA = InputProfile.DEFAULT.bindDirectFastForward(keyA)
        assertEquals(InputTrigger.TriggerR2, rejectA.profile.directFastForward)
        assertEquals("A uses A — rebind A first", rejectA.notice)

        val rejectB = InputProfile.DEFAULT.bindDirectFastForward(keyB)
        assertEquals(InputTrigger.TriggerR2, rejectB.profile.directFastForward)
        assertEquals("B uses B — rebind B first", rejectB.notice)

        val rejectEnable = InputProfile.DEFAULT.bindDirectFastForward(keySelect)
        assertEquals(InputTrigger.TriggerR2, rejectEnable.profile.directFastForward)
        assertEquals("Cannot match Hotkey Enable", rejectEnable.notice)

        // Move away from Turbo A.
        val withTurboA = InputProfile.DEFAULT.bindAction(ActionSlot.TURBO_A, keyX).profile
        val fromTurboA = withTurboA.bindDirectFastForward(keyX)
        assertEquals(keyX, fromTurboA.profile.directFastForward)
        assertNull(fromTurboA.profile.turboA)
        assertEquals("Moved from Turbo A", fromTurboA.notice)

        // Move away from Turbo B.
        val withTurboB = InputProfile.DEFAULT.bindAction(ActionSlot.TURBO_B, keyY).profile
        val fromTurboB = withTurboB.bindDirectFastForward(keyY)
        assertEquals(keyY, fromTurboB.profile.directFastForward)
        assertNull(fromTurboB.profile.turboB)
        assertEquals("Moved from Turbo B", fromTurboB.notice)

        // Move away from Direct Rewind (L2).
        val fromRewind = InputProfile.DEFAULT.bindDirectFastForward(InputTrigger.TriggerL2)
        assertEquals(InputTrigger.TriggerL2, fromRewind.profile.directFastForward)
        assertNull(fromRewind.profile.directRewind)
        assertEquals("Moved from Rewind (Direct)", fromRewind.notice)
    }

    @Test
    fun existingMutatorsClearDirectFastForwardOnConflict() {
        val keyR2 = InputTrigger.TriggerR2

        // bindAction taking R2 clears direct fast forward.
        val turboStoleR2 = InputProfile.DEFAULT.bindAction(ActionSlot.TURBO_A, keyR2)
        assertEquals(keyR2, turboStoleR2.profile.turboA)
        assertNull(turboStoleR2.profile.directFastForward)
        assertEquals("Moved from Fast Forward (Direct)", turboStoleR2.notice)

        // bindDirectRewind taking R2 clears direct fast forward.
        val rewindStoleR2 = InputProfile.DEFAULT.bindDirectRewind(keyR2)
        assertEquals(keyR2, rewindStoleR2.profile.directRewind)
        assertNull(rewindStoleR2.profile.directFastForward)
        assertEquals("Moved from Fast Forward (Direct)", rewindStoleR2.notice)

        // bindHotkeyEnable taking R2 clears direct fast forward and the Cycle Shader hotkey.
        val enableStoleR2 = InputProfile.DEFAULT.bindHotkeyEnable(keyR2)
        assertEquals(keyR2, enableStoleR2.profile.hotkeyEnable)
        assertNull(enableStoleR2.profile.directFastForward)
        assertNull(enableStoleR2.profile.hotkeyBinding(HotkeyAction.CYCLE_SHADER))
        assertEquals("Cleared Fast Forward (Direct), Cycle Shader (matched Hotkey Enable)", enableStoleR2.notice)

        // A hand-built profile with both direct slots on R2 clears both.
        val bothOnR2 = InputProfile.DEFAULT.copy(directRewind = keyR2, directFastForward = keyR2)
        val stolen = bothOnR2.bindAction(ActionSlot.TURBO_B, keyR2)
        assertNull(stolen.profile.directRewind)
        assertNull(stolen.profile.directFastForward)
        assertEquals("Moved from Direct Rewind, Fast Forward (Direct)", stolen.notice)
    }

    @Test
    fun milestone15JsonMigrationPreservesCustomBindings() {
        // A Milestone 15 profile with custom Turbo B = R2 and custom Rewind hotkey = Y,
        // missing all fast-forward keys.
        val m15 = """{"version":1,"button_a":"KEY:96","button_b":"KEY:97","turbo_a":null,"turbo_b":"R2","turbo_speed":"medium","direct_rewind":"L2","hotkey_enable":"KEY:109","hotkey_open_menu":"KEY:99","hotkey_rewind":"KEY:100","hotkey_quick_save":"KEY:103","hotkey_cycle_scaling":"KEY:102","hotkey_cycle_shader":null,"hotkey_exit_game":"KEY:108"}"""
        val migrated = InputProfile.fromJsonString(m15)

        // Existing custom bindings preserved.
        assertEquals(InputTrigger.TriggerR2, migrated.turboB)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y), migrated.hotkeyBinding(HotkeyAction.REWIND))
        assertEquals(InputTrigger.TriggerL2, migrated.directRewind)

        // Default direct fast forward (R2) collides with custom Turbo B -> sanitized to null.
        assertNull(migrated.directFastForward)
        // Default fast-forward hotkey (Y) collides with custom Rewind hotkey -> sanitized to null.
        assertNull(migrated.hotkeyBinding(HotkeyAction.FAST_FORWARD))

        // Fast-forward settings adopt defaults.
        assertEquals(FastForwardSpeed.X3, migrated.fastForwardSpeed)
        assertEquals(FastForwardMode.HOLD, migrated.fastForwardMode)
        assertEquals(FastForwardAudioMode.MUTE, migrated.fastForwardAudio)
        assertTrue(migrated.showFastForwardIndicator)

        // Custom Cycle Shader = Y: fast-forward hotkey sanitizes, shader preserved, R2 free.
        val m15ShaderY = """{"version":1,"button_a":"KEY:96","button_b":"KEY:97","turbo_a":null,"turbo_b":null,"turbo_speed":"medium","direct_rewind":"L2","hotkey_enable":"KEY:109","hotkey_open_menu":"KEY:99","hotkey_rewind":"L2","hotkey_quick_save":"KEY:103","hotkey_cycle_scaling":"KEY:102","hotkey_cycle_shader":"KEY:100","hotkey_exit_game":"KEY:108"}"""
        val migrated2 = InputProfile.fromJsonString(m15ShaderY)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y), migrated2.hotkeyBinding(HotkeyAction.CYCLE_SHADER))
        assertNull(migrated2.hotkeyBinding(HotkeyAction.FAST_FORWARD))
        assertEquals(InputTrigger.TriggerR2, migrated2.directFastForward)

        // Custom Direct Rewind = R2: direct fast forward sanitizes, rewind preserved.
        val m15RewindR2 = """{"version":1,"button_a":"KEY:96","button_b":"KEY:97","turbo_a":null,"turbo_b":null,"turbo_speed":"medium","direct_rewind":"R2","hotkey_enable":"KEY:109","hotkey_open_menu":"KEY:99","hotkey_rewind":"L2","hotkey_quick_save":"KEY:103","hotkey_cycle_scaling":"KEY:102","hotkey_cycle_shader":null,"hotkey_exit_game":"KEY:108"}"""
        val migrated3 = InputProfile.fromJsonString(m15RewindR2)
        assertEquals(InputTrigger.TriggerR2, migrated3.directRewind)
        assertNull(migrated3.directFastForward)

        // Hotkey Enable = Y: fast-forward hotkey sanitizes; direct fast forward R2 stays free.
        val m15EnableY = """{"version":1,"button_a":"KEY:96","button_b":"KEY:97","turbo_a":null,"turbo_b":null,"turbo_speed":"medium","direct_rewind":"L2","hotkey_enable":"KEY:100","hotkey_open_menu":"KEY:99","hotkey_rewind":"L2","hotkey_quick_save":"KEY:103","hotkey_cycle_scaling":"KEY:102","hotkey_cycle_shader":"R2","hotkey_exit_game":"KEY:108"}"""
        val migrated4 = InputProfile.fromJsonString(m15EnableY)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y), migrated4.hotkeyEnable)
        assertNull(migrated4.hotkeyBinding(HotkeyAction.FAST_FORWARD))
        assertEquals(InputTrigger.TriggerR2, migrated4.directFastForward)
    }

    @Test
    fun fastForwardJsonFieldCorruptionRecovery() {
        // Missing fast-forward keys -> defaults.
        val legacy = """{"version":1,"button_a":"KEY:96","button_b":"KEY:97","hotkey_enable":"KEY:109"}"""
        val legacyProfile = InputProfile.fromJsonString(legacy)
        assertEquals(FastForwardSpeed.X3, legacyProfile.fastForwardSpeed)
        assertEquals(FastForwardMode.HOLD, legacyProfile.fastForwardMode)
        assertEquals(FastForwardAudioMode.MUTE, legacyProfile.fastForwardAudio)
        assertTrue(legacyProfile.showFastForwardIndicator)
        assertEquals(InputTrigger.TriggerR2, legacyProfile.directFastForward)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y), legacyProfile.hotkeyBinding(HotkeyAction.FAST_FORWARD))

        // Malformed speed/mode/audio/indicator fall back independently to defaults.
        val malformed = """{"version":1,"fast_forward_speed":"bogus","fast_forward_mode":123,"fast_forward_audio":null,"fast_forward_indicator":"yes"}"""
        val recovered = InputProfile.fromJsonString(malformed)
        assertEquals(FastForwardSpeed.X3, recovered.fastForwardSpeed)
        assertEquals(FastForwardMode.HOLD, recovered.fastForwardMode)
        assertEquals(FastForwardAudioMode.MUTE, recovered.fastForwardAudio)
        assertTrue(recovered.showFastForwardIndicator)

        // Boolean and string indicator forms parse cleanly.
        assertFalse(InputProfile.fromJsonString("""{"fast_forward_indicator":false}""").showFastForwardIndicator)
        assertFalse(InputProfile.fromJsonString("""{"fast_forward_indicator":"false"}""").showFastForwardIndicator)
        assertTrue(InputProfile.fromJsonString("""{"fast_forward_indicator":true}""").showFastForwardIndicator)
        assertTrue(InputProfile.fromJsonString("""{"fast_forward_indicator":"true"}""").showFastForwardIndicator)

        // Malformed direct_fast_forward token falls back to default R2 (no collisions here).
        assertEquals(
            InputTrigger.TriggerR2,
            InputProfile.fromJsonString("""{"version":1,"direct_fast_forward":"BOGUS"}""").directFastForward
        )

        // Explicit null direct_fast_forward clears the slot.
        assertNull(InputProfile.fromJsonString("""{"version":1,"direct_fast_forward":null}""").directFastForward)

        // Valid explicit values round-trip.
        val explicit = """{"version":1,"direct_fast_forward":"KEY:51","fast_forward_speed":"8x","fast_forward_mode":"toggle","fast_forward_audio":"pitched","fast_forward_indicator":false}"""
        val parsed = InputProfile.fromJsonString(explicit)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_W), parsed.directFastForward)
        assertEquals(FastForwardSpeed.X8, parsed.fastForwardSpeed)
        assertEquals(FastForwardMode.TOGGLE, parsed.fastForwardMode)
        assertEquals(FastForwardAudioMode.PITCHED, parsed.fastForwardAudio)
        assertFalse(parsed.showFastForwardIndicator)
    }

    // 21.09: Guide hotkey default, backward-compatible migration, and Direct Guide shortcut

    @Test
    fun guideHotkeyDefaultMigrationAndDirectGuideConflicts() {
        val d = InputProfile.DEFAULT
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B), d.hotkeyBinding(HotkeyAction.GUIDE))
        assertEquals("Select + B", d.formatHotkeyChord(HotkeyAction.GUIDE))
        assertNull(d.directGuide)

        // Legacy M15/M16 JSON missing hotkey_guide adopts Select + B automatically when B is free.
        val legacyFree = """{"version":1,"button_a":"KEY:96","button_b":"KEY:97","hotkey_enable":"KEY:109"}"""
        val migratedFree = InputProfile.fromJsonString(legacyFree)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B), migratedFree.hotkeyBinding(HotkeyAction.GUIDE))
        assertNull(migratedFree.directGuide)

        // Legacy JSON where user already mapped B to OPEN_MENU must NOT clobber OPEN_MENU.
        val legacyCustomB = """{"version":1,"hotkey_enable":"KEY:109","hotkey_open_menu":"KEY:97"}"""
        val migratedCustomB = InputProfile.fromJsonString(legacyCustomB)
        assertEquals(InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B), migratedCustomB.hotkeyBinding(HotkeyAction.OPEN_MENU))
        assertNull(migratedCustomB.hotkeyBinding(HotkeyAction.GUIDE))

        // Direct Guide conflict rules: rejects A, B, Hotkey Enable; moves from Turbo / Direct shortcuts.
        val keyA = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_A)
        val keyB = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B)
        val keySelect = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_SELECT)
        val keyL3 = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_THUMBL)

        assertNull(d.bindDirectGuide(keyA).profile.directGuide)
        assertNull(d.bindDirectGuide(keyB).profile.directGuide)
        assertNull(d.bindDirectGuide(keySelect).profile.directGuide)

        val boundL3 = d.bindDirectGuide(keyL3).profile
        assertEquals(keyL3, boundL3.directGuide)
        assertEquals(boundL3, InputProfile.fromJsonString(boundL3.toJsonString()))

        val stoleRewind = boundL3.bindDirectGuide(InputTrigger.TriggerL2)
        assertEquals(InputTrigger.TriggerL2, stoleRewind.profile.directGuide)
        assertNull(stoleRewind.profile.directRewind)
        assertEquals("Moved from Rewind (Direct)", stoleRewind.notice)

        val clearedByEnable = stoleRewind.profile.bindHotkeyEnable(InputTrigger.TriggerL2)
        assertNull(clearedByEnable.profile.directGuide)
    }
}

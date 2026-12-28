package com.recompboy.input

enum class ActionSlot(val label: String) {
    A("A"),
    B("B"),
    TURBO_A("Turbo A"),
    TURBO_B("Turbo B")
}

enum class HotkeyAction(val key: String, val label: String) {
    OPEN_MENU("open_menu", "Open Menu"),
    REWIND("rewind", "Rewind"),
    QUICK_SAVE("quick_save", "Quick Save (Slot 0)"),
    CYCLE_SCALING("cycle_scaling", "Cycle Scaling"),
    CYCLE_SHADER("cycle_shader", "Cycle Shader"),
    EXIT_GAME("exit_game", "Exit Game"),
    // Declared last so backward-compatible migration never clobbers an existing
    // custom binding that already occupies the default Fast Forward (Y) or Guide (B) trigger.
    FAST_FORWARD("fast_forward", "Fast Forward"),
    GUIDE("guide", "Guide Reader")
}

enum class TurboSpeed(val key: String, val halfPeriodFrames: Int, val label: String) {
    SLOW("slow", 5, "Slow (~6 Hz)"),
    MEDIUM("medium", 3, "Medium (~10 Hz)"),
    FAST("fast", 2, "Fast (~15 Hz)");

    companion object {
        fun fromKey(key: String?): TurboSpeed =
            entries.firstOrNull { it.key == key } ?: MEDIUM
    }
}

/**
 * Selectable fast-forward speed cap. [speedPercent] is the exact rational target
 * passed to native code (`0` = uncapped Max, `100` = normal 1x, `[150, 1000]`
 * = 1.5x..10x). [badgeLabel] is the compact on-screen indicator text.
 */
enum class FastForwardSpeed(val key: String, val speedPercent: Int, val label: String, val badgeLabel: String) {
    X1_5("1.5x", 150, "1.5×", "1.5×"),
    X2("2x", 200, "2×", "2×"),
    X3("3x", 300, "3×", "3×"),
    X4("4x", 400, "4×", "4×"),
    X8("8x", 800, "8×", "8×"),
    MAX("max", 0, "Max (Uncapped)", "MAX");

    companion object {
        fun fromKey(key: String?): FastForwardSpeed =
            entries.firstOrNull { it.key == key } ?: X3
    }
}

/** Fast-forward activation mode: activate while held, or latch with a toggle. */
enum class FastForwardMode(val key: String, val label: String) {
    HOLD("hold", "Hold"),
    TOGGLE("toggle", "Toggle");

    companion object {
        fun fromKey(key: String?): FastForwardMode =
            entries.firstOrNull { it.key == key } ?: HOLD
    }
}

/**
 * Fast-forward audio behavior. [nativeMode] matches the JNI constants in
 * `NativeEngine` (`FAST_FORWARD_AUDIO_MUTE = 0`, `FAST_FORWARD_AUDIO_PITCHED = 1`);
 * pitched audio is automatically muted at `FastForwardSpeed.MAX`.
 */
enum class FastForwardAudioMode(val key: String, val nativeMode: Int, val label: String) {
    MUTE("mute", 0, "Mute"),
    PITCHED("pitched", 1, "Audio on (pitched)");

    companion object {
        fun fromKey(key: String?): FastForwardAudioMode =
            entries.firstOrNull { it.key == key } ?: MUTE
    }
}

data class ProfileUpdate(
    val profile: InputProfile,
    val notice: String? = null
)

/**
 * Immutable user input customization profile covering Game Boy action buttons,
 * turbo buttons + speed, Hotkey Enable modifier, seven combination hotkeys,
 * and configurable fast-forward (direct trigger, speed, Hold/Toggle mode,
 * audio behavior, and on-screen indicator).
 *
 * Uses a pure-Kotlin JSON codec so serialization and recovery tests run on the
 * standard JVM without Android's stubbed org.json runtime.
 */
data class InputProfile(
    val buttonA: InputTrigger = DEFAULT_BUTTON_A,
    val buttonB: InputTrigger = DEFAULT_BUTTON_B,
    val turboA: InputTrigger? = null,
    val turboB: InputTrigger? = null,
    val turboSpeed: TurboSpeed = TurboSpeed.MEDIUM,
    val directRewind: InputTrigger? = DEFAULT_DIRECT_REWIND,
    val hotkeyEnable: InputTrigger? = DEFAULT_HOTKEY_ENABLE,
    val hotkeys: Map<HotkeyAction, InputTrigger?> = DEFAULT_HOTKEYS,
    val directFastForward: InputTrigger? = DEFAULT_DIRECT_FAST_FORWARD,
    val directGuide: InputTrigger? = null,
    val fastForwardSpeed: FastForwardSpeed = FastForwardSpeed.X3,
    val fastForwardMode: FastForwardMode = FastForwardMode.HOLD,
    val fastForwardAudio: FastForwardAudioMode = FastForwardAudioMode.MUTE,
    val showFastForwardIndicator: Boolean = true
) {

    fun actionBinding(slot: ActionSlot): InputTrigger? = when (slot) {
        ActionSlot.A -> buttonA
        ActionSlot.B -> buttonB
        ActionSlot.TURBO_A -> turboA
        ActionSlot.TURBO_B -> turboB
    }

    fun hotkeyBinding(action: HotkeyAction): InputTrigger? = hotkeys[action]

    fun formatHotkeyChord(action: HotkeyAction): String {
        val enable = hotkeyEnable ?: return "Enable key not set"
        val key = hotkeys[action] ?: return "Unbound"
        return "${enable.displayLabel()} + ${key.displayLabel()}"
    }

    fun withTurboSpeed(speed: TurboSpeed): InputProfile = copy(turboSpeed = speed)

    fun withFastForwardSpeed(speed: FastForwardSpeed): InputProfile = copy(fastForwardSpeed = speed)

    fun withFastForwardMode(mode: FastForwardMode): InputProfile = copy(fastForwardMode = mode)

    fun withFastForwardAudio(audio: FastForwardAudioMode): InputProfile = copy(fastForwardAudio = audio)

    fun withShowFastForwardIndicator(show: Boolean): InputProfile = copy(showFastForwardIndicator = show)

    /**
     * Rebinds an action or turbo slot with smart conflict resolution:
     * - A and B cannot be cleared; binding A to B's trigger (or vice versa) swaps them.
     * - Binding A or B to a trigger currently on Turbo A/B moves it and clears that turbo slot.
     * - Binding Turbo A/B to A or B's trigger is rejected so A/B is never left unbound.
     * - Binding Turbo A to Turbo B's trigger (or vice versa) moves it from the other turbo slot.
     */
    fun bindAction(slot: ActionSlot, trigger: InputTrigger?): ProfileUpdate {
        if (trigger == null) {
            return when (slot) {
                ActionSlot.A, ActionSlot.B ->
                    ProfileUpdate(this, "${slot.label} cannot be unbound")
                ActionSlot.TURBO_A ->
                    ProfileUpdate(copy(turboA = null))
                ActionSlot.TURBO_B ->
                    ProfileUpdate(copy(turboB = null))
            }
        }

        if (actionBinding(slot) == trigger) {
            return ProfileUpdate(this)
        }

        val conflicting = ActionSlot.entries.firstOrNull { it != slot && actionBinding(it) == trigger }
        val clearedDirectRewind = (directRewind == trigger)
        val clearedDirectFastForward = (directFastForward == trigger)
        val clearedDirectGuide = (directGuide == trigger)
        val base = copy(
            directRewind = if (clearedDirectRewind) null else directRewind,
            directFastForward = if (clearedDirectFastForward) null else directFastForward,
            directGuide = if (clearedDirectGuide) null else directGuide
        )
        fun withClearedNotice(primaryNotice: String?): String? {
            val cleared = mutableListOf<String>()
            if (clearedDirectRewind) cleared.add("Direct Rewind")
            if (clearedDirectFastForward) cleared.add("Fast Forward (Direct)")
            if (clearedDirectGuide) cleared.add("Guide (Direct)")
            if (cleared.isEmpty()) return primaryNotice
            val joined = cleared.joinToString(", ")
            return if (primaryNotice != null) "$primaryNotice (cleared $joined)" else "Moved from $joined"
        }
        return when (slot) {
            ActionSlot.A -> when (conflicting) {
                ActionSlot.B -> ProfileUpdate(
                    base.copy(buttonA = trigger, buttonB = buttonA),
                    withClearedNotice("Swapped A and B")
                )
                ActionSlot.TURBO_A -> ProfileUpdate(
                    base.copy(buttonA = trigger, turboA = null),
                    withClearedNotice("Moved from Turbo A")
                )
                ActionSlot.TURBO_B -> ProfileUpdate(
                    base.copy(buttonA = trigger, turboB = null),
                    withClearedNotice("Moved from Turbo B")
                )
                else -> ProfileUpdate(base.copy(buttonA = trigger), withClearedNotice(null))
            }

            ActionSlot.B -> when (conflicting) {
                ActionSlot.A -> ProfileUpdate(
                    base.copy(buttonB = trigger, buttonA = buttonB),
                    withClearedNotice("Swapped A and B")
                )
                ActionSlot.TURBO_A -> ProfileUpdate(
                    base.copy(buttonB = trigger, turboA = null),
                    withClearedNotice("Moved from Turbo A")
                )
                ActionSlot.TURBO_B -> ProfileUpdate(
                    base.copy(buttonB = trigger, turboB = null),
                    withClearedNotice("Moved from Turbo B")
                )
                else -> ProfileUpdate(base.copy(buttonB = trigger), withClearedNotice(null))
            }

            ActionSlot.TURBO_A -> when (conflicting) {
                ActionSlot.A, ActionSlot.B -> ProfileUpdate(
                    this,
                    "${conflicting.label} uses ${trigger.displayLabel()} — rebind ${conflicting.label} first"
                )
                ActionSlot.TURBO_B -> ProfileUpdate(
                    base.copy(turboA = trigger, turboB = null),
                    withClearedNotice("Moved from Turbo B")
                )
                else -> ProfileUpdate(base.copy(turboA = trigger), withClearedNotice(null))
            }

            ActionSlot.TURBO_B -> when (conflicting) {
                ActionSlot.A, ActionSlot.B -> ProfileUpdate(
                    this,
                    "${conflicting.label} uses ${trigger.displayLabel()} — rebind ${conflicting.label} first"
                )
                ActionSlot.TURBO_A -> ProfileUpdate(
                    base.copy(turboB = trigger, turboA = null),
                    withClearedNotice("Moved from Turbo A")
                )
                else -> ProfileUpdate(base.copy(turboB = trigger), withClearedNotice(null))
            }
        }
    }

    /**
     * Rebinds the optional single-button direct Rewind shortcut (no Hotkey Enable required).
     * Rejects collisions with A, B, or Hotkey Enable; moves away from Turbo A/B and
     * Direct Fast Forward if needed.
     */
    fun bindDirectRewind(trigger: InputTrigger?): ProfileUpdate {
        if (trigger == directRewind) return ProfileUpdate(this)
        if (trigger == null) {
            return ProfileUpdate(copy(directRewind = null))
        }
        if (trigger == buttonA) {
            return ProfileUpdate(this, "A uses ${trigger.displayLabel()} — rebind A first")
        }
        if (trigger == buttonB) {
            return ProfileUpdate(this, "B uses ${trigger.displayLabel()} — rebind B first")
        }
        if (trigger == hotkeyEnable) {
            return ProfileUpdate(this, "Cannot match Hotkey Enable")
        }
        val clearedFastForward = (directFastForward == trigger)
        val clearedGuide = (directGuide == trigger)
        val base = copy(
            directFastForward = if (clearedFastForward) null else directFastForward,
            directGuide = if (clearedGuide) null else directGuide
        )
        fun withDirectNotice(primaryNotice: String?): String? {
            val cleared = mutableListOf<String>()
            if (clearedFastForward) cleared.add("Fast Forward (Direct)")
            if (clearedGuide) cleared.add("Guide (Direct)")
            if (cleared.isEmpty()) return primaryNotice
            val joined = cleared.joinToString(", ")
            return if (primaryNotice != null) "$primaryNotice (cleared $joined)" else "Moved from $joined"
        }
        return when (trigger) {
            turboA -> ProfileUpdate(
                base.copy(directRewind = trigger, turboA = null),
                withDirectNotice("Moved from Turbo A")
            )
            turboB -> ProfileUpdate(
                base.copy(directRewind = trigger, turboB = null),
                withDirectNotice("Moved from Turbo B")
            )
            else -> ProfileUpdate(base.copy(directRewind = trigger), withDirectNotice(null))
        }
    }

    /**
     * Rebinds the optional single-button direct Fast Forward shortcut (no Hotkey Enable required).
     * Rejects collisions with A, B, or Hotkey Enable; moves away from Turbo A/B, Direct Rewind,
     * or Direct Guide if needed. May share a trigger with a combination hotkey action (for example
     * the default R2 shared with Cycle Shader), just like Direct Rewind shares L2 with
     * the Rewind hotkey.
     */
    fun bindDirectFastForward(trigger: InputTrigger?): ProfileUpdate {
        if (trigger == directFastForward) return ProfileUpdate(this)
        if (trigger == null) {
            return ProfileUpdate(copy(directFastForward = null))
        }
        if (trigger == buttonA) {
            return ProfileUpdate(this, "A uses ${trigger.displayLabel()} — rebind A first")
        }
        if (trigger == buttonB) {
            return ProfileUpdate(this, "B uses ${trigger.displayLabel()} — rebind B first")
        }
        if (trigger == hotkeyEnable) {
            return ProfileUpdate(this, "Cannot match Hotkey Enable")
        }
        val clearedGuide = (directGuide == trigger)
        val base = if (clearedGuide) copy(directGuide = null) else this
        fun withGuideNotice(primaryNotice: String?): String? = when {
            primaryNotice != null && clearedGuide -> "$primaryNotice (cleared Guide (Direct))"
            primaryNotice != null -> primaryNotice
            clearedGuide -> "Moved from Guide (Direct)"
            else -> null
        }
        return when (trigger) {
            turboA -> ProfileUpdate(base.copy(directFastForward = trigger, turboA = null), withGuideNotice("Moved from Turbo A"))
            turboB -> ProfileUpdate(base.copy(directFastForward = trigger, turboB = null), withGuideNotice("Moved from Turbo B"))
            directRewind -> ProfileUpdate(base.copy(directFastForward = trigger, directRewind = null), withGuideNotice("Moved from Rewind (Direct)"))
            else -> ProfileUpdate(base.copy(directFastForward = trigger), withGuideNotice(null))
        }
    }

    /**
     * Rebinds the optional single-button direct Guide Reader shortcut (no Hotkey Enable required).
     * Rejects collisions with A, B, or Hotkey Enable; moves away from Turbo A/B, Direct Rewind,
     * or Direct Fast Forward if needed.
     */
    fun bindDirectGuide(trigger: InputTrigger?): ProfileUpdate {
        if (trigger == directGuide) return ProfileUpdate(this)
        if (trigger == null) {
            return ProfileUpdate(copy(directGuide = null))
        }
        if (trigger == buttonA) {
            return ProfileUpdate(this, "A uses ${trigger.displayLabel()} — rebind A first")
        }
        if (trigger == buttonB) {
            return ProfileUpdate(this, "B uses ${trigger.displayLabel()} — rebind B first")
        }
        if (trigger == hotkeyEnable) {
            return ProfileUpdate(this, "Cannot match Hotkey Enable")
        }
        return when (trigger) {
            turboA -> ProfileUpdate(copy(directGuide = trigger, turboA = null), "Moved from Turbo A")
            turboB -> ProfileUpdate(copy(directGuide = trigger, turboB = null), "Moved from Turbo B")
            directRewind -> ProfileUpdate(copy(directGuide = trigger, directRewind = null), "Moved from Rewind (Direct)")
            directFastForward -> ProfileUpdate(copy(directGuide = trigger, directFastForward = null), "Moved from Fast Forward (Direct)")
            else -> ProfileUpdate(copy(directGuide = trigger))
        }
    }

    /**
     * Rebinds the Hotkey Enable modifier. Clears any hotkey action, direct Rewind,
     * or direct Fast Forward shortcut currently assigned to the same trigger so
     * pressing Hotkey Enable alone never immediately triggers an action.
     */
    fun bindHotkeyEnable(trigger: InputTrigger?): ProfileUpdate {
        if (trigger == hotkeyEnable) return ProfileUpdate(this)
        if (trigger == null) {
            return ProfileUpdate(copy(hotkeyEnable = null))
        }
        val mutable = normalizedHotkeys().toMutableMap()
        val cleared = mutableListOf<String>()
        val nextDirectRewind = if (directRewind == trigger) {
            cleared.add("Rewind (Direct)")
            null
        } else {
            directRewind
        }
        val nextDirectFastForward = if (directFastForward == trigger) {
            cleared.add("Fast Forward (Direct)")
            null
        } else {
            directFastForward
        }
        val nextDirectGuide = if (directGuide == trigger) {
            cleared.add("Guide (Direct)")
            null
        } else {
            directGuide
        }
        for (action in HotkeyAction.entries) {
            if (mutable[action] == trigger) {
                mutable[action] = null
                cleared.add(action.label)
            }
        }
        val notice = if (cleared.isNotEmpty()) {
            "Cleared ${cleared.joinToString(", ")} (matched Hotkey Enable)"
        } else {
            null
        }
        return ProfileUpdate(
            copy(
                directRewind = nextDirectRewind,
                directFastForward = nextDirectFastForward,
                directGuide = nextDirectGuide,
                hotkeyEnable = trigger,
                hotkeys = mutable.toMap()
            ),
            notice
        )
    }

    /**
     * Rebinds one of the seven combination hotkey actions.
     * Rejects matching the current Hotkey Enable trigger and moves duplicates away
     * from any prior hotkey action.
     */
    fun bindHotkeyAction(action: HotkeyAction, trigger: InputTrigger?): ProfileUpdate {
        if (trigger != null && trigger == hotkeyEnable) {
            return ProfileUpdate(this, "Cannot match Hotkey Enable")
        }
        val mutable = normalizedHotkeys().toMutableMap()
        if (mutable[action] == trigger) return ProfileUpdate(this)

        var notice: String? = null
        if (trigger != null) {
            val previous = HotkeyAction.entries.firstOrNull { it != action && mutable[it] == trigger }
            if (previous != null) {
                mutable[previous] = null
                notice = "Moved from ${previous.label}"
            }
        }
        mutable[action] = trigger
        return ProfileUpdate(copy(hotkeys = mutable.toMap()), notice)
    }

    fun toJsonString(): String {
        val entries = LinkedHashMap<String, Any?>()
        entries["button_a"] = buttonA.serialize()
        entries["button_b"] = buttonB.serialize()
        entries["turbo_a"] = turboA?.serialize()
        entries["turbo_b"] = turboB?.serialize()
        entries["turbo_speed"] = turboSpeed.key
        entries["direct_rewind"] = directRewind?.serialize()
        entries["direct_fast_forward"] = directFastForward?.serialize()
        entries["direct_guide"] = directGuide?.serialize()
        entries["hotkey_enable"] = hotkeyEnable?.serialize()
        entries["fast_forward_speed"] = fastForwardSpeed.key
        entries["fast_forward_mode"] = fastForwardMode.key
        entries["fast_forward_audio"] = fastForwardAudio.key
        entries["fast_forward_indicator"] = showFastForwardIndicator
        for (action in HotkeyAction.entries) {
            entries["hotkey_${action.key}"] = hotkeys[action]?.serialize()
        }

        val sb = StringBuilder(256)
        sb.append("{\"version\":").append(SCHEMA_VERSION)
        for ((k, v) in entries) {
            sb.append(",\"").append(k).append("\":")
            when (v) {
                null -> sb.append("null")
                is Boolean -> sb.append(if (v) "true" else "false")
                is String -> sb.append('"').append(escapeJson(v)).append('"')
                else -> sb.append("null")
            }
        }
        sb.append('}')
        return sb.toString()
    }

    private fun normalizedHotkeys(): Map<HotkeyAction, InputTrigger?> {
        val out = LinkedHashMap<HotkeyAction, InputTrigger?>(HotkeyAction.entries.size)
        for (action in HotkeyAction.entries) {
            out[action] = hotkeys[action]
        }
        return out
    }

    companion object {
        const val SCHEMA_VERSION = 1

        val DEFAULT_BUTTON_A: InputTrigger = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_A)
        val DEFAULT_BUTTON_B: InputTrigger = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B)
        val DEFAULT_DIRECT_REWIND: InputTrigger = InputTrigger.TriggerL2
        val DEFAULT_DIRECT_FAST_FORWARD: InputTrigger = InputTrigger.TriggerR2
        val DEFAULT_HOTKEY_ENABLE: InputTrigger = InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_SELECT)

        val DEFAULT_HOTKEYS: Map<HotkeyAction, InputTrigger?> = linkedMapOf(
            HotkeyAction.OPEN_MENU to InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_X),
            HotkeyAction.REWIND to InputTrigger.TriggerL2,
            HotkeyAction.QUICK_SAVE to InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_R1),
            HotkeyAction.CYCLE_SCALING to InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_L1),
            HotkeyAction.CYCLE_SHADER to InputTrigger.TriggerR2,
            HotkeyAction.EXIT_GAME to InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_START),
            HotkeyAction.FAST_FORWARD to InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_Y),
            HotkeyAction.GUIDE to InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_B)
        )

        val DEFAULT = InputProfile()

        /**
         * Deserializes a stored JSON object into an [InputProfile], falling back
         * per field on missing or malformed entries and sanitizing conflicting slots.
         */
        fun fromJsonString(raw: String?): InputProfile {
            if (raw.isNullOrBlank()) return DEFAULT
            val fields = parseFlatJsonObject(raw) ?: return DEFAULT

            var btnA = parseRequiredTrigger(fields, "button_a", DEFAULT_BUTTON_A)
            var btnB = parseRequiredTrigger(fields, "button_b", DEFAULT_BUTTON_B)
            if (btnA == btnB) {
                btnA = DEFAULT_BUTTON_A
                btnB = DEFAULT_BUTTON_B
            }

            var tA = parseOptionalTrigger(fields, "turbo_a", null)
            var tB = parseOptionalTrigger(fields, "turbo_b", null)
            if (tA == btnA || tA == btnB) tA = null
            if (tB == btnA || tB == btnB || tB == tA) tB = null

            val speedRaw = (fields["turbo_speed"] as? JsonVal.Str)?.value
            val speed = TurboSpeed.fromKey(speedRaw)

            val enable = parseOptionalTrigger(fields, "hotkey_enable", DEFAULT_HOTKEY_ENABLE)

            var directRewind = parseOptionalTrigger(fields, "direct_rewind", DEFAULT_DIRECT_REWIND)
            if (directRewind != null &&
                (directRewind == btnA || directRewind == btnB ||
                    directRewind == tA || directRewind == tB || directRewind == enable)
            ) {
                directRewind = null
            }

            // Milestone 15 profiles missing direct_fast_forward adopt the default R2,
            // sanitized to null when it collides with an existing custom binding.
            var directFastForward = parseOptionalTrigger(fields, "direct_fast_forward", DEFAULT_DIRECT_FAST_FORWARD)
            if (directFastForward != null &&
                (directFastForward == btnA || directFastForward == btnB ||
                    directFastForward == tA || directFastForward == tB ||
                    directFastForward == directRewind || directFastForward == enable)
            ) {
                directFastForward = null
            }

            var directGuide = parseOptionalTrigger(fields, "direct_guide", null)
            if (directGuide != null &&
                (directGuide == btnA || directGuide == btnB ||
                    directGuide == tA || directGuide == tB ||
                    directGuide == directRewind || directGuide == directFastForward || directGuide == enable)
            ) {
                directGuide = null
            }

            // Missing or malformed fast-forward settings fall back independently to defaults.
            val fastForwardSpeed = FastForwardSpeed.fromKey((fields["fast_forward_speed"] as? JsonVal.Str)?.value)
            val fastForwardMode = FastForwardMode.fromKey((fields["fast_forward_mode"] as? JsonVal.Str)?.value)
            val fastForwardAudio = FastForwardAudioMode.fromKey((fields["fast_forward_audio"] as? JsonVal.Str)?.value)
            val showFastForwardIndicator = when (val v = fields["fast_forward_indicator"]) {
                is JsonVal.Bool -> v.value
                is JsonVal.Str -> when (v.value.lowercase()) {
                    "true" -> true
                    "false" -> false
                    else -> true
                }
                else -> true
            }

            val seenHotkeyTriggers = mutableSetOf<InputTrigger>()
            val parsedHotkeys = LinkedHashMap<HotkeyAction, InputTrigger?>(HotkeyAction.entries.size)
            for (action in HotkeyAction.entries) {
                val defaultTrigger = DEFAULT_HOTKEYS[action]
                var candidate = parseOptionalTrigger(fields, "hotkey_${action.key}", defaultTrigger)
                if (candidate != null && (candidate == enable || !seenHotkeyTriggers.add(candidate))) {
                    candidate = null
                }
                parsedHotkeys[action] = candidate
            }

            return InputProfile(
                buttonA = btnA,
                buttonB = btnB,
                turboA = tA,
                turboB = tB,
                turboSpeed = speed,
                directRewind = directRewind,
                hotkeyEnable = enable,
                hotkeys = parsedHotkeys,
                directFastForward = directFastForward,
                directGuide = directGuide,
                fastForwardSpeed = fastForwardSpeed,
                fastForwardMode = fastForwardMode,
                fastForwardAudio = fastForwardAudio,
                showFastForwardIndicator = showFastForwardIndicator
            )
        }

        private fun parseRequiredTrigger(
            fields: Map<String, JsonVal>,
            key: String,
            fallback: InputTrigger
        ): InputTrigger {
            val v = fields[key] ?: return fallback
            val str = (v as? JsonVal.Str)?.value ?: return fallback
            return InputTrigger.parse(str) ?: fallback
        }

        private fun parseOptionalTrigger(
            fields: Map<String, JsonVal>,
            key: String,
            fallback: InputTrigger?
        ): InputTrigger? {
            if (!fields.containsKey(key)) return fallback
            return when (val v = fields[key]) {
                JsonVal.Null -> null
                is JsonVal.Str -> InputTrigger.parse(v.value) ?: fallback
                else -> fallback
            }
        }

        private fun escapeJson(s: String): String = buildString(s.length) {
            for (c in s) {
                when (c) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(c)
                }
            }
        }

        private sealed class JsonVal {
            data class Str(val value: String) : JsonVal()
            data class Bool(val value: Boolean) : JsonVal()
            data object Null : JsonVal()
            data object Other : JsonVal()
        }

        /** Minimal strict flat JSON object parser (strings, nulls, numbers, booleans). */
        private fun parseFlatJsonObject(src: String): Map<String, JsonVal>? {
            var pos = 0
            val len = src.length

            fun skipWs() {
                while (pos < len && src[pos].isWhitespace()) pos++
            }

            fun parseString(): String? {
                if (pos >= len || src[pos] != '"') return null
                pos++
                val sb = StringBuilder()
                while (pos < len) {
                    val c = src[pos++]
                    when (c) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            if (pos >= len) return null
                            when (val esc = src[pos++]) {
                                '"', '\\', '/' -> sb.append(esc)
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'u' -> {
                                    if (pos + 4 > len) return null
                                    val hex = src.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                                    sb.append(hex.toChar())
                                    pos += 4
                                }
                                else -> return null
                            }
                        }
                        else -> sb.append(c)
                    }
                }
                return null
            }

            fun skipBalanced(open: Char, close: Char): Boolean {
                var depth = 0
                while (pos < len) {
                    val c = src[pos]
                    if (c == '"') {
                        if (parseString() == null) return false
                    } else if (c == open) {
                        depth++
                        pos++
                    } else if (c == close) {
                        depth--
                        pos++
                        if (depth == 0) return true
                    } else {
                        pos++
                    }
                }
                return false
            }

            fun parseValue(): JsonVal? {
                skipWs()
                if (pos >= len) return null
                return when (src[pos]) {
                    '"' -> parseString()?.let { JsonVal.Str(it) }
                    '{' -> if (skipBalanced('{', '}')) JsonVal.Other else null
                    '[' -> if (skipBalanced('[', ']')) JsonVal.Other else null
                    'n' -> if (src.startsWith("null", pos)) {
                        pos += 4
                        JsonVal.Null
                    } else null
                    't' -> if (src.startsWith("true", pos)) {
                        pos += 4
                        JsonVal.Bool(true)
                    } else null
                    'f' -> if (src.startsWith("false", pos)) {
                        pos += 5
                        JsonVal.Bool(false)
                    } else null
                    '-', in '0'..'9' -> {
                        val start = pos
                        if (src[pos] == '-') pos++
                        while (pos < len && (src[pos].isDigit() || src[pos] in ".eE+-")) pos++
                        if (pos == start) null else JsonVal.Other
                    }
                    else -> null
                }
            }

            skipWs()
            if (pos >= len || src[pos] != '{') return null
            pos++
            val result = LinkedHashMap<String, JsonVal>()
            skipWs()
            if (pos < len && src[pos] == '}') {
                pos++
                skipWs()
                return if (pos == len) result else null
            }
            while (pos < len) {
                skipWs()
                val key = parseString() ?: return null
                skipWs()
                if (pos >= len || src[pos] != ':') return null
                pos++
                val value = parseValue() ?: return null
                result[key] = value
                skipWs()
                if (pos >= len) return null
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        skipWs()
                        return if (pos == len) result else null
                    }
                    else -> return null
                }
            }
            return null
        }
    }
}

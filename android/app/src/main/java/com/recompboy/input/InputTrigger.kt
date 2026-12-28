package com.recompboy.input

/**
 * Canonical representation of a single bindable physical controller or keyboard input.
 *
 * Pure Kotlin (no runtime android.view.KeyEvent dependency) so mapping and routing
 * tests execute on the standard JVM without Robolectric.
 */
sealed class InputTrigger {

    data class Key(val keyCode: Int) : InputTrigger()

    /** Canonical left trigger unifying KEYCODE_BUTTON_L2 (104) and AXIS_LTRIGGER / AXIS_BRAKE. */
    data object TriggerL2 : InputTrigger()

    /** Canonical right trigger unifying KEYCODE_BUTTON_R2 (105) and AXIS_RTRIGGER / AXIS_GAS. */
    data object TriggerR2 : InputTrigger()

    fun serialize(): String = when (this) {
        TriggerL2 -> TOKEN_L2
        TriggerR2 -> TOKEN_R2
        is Key -> "$TOKEN_KEY_PREFIX$keyCode"
    }

    fun displayLabel(): String = when (this) {
        TriggerL2 -> "L2"
        TriggerR2 -> "R2"
        is Key -> keyCodeLabel(keyCode)
    }

    companion object {
        const val TOKEN_L2 = "L2"
        const val TOKEN_R2 = "R2"
        private const val TOKEN_KEY_PREFIX = "KEY:"

        // Standard Android KeyEvent keycodes used across controller/keyboard routing.
        const val KEYCODE_UNKNOWN = 0
        const val KEYCODE_HOME = 3
        const val KEYCODE_BACK = 4
        const val KEYCODE_0 = 7
        const val KEYCODE_9 = 16
        const val KEYCODE_DPAD_UP = 19
        const val KEYCODE_DPAD_DOWN = 20
        const val KEYCODE_DPAD_LEFT = 21
        const val KEYCODE_DPAD_RIGHT = 22
        const val KEYCODE_DPAD_CENTER = 23
        const val KEYCODE_VOLUME_UP = 24
        const val KEYCODE_VOLUME_DOWN = 25
        const val KEYCODE_POWER = 26
        const val KEYCODE_CAMERA = 27
        const val KEYCODE_A = 29
        const val KEYCODE_D = 32
        const val KEYCODE_G = 35
        const val KEYCODE_J = 38
        const val KEYCODE_K = 39
        const val KEYCODE_R = 46
        const val KEYCODE_S = 47
        const val KEYCODE_W = 51
        const val KEYCODE_X = 52
        const val KEYCODE_Z = 54
        const val KEYCODE_SHIFT_LEFT = 59
        const val KEYCODE_SHIFT_RIGHT = 60
        const val KEYCODE_TAB = 61
        const val KEYCODE_SPACE = 62
        const val KEYCODE_ENTER = 66
        const val KEYCODE_MENU = 82
        const val KEYCODE_BUTTON_A = 96
        const val KEYCODE_BUTTON_B = 97
        const val KEYCODE_BUTTON_C = 98
        const val KEYCODE_BUTTON_X = 99
        const val KEYCODE_BUTTON_Y = 100
        const val KEYCODE_BUTTON_Z = 101
        const val KEYCODE_BUTTON_L1 = 102
        const val KEYCODE_BUTTON_R1 = 103
        const val KEYCODE_BUTTON_L2 = 104
        const val KEYCODE_BUTTON_R2 = 105
        const val KEYCODE_BUTTON_THUMBL = 106
        const val KEYCODE_BUTTON_THUMBR = 107
        const val KEYCODE_BUTTON_START = 108
        const val KEYCODE_BUTTON_SELECT = 109
        const val KEYCODE_BUTTON_MODE = 110
        const val KEYCODE_VOLUME_MUTE = 164

        private val FORBIDDEN_SYSTEM_KEYS = setOf(
            KEYCODE_UNKNOWN,
            KEYCODE_HOME,
            KEYCODE_BACK,
            KEYCODE_VOLUME_UP,
            KEYCODE_VOLUME_DOWN,
            KEYCODE_POWER,
            KEYCODE_CAMERA,
            KEYCODE_VOLUME_MUTE
        )

        /**
         * Converts an Android KeyEvent keyCode to a canonical bindable trigger,
         * or returns null for system/unbindable keys.
         */
        fun fromKeyCode(keyCode: Int): InputTrigger? {
            if (keyCode <= 0 || keyCode in FORBIDDEN_SYSTEM_KEYS) return null
            return when (keyCode) {
                KEYCODE_BUTTON_L2 -> TriggerL2
                KEYCODE_BUTTON_R2 -> TriggerR2
                else -> Key(keyCode)
            }
        }

        fun parse(token: String?): InputTrigger? {
            val trimmed = token?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            return when {
                trimmed == TOKEN_L2 -> TriggerL2
                trimmed == TOKEN_R2 -> TriggerR2
                trimmed.startsWith(TOKEN_KEY_PREFIX) -> {
                    val code = trimmed.removePrefix(TOKEN_KEY_PREFIX).toIntOrNull() ?: return null
                    fromKeyCode(code)
                }
                else -> null
            }
        }

        fun keyCodeLabel(keyCode: Int): String = when (keyCode) {
            KEYCODE_BUTTON_A -> "A"
            KEYCODE_BUTTON_B -> "B"
            KEYCODE_BUTTON_C -> "C"
            KEYCODE_BUTTON_X -> "X"
            KEYCODE_BUTTON_Y -> "Y"
            KEYCODE_BUTTON_Z -> "Z"
            KEYCODE_BUTTON_L1 -> "L1"
            KEYCODE_BUTTON_R1 -> "R1"
            KEYCODE_BUTTON_L2 -> "L2"
            KEYCODE_BUTTON_R2 -> "R2"
            KEYCODE_BUTTON_THUMBL -> "L3"
            KEYCODE_BUTTON_THUMBR -> "R3"
            KEYCODE_BUTTON_START -> "Start"
            KEYCODE_BUTTON_SELECT -> "Select"
            KEYCODE_BUTTON_MODE -> "Mode"
            KEYCODE_MENU -> "Menu"
            KEYCODE_DPAD_UP -> "D-Pad Up"
            KEYCODE_DPAD_DOWN -> "D-Pad Down"
            KEYCODE_DPAD_LEFT -> "D-Pad Left"
            KEYCODE_DPAD_RIGHT -> "D-Pad Right"
            KEYCODE_DPAD_CENTER -> "D-Pad Center"
            KEYCODE_ENTER -> "Enter"
            KEYCODE_SPACE -> "Space"
            KEYCODE_TAB -> "Tab"
            KEYCODE_SHIFT_LEFT -> "L-Shift"
            KEYCODE_SHIFT_RIGHT -> "R-Shift"
            in KEYCODE_0..KEYCODE_9 -> ('0' + (keyCode - KEYCODE_0)).toString()
            in KEYCODE_A..KEYCODE_Z -> ('A' + (keyCode - KEYCODE_A)).toString()
            else -> "Key #$keyCode"
        }
    }
}

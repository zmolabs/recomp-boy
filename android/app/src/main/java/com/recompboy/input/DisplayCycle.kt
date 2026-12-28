package com.recompboy.input

/**
 * Pure Kotlin helpers for deterministic hotkey cycling across scaling modes
 * and compatible shader presets.
 */
object DisplayCycle {

    // Matches NativeEngine.SCALE_* constants without loading native libraries on JVM tests.
    const val SCALE_ASPECT = 0
    const val SCALE_INTEGER_OVERSCALE = 1
    const val SCALE_INTEGER_UNDERSCALE = 2
    const val SCALE_STRETCH = 3

    val SCALING_ORDER: List<Int> = listOf(
        SCALE_ASPECT,
        SCALE_STRETCH,
        SCALE_INTEGER_UNDERSCALE,
        SCALE_INTEGER_OVERSCALE
    )

    fun nextScalingMode(current: Int): Int {
        val idx = SCALING_ORDER.indexOf(current)
        return if (idx < 0) SCALING_ORDER.first() else SCALING_ORDER[(idx + 1) % SCALING_ORDER.size]
    }

    fun scalingLabel(mode: Int): String = when (mode) {
        SCALE_ASPECT -> "Aspect fit • 10:9"
        SCALE_STRETCH -> "Stretch"
        SCALE_INTEGER_UNDERSCALE -> "Integer fit"
        SCALE_INTEGER_OVERSCALE -> "Integer crop"
        else -> "Aspect fit • 10:9"
    }

    fun <T> nextPreset(presets: List<T>, currentMatcher: (T) -> Boolean): T? {
        if (presets.isEmpty()) return null
        val idx = presets.indexOfFirst(currentMatcher)
        return if (idx < 0) presets.first() else presets[(idx + 1) % presets.size]
    }
}

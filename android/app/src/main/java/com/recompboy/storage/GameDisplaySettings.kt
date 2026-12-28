package com.recompboy.storage

data class ShaderPresetEntry(
    val label: String,
    val path: String,
    val key: String = ""
)

data class GameDisplayOverride(
    val scalingMode: Int,
    val cropAnchor: Int = GameDisplaySettings.CROP_CENTER,
    val shaderPresetKey: String = ""
) {
    val isIntegerScale: Boolean
        get() = GameDisplaySettings.isIntegerScale(scalingMode)
}

data class EffectiveDisplaySettings(
    val scalingMode: Int,
    val cropAnchor: Int,
    val shaderPresetKey: String,
    val shaderPresetPath: String,
    val isPerGameOverride: Boolean
)

/**
 * Pure-Kotlin per-game display override resolver and preset compatibility rules.
 * Mirrors scaling/crop constants in NativeEngine and shader filtering in GameActivity.
 */
object GameDisplaySettings {
    const val SCALE_ASPECT = 0
    const val SCALE_INTEGER_OVERSCALE = 1
    const val SCALE_INTEGER_UNDERSCALE = 2
    const val SCALE_STRETCH = 3

    const val CROP_TOP = 0
    const val CROP_CENTER = 1
    const val CROP_BOTTOM = 2

    const val KEY_DISPLAY_OVERRIDE = "display_override"
    const val KEY_SCALING_MODE = "scaling_mode"
    const val KEY_CROP_ANCHOR = "crop_anchor"
    const val KEY_SHADER_PRESET = "shader_preset"

    private val DEFAULT_NEAREST = ShaderPresetEntry("None (Sharp Nearest)", "", "")

    fun isIntegerScale(scalingMode: Int): Boolean =
        scalingMode == SCALE_INTEGER_OVERSCALE || scalingMode == SCALE_INTEGER_UNDERSCALE

    fun sanitizeScalingMode(mode: Int): Int = when (mode) {
        SCALE_ASPECT,
        SCALE_INTEGER_OVERSCALE,
        SCALE_INTEGER_UNDERSCALE,
        SCALE_STRETCH -> mode
        else -> SCALE_ASPECT
    }

    fun sanitizeCropAnchor(anchor: Int): Int = when (anchor) {
        CROP_TOP,
        CROP_CENTER,
        CROP_BOTTOM -> anchor
        else -> CROP_CENTER
    }

    fun isFractionalPresetKey(key: String): Boolean =
        key.endsWith("-balanced.slangp") ||
            key.endsWith("pixellate.slangp") ||
            key == "sharp-shimmerless.slangp"

    fun compatiblePresets(
        allPresets: List<ShaderPresetEntry>,
        scalingMode: Int
    ): List<ShaderPresetEntry> {
        val integer = isIntegerScale(scalingMode)
        return allPresets.filter {
            it.key.isEmpty() || isFractionalPresetKey(it.key) != integer
        }
    }

    fun defaultPresetKey(scalingMode: Int, isColor: Boolean): String = when {
        !isIntegerScale(scalingMode) -> "sharp-shimmerless.slangp"
        isColor -> "gbc-color-grid.slangp"
        else -> "dmg-dot-matrix.slangp"
    }

    fun normalizePreset(
        savedKeyOrPath: String,
        scalingMode: Int,
        isColor: Boolean,
        availablePresets: List<ShaderPresetEntry>,
        librashaderLoaded: Boolean
    ): ShaderPresetEntry {
        val nearest = availablePresets.firstOrNull { it.key.isEmpty() } ?: DEFAULT_NEAREST
        if (!librashaderLoaded) return nearest

        val compatible = compatiblePresets(availablePresets, scalingMode)
        if (savedKeyOrPath.isEmpty()) return nearest

        val fileName = savedKeyOrPath.substringAfterLast('/').substringAfterLast('\\')
        val matched = compatible.firstOrNull {
            it.key == savedKeyOrPath ||
                it.path == savedKeyOrPath ||
                (fileName.isNotEmpty() && it.key == fileName)
        }
        if (matched != null) return matched

        val fallbackKey = defaultPresetKey(scalingMode, isColor)
        return compatible.firstOrNull { it.key == fallbackKey } ?: nearest
    }

    fun resolveEffective(
        cartOverride: GameDisplayOverride?,
        globalScalingMode: Int,
        globalCropAnchor: Int,
        globalShaderKeyOrPath: String,
        isColor: Boolean,
        availablePresets: List<ShaderPresetEntry>,
        librashaderLoaded: Boolean
    ): EffectiveDisplaySettings {
        val isOverride = cartOverride != null
        val rawScaling = cartOverride?.scalingMode ?: globalScalingMode
        val rawCrop = cartOverride?.cropAnchor ?: globalCropAnchor
        val rawShader = cartOverride?.shaderPresetKey ?: globalShaderKeyOrPath

        val scaling = sanitizeScalingMode(rawScaling)
        val crop = sanitizeCropAnchor(rawCrop)
        val preset = normalizePreset(
            savedKeyOrPath = rawShader,
            scalingMode = scaling,
            isColor = isColor,
            availablePresets = availablePresets,
            librashaderLoaded = librashaderLoaded
        )

        return EffectiveDisplaySettings(
            scalingMode = scaling,
            cropAnchor = crop,
            shaderPresetKey = preset.key,
            shaderPresetPath = preset.path,
            isPerGameOverride = isOverride
        )
    }

    fun scalingShortLabel(scalingMode: Int): String = when (sanitizeScalingMode(scalingMode)) {
        SCALE_ASPECT -> "Aspect fit"
        SCALE_STRETCH -> "Stretch"
        SCALE_INTEGER_UNDERSCALE -> "Integer fit"
        SCALE_INTEGER_OVERSCALE -> "Integer crop"
        else -> "Aspect fit"
    }

    fun formatSummary(
        cartOverride: GameDisplayOverride?,
        globalScalingMode: Int,
        globalCropAnchor: Int,
        globalShaderKeyOrPath: String,
        isColor: Boolean,
        availablePresets: List<ShaderPresetEntry>,
        librashaderLoaded: Boolean
    ): String {
        val effective = resolveEffective(
            cartOverride = cartOverride,
            globalScalingMode = globalScalingMode,
            globalCropAnchor = globalCropAnchor,
            globalShaderKeyOrPath = globalShaderKeyOrPath,
            isColor = isColor,
            availablePresets = availablePresets,
            librashaderLoaded = librashaderLoaded
        )
        val scopeLabel = if (effective.isPerGameOverride) "Custom" else "Global"
        val scalingLabel = scalingShortLabel(effective.scalingMode)
        val rawShaderLabel = availablePresets
            .firstOrNull { it.key == effective.shaderPresetKey && it.path == effective.shaderPresetPath }
            ?.label
            ?: availablePresets.firstOrNull { it.key == effective.shaderPresetKey }?.label
            ?: DEFAULT_NEAREST.label
        val shaderLabel = if (rawShaderLabel == DEFAULT_NEAREST.label) "Sharp Nearest" else rawShaderLabel
        return "$scopeLabel • $scalingLabel • $shaderLabel"
    }
}

package com.recompboy

import com.recompboy.storage.GameDisplayOverride
import com.recompboy.storage.GameDisplaySettings
import com.recompboy.storage.ShaderPresetEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameDisplaySettingsTest {

    private val presets = listOf(
        ShaderPresetEntry("None (Sharp Nearest)", "", ""),
        ShaderPresetEntry("Sharp Shimmerless (Balanced)", "/shaders/sharp-shimmerless.slangp", "sharp-shimmerless.slangp"),
        ShaderPresetEntry("Pixellate (Linear Balanced)", "/shaders/pixellate.slangp", "pixellate.slangp"),
        ShaderPresetEntry("Dot Matrix (Balanced)", "/shaders/dot-balanced.slangp", "dot-balanced.slangp"),
        ShaderPresetEntry("LCD3x GBC (Balanced)", "/shaders/lcd3x-gbc-balanced.slangp", "lcd3x-gbc-balanced.slangp"),
        ShaderPresetEntry("DMG Dot Matrix", "/shaders/dmg-dot-matrix.slangp", "dmg-dot-matrix.slangp"),
        ShaderPresetEntry("GB Pocket LCD", "/shaders/gb-pocket-lcd.slangp", "gb-pocket-lcd.slangp"),
        ShaderPresetEntry("GBC Color + Grid", "/shaders/gbc-color-grid.slangp", "gbc-color-grid.slangp")
    )

    @Test
    fun inheritsGlobalWhenNoOverride() {
        val effective = GameDisplaySettings.resolveEffective(
            cartOverride = null,
            globalScalingMode = GameDisplaySettings.SCALE_ASPECT,
            globalCropAnchor = GameDisplaySettings.CROP_BOTTOM,
            globalShaderKeyOrPath = "dot-balanced.slangp",
            isColor = false,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertFalse(effective.isPerGameOverride)
        assertEquals(GameDisplaySettings.SCALE_ASPECT, effective.scalingMode)
        assertEquals(GameDisplaySettings.CROP_BOTTOM, effective.cropAnchor)
        assertEquals("dot-balanced.slangp", effective.shaderPresetKey)
        assertEquals("/shaders/dot-balanced.slangp", effective.shaderPresetPath)
    }

    @Test
    fun appliesPerGameOverrideInsteadOfGlobal() {
        val override = GameDisplayOverride(
            scalingMode = GameDisplaySettings.SCALE_INTEGER_OVERSCALE,
            cropAnchor = GameDisplaySettings.CROP_TOP,
            shaderPresetKey = "gb-pocket-lcd.slangp"
        )
        assertTrue(override.isIntegerScale)
        val effective = GameDisplaySettings.resolveEffective(
            cartOverride = override,
            globalScalingMode = GameDisplaySettings.SCALE_ASPECT,
            globalCropAnchor = GameDisplaySettings.CROP_CENTER,
            globalShaderKeyOrPath = "sharp-shimmerless.slangp",
            isColor = false,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertTrue(effective.isPerGameOverride)
        assertEquals(GameDisplaySettings.SCALE_INTEGER_OVERSCALE, effective.scalingMode)
        assertEquals(GameDisplaySettings.CROP_TOP, effective.cropAnchor)
        assertEquals("gb-pocket-lcd.slangp", effective.shaderPresetKey)
        assertEquals("/shaders/gb-pocket-lcd.slangp", effective.shaderPresetPath)
    }

    @Test
    fun filtersPresetsByIntegerVsFractionalScaling() {
        val fractional = GameDisplaySettings.compatiblePresets(presets, GameDisplaySettings.SCALE_ASPECT)
            .map { it.key }
        assertTrue(fractional.contains(""))
        assertTrue(fractional.contains("sharp-shimmerless.slangp"))
        assertTrue(fractional.contains("pixellate.slangp"))
        assertTrue(fractional.contains("dot-balanced.slangp"))
        assertFalse(fractional.contains("dmg-dot-matrix.slangp"))
        assertFalse(fractional.contains("gbc-color-grid.slangp"))

        val integer = GameDisplaySettings.compatiblePresets(presets, GameDisplaySettings.SCALE_INTEGER_UNDERSCALE)
            .map { it.key }
        assertTrue(integer.contains(""))
        assertTrue(integer.contains("dmg-dot-matrix.slangp"))
        assertTrue(integer.contains("gb-pocket-lcd.slangp"))
        assertTrue(integer.contains("gbc-color-grid.slangp"))
        assertFalse(integer.contains("sharp-shimmerless.slangp"))
        assertFalse(integer.contains("dot-balanced.slangp"))
    }

    @Test
    fun fallsBackToDefaultPresetWhenIncompatibleForDmgAndGbc() {
        val dmgInteger = GameDisplaySettings.normalizePreset(
            savedKeyOrPath = "dot-balanced.slangp",
            scalingMode = GameDisplaySettings.SCALE_INTEGER_OVERSCALE,
            isColor = false,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertEquals("dmg-dot-matrix.slangp", dmgInteger.key)

        val gbcInteger = GameDisplaySettings.normalizePreset(
            savedKeyOrPath = "sharp-shimmerless.slangp",
            scalingMode = GameDisplaySettings.SCALE_INTEGER_UNDERSCALE,
            isColor = true,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertEquals("gbc-color-grid.slangp", gbcInteger.key)

        val fractional = GameDisplaySettings.normalizePreset(
            savedKeyOrPath = "gbc-color-grid.slangp",
            scalingMode = GameDisplaySettings.SCALE_STRETCH,
            isColor = true,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertEquals("sharp-shimmerless.slangp", fractional.key)
    }

    @Test
    fun returnsNearestWhenLibrashaderUnavailableOrEmptyKey() {
        val unloaded = GameDisplaySettings.normalizePreset(
            savedKeyOrPath = "gbc-color-grid.slangp",
            scalingMode = GameDisplaySettings.SCALE_INTEGER_UNDERSCALE,
            isColor = true,
            availablePresets = presets,
            librashaderLoaded = false
        )
        assertEquals("", unloaded.key)
        assertEquals("", unloaded.path)

        val explicitNone = GameDisplaySettings.normalizePreset(
            savedKeyOrPath = "",
            scalingMode = GameDisplaySettings.SCALE_ASPECT,
            isColor = false,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertEquals("", explicitNone.key)
        assertEquals("", explicitNone.path)
    }

    @Test
    fun clampsInvalidScalingAndCropConstants() {
        val effective = GameDisplaySettings.resolveEffective(
            cartOverride = GameDisplayOverride(
                scalingMode = 99,
                cropAnchor = -5,
                shaderPresetKey = "sharp-shimmerless.slangp"
            ),
            globalScalingMode = GameDisplaySettings.SCALE_INTEGER_OVERSCALE,
            globalCropAnchor = GameDisplaySettings.CROP_TOP,
            globalShaderKeyOrPath = "dmg-dot-matrix.slangp",
            isColor = false,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertEquals(GameDisplaySettings.SCALE_ASPECT, effective.scalingMode)
        assertEquals(GameDisplaySettings.CROP_CENTER, effective.cropAnchor)
        assertEquals("sharp-shimmerless.slangp", effective.shaderPresetKey)
    }

    @Test
    fun matchesLegacyAbsolutePathsOnBothSeparators() {
        val unix = GameDisplaySettings.normalizePreset(
            savedKeyOrPath = "/data/user/0/com.recompboy/files/shaders/gbc-color-grid.slangp",
            scalingMode = GameDisplaySettings.SCALE_INTEGER_UNDERSCALE,
            isColor = false,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertEquals("gbc-color-grid.slangp", unix.key)

        val windows = GameDisplaySettings.normalizePreset(
            savedKeyOrPath = "C:\\games\\shaders\\pixellate.slangp",
            scalingMode = GameDisplaySettings.SCALE_ASPECT,
            isColor = false,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertEquals("pixellate.slangp", windows.key)
    }

    @Test
    fun formatsHubSummariesCompactly() {
        val globalNearest = GameDisplaySettings.formatSummary(
            cartOverride = null,
            globalScalingMode = GameDisplaySettings.SCALE_ASPECT,
            globalCropAnchor = GameDisplaySettings.CROP_CENTER,
            globalShaderKeyOrPath = "",
            isColor = false,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertEquals("Global • Aspect fit • Sharp Nearest", globalNearest)

        val customShader = GameDisplaySettings.formatSummary(
            cartOverride = GameDisplayOverride(
                scalingMode = GameDisplaySettings.SCALE_INTEGER_OVERSCALE,
                cropAnchor = GameDisplaySettings.CROP_TOP,
                shaderPresetKey = "dmg-dot-matrix.slangp"
            ),
            globalScalingMode = GameDisplaySettings.SCALE_ASPECT,
            globalCropAnchor = GameDisplaySettings.CROP_CENTER,
            globalShaderKeyOrPath = "",
            isColor = false,
            availablePresets = presets,
            librashaderLoaded = true
        )
        assertEquals("Custom • Integer crop • DMG Dot Matrix", customShader)
    }
}

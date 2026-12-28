package com.recompboy.ui

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import com.recompboy.storage.GameDisplaySettings
import com.recompboy.storage.ShaderPresetEntry

/**
 * Reusable D-pad-friendly Display settings view builder shared by
 * Per-Game Settings and GameActivity's in-game Pause -> Display panel.
 */
class DisplaySettingsViewBuilder(
    private val context: Context,
    private val isColor: Boolean,
    private val availablePresets: List<ShaderPresetEntry>,
    private val librashaderLoaded: Boolean,
    private val librashaderStatus: String,
    private val lastShaderError: String? = null,
    initialScalingMode: Int,
    initialCropAnchor: Int,
    initialShaderPresetPath: String,
    private val onChanged: (scalingMode: Int, cropAnchor: Int, shaderPresetPath: String) -> Unit
) {
    private var scalingMode: Int = GameDisplaySettings.sanitizeScalingMode(initialScalingMode)
    private var cropAnchor: Int = GameDisplaySettings.sanitizeCropAnchor(initialCropAnchor)
    private var shaderPresetPath: String = initialShaderPresetPath

    private var rootView: LinearLayout? = null
    private var scalingGroup: RadioGroup? = null
    private var detailsContainer: LinearLayout? = null
    private var updatingUi: Boolean = false
    private var controlsEnabled: Boolean = true

    private val modes = listOf(
        GameDisplaySettings.SCALE_ASPECT,
        GameDisplaySettings.SCALE_STRETCH,
        GameDisplaySettings.SCALE_INTEGER_UNDERSCALE,
        GameDisplaySettings.SCALE_INTEGER_OVERSCALE
    )

    private val anchors = listOf(
        GameDisplaySettings.CROP_TOP,
        GameDisplaySettings.CROP_CENTER,
        GameDisplaySettings.CROP_BOTTOM
    )

    fun buildView(): LinearLayout {
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val details = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        detailsContainer = details

        container.addView(section("Scaling", pad))
        val modeGroup = options(
            labels = listOf("Aspect fit • 10:9", "Stretch", "Integer fit", "Integer crop"),
            selected = modes.indexOf(scalingMode).coerceAtLeast(0),
            pad = pad
        ) { idx ->
            if (updatingUi) return@options
            scalingMode = modes.getOrElse(idx) { GameDisplaySettings.SCALE_ASPECT }
            val normalized = GameDisplaySettings.normalizePreset(
                savedKeyOrPath = shaderPresetPath,
                scalingMode = scalingMode,
                isColor = isColor,
                availablePresets = availablePresets,
                librashaderLoaded = librashaderLoaded
            )
            shaderPresetPath = normalized.path
            onChanged(scalingMode, cropAnchor, shaderPresetPath)
            populateDetails(pad)
        }
        scalingGroup = modeGroup
        container.addView(modeGroup)

        populateDetails(pad)
        container.addView(details)
        rootView = container
        if (!controlsEnabled) {
            setViewEnabledRecursive(container, false)
        }
        return container
    }

    fun updateSelection(scalingMode: Int, cropAnchor: Int, shaderPresetPath: String) {
        this.scalingMode = GameDisplaySettings.sanitizeScalingMode(scalingMode)
        this.cropAnchor = GameDisplaySettings.sanitizeCropAnchor(cropAnchor)
        this.shaderPresetPath = shaderPresetPath
        val pad = (16 * context.resources.displayMetrics.density).toInt()

        updatingUi = true
        scalingGroup?.let { group ->
            val idx = modes.indexOf(this.scalingMode).coerceAtLeast(0)
            (group.getChildAt(idx) as? RadioButton)?.isChecked = true
        }
        populateDetails(pad)
        updatingUi = false
    }

    fun setControlsEnabled(enabled: Boolean) {
        controlsEnabled = enabled
        rootView?.let { setViewEnabledRecursive(it, enabled) }
    }

    private fun populateDetails(pad: Int) {
        val details = detailsContainer ?: return
        val wasUpdating = updatingUi
        updatingUi = true
        details.removeAllViews()

        if (scalingMode == GameDisplaySettings.SCALE_INTEGER_OVERSCALE) {
            details.addView(section("Vertical alignment", pad))
            details.addView(
                options(
                    labels = listOf("Top", "Center", "Bottom"),
                    selected = anchors.indexOf(cropAnchor).coerceAtLeast(1),
                    pad = pad
                ) { idx ->
                    if (updatingUi) return@options
                    cropAnchor = anchors.getOrElse(idx) { GameDisplaySettings.CROP_CENTER }
                    onChanged(scalingMode, cropAnchor, shaderPresetPath)
                }
            )
        }

        if (!librashaderLoaded) {
            details.addView(section(librashaderStatus, pad))
            if (!controlsEnabled) setViewEnabledRecursive(details, false)
            updatingUi = wasUpdating
            return
        }

        val presets = GameDisplaySettings.compatiblePresets(availablePresets, scalingMode)
        if (GameDisplaySettings.isIntegerScale(scalingMode)) {
            details.addView(section("Shader", pad))
            val selectedIdx = presets.indexOfFirst { it.path == shaderPresetPath }.coerceAtLeast(0)
            details.addView(
                options(
                    labels = presets.map { it.label },
                    selected = selectedIdx,
                    pad = pad
                ) { idx ->
                    if (updatingUi) return@options
                    shaderPresetPath = presets.getOrNull(idx)?.path.orEmpty()
                    onChanged(scalingMode, cropAnchor, shaderPresetPath)
                }
            )
        } else {
            val effects = presets.filter { it.key.endsWith("-balanced.slangp") }
            var balance = when {
                shaderPresetPath.isEmpty() -> 0
                shaderPresetPath.endsWith("pixellate.slangp") -> 2
                else -> 1
            }
            val basePath = shaderPresetPath.replace("-pixellate.slangp", "-balanced.slangp")
            var effect = effects.indexOfFirst { it.path == basePath } + 1
            val shaderSection = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

            fun updateFractional() {
                shaderSection.visibility = if (balance == 0) View.GONE else View.VISIBLE
                val key = when {
                    balance == 0 -> ""
                    effect == 0 -> if (balance == 1) "sharp-shimmerless.slangp" else "pixellate.slangp"
                    balance == 2 -> effects[effect - 1].key.replace("-balanced.slangp", "-pixellate.slangp")
                    else -> effects[effect - 1].key
                }
                shaderPresetPath = presets.find { it.key == key }?.path.orEmpty()
                onChanged(scalingMode, cropAnchor, shaderPresetPath)
            }

            details.addView(section("Pixel balancing", pad))
            details.addView(
                options(
                    labels = listOf("Off • Nearest", "Sharp Shimmerless", "Pixellate"),
                    selected = balance,
                    pad = pad
                ) { idx ->
                    if (updatingUi) return@options
                    balance = idx
                    updateFractional()
                }
            )

            shaderSection.visibility = if (balance == 0) View.GONE else View.VISIBLE
            shaderSection.addView(section("Shader", pad))
            shaderSection.addView(
                options(
                    labels = listOf("No effect") + effects.map { it.label.substringBefore(" (") },
                    selected = effect,
                    pad = pad
                ) { idx ->
                    if (updatingUi) return@options
                    effect = idx
                    updateFractional()
                }
            )
            details.addView(shaderSection)
        }

        lastShaderError?.takeIf { it.isNotBlank() }?.let { err ->
            details.addView(section(err, pad))
        }

        if (!controlsEnabled) {
            setViewEnabledRecursive(details, false)
        }
        updatingUi = wasUpdating
    }

    private fun section(title: String, pad: Int): TextView = TextView(context).apply {
        text = title
        textSize = 15f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(COLOR_SLATE)
        setPadding(0, pad, 0, 0)
    }

    private fun options(
        labels: List<String>,
        selected: Int,
        pad: Int,
        change: (Int) -> Unit
    ): RadioGroup {
        val group = RadioGroup(context)
        labels.forEachIndexed { i, label ->
            group.addView(RadioButton(context).apply {
                id = View.generateViewId()
                text = label
                minHeight = pad * 3
                isChecked = i == selected
            })
        }
        group.setOnCheckedChangeListener { rg, id ->
            val idx = rg.indexOfChild(rg.findViewById<View>(id))
            if (idx >= 0) change(idx)
        }
        return group
    }

    private fun setViewEnabledRecursive(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                setViewEnabledRecursive(view.getChildAt(i), enabled)
            }
        }
    }

    companion object {
        private const val COLOR_SLATE = 0xFF393950.toInt()
    }
}

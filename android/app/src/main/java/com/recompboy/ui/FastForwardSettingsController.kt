package com.recompboy.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.recompboy.R
import com.recompboy.input.FastForwardAudioMode
import com.recompboy.input.FastForwardMode
import com.recompboy.input.FastForwardSpeed
import com.recompboy.input.HotkeyAction
import com.recompboy.input.InputProfile
import com.recompboy.input.InputProfileStore

/**
 * Reusable fast-forward settings dialog/sheet usable from both GameActivity
 * (in-game pause drawer, with live ON/OFF quick toggle) and MainActivity
 * (library settings menu).
 */
class FastForwardSettingsController(
    private val context: Context,
    private val store: InputProfileStore,
    private val showDialog: (AlertDialog.Builder) -> AlertDialog,
    private val isFastForwardActive: (() -> Boolean)? = null,
    private val onToggleFastForward: (() -> Boolean)? = null,
    private val onProfileChanged: (InputProfile) -> Unit
) {

    fun open(): AlertDialog {
        var profile = store.load()
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val minTouchHeight = (44 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val quickToggleButton: Button? = if (isFastForwardActive != null && onToggleFastForward != null) {
            Button(context).apply {
                isAllCaps = false
                textSize = 14.5f
                minHeight = minTouchHeight
                setTextColor(Color.WHITE)
            }
        } else {
            null
        }

        lateinit var speedGroup: RadioGroup
        lateinit var modeGroup: RadioGroup
        lateinit var audioGroup: RadioGroup
        lateinit var indicatorCheckBox: CheckBox
        lateinit var summaryText: TextView
        var updatingUi = false

        fun updateToggleAppearance(active: Boolean) {
            val btn = quickToggleButton ?: return
            btn.text = context.getString(
                if (active) R.string.fast_forward_toggle_on else R.string.fast_forward_toggle_off
            )
            val idleColor = if (active) COLOR_ACCENT else COLOR_SLATE
            val focusedColor = if (active) COLOR_ACCENT_FOCUSED else COLOR_ACCENT
            btn.backgroundTintList = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_focused),
                    intArrayOf(android.R.attr.state_pressed),
                    intArrayOf()
                ),
                intArrayOf(focusedColor, focusedColor, idleColor)
            )
        }

        fun refreshUi() {
            updatingUi = true
            quickToggleButton?.let {
                updateToggleAppearance(isFastForwardActive?.invoke() == true)
            }
            val speedIdx = FastForwardSpeed.entries.indexOf(profile.fastForwardSpeed).coerceAtLeast(0)
            (speedGroup.getChildAt(speedIdx) as? RadioButton)?.isChecked = true

            val modeIdx = FastForwardMode.entries.indexOf(profile.fastForwardMode).coerceAtLeast(0)
            (modeGroup.getChildAt(modeIdx) as? RadioButton)?.isChecked = true

            val audioIdx = FastForwardAudioMode.entries.indexOf(profile.fastForwardAudio).coerceAtLeast(0)
            (audioGroup.getChildAt(audioIdx) as? RadioButton)?.isChecked = true

            indicatorCheckBox.isChecked = profile.showFastForwardIndicator

            val directLabel = profile.directFastForward?.displayLabel()
                ?: context.getString(R.string.controls_unbound)
            val hotkeyLabel = profile.formatHotkeyChord(HotkeyAction.FAST_FORWARD)
            summaryText.text = context.getString(
                R.string.fast_forward_shortcuts_summary,
                directLabel,
                hotkeyLabel
            )
            updatingUi = false
        }

        fun commitProfile(updated: InputProfile) {
            if (updated == profile) return
            profile = updated
            store.save(profile)
            onProfileChanged(profile)
            refreshUi()
        }

        if (quickToggleButton != null) {
            quickToggleButton.setOnClickListener {
                val activeNow = onToggleFastForward?.invoke() == true
                updateToggleAppearance(activeNow)
            }
            container.addView(
                quickToggleButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
            )
        }

        container.addView(sectionHeader(context.getString(R.string.fast_forward_section_speed), pad))
        speedGroup = RadioGroup(context).apply {
            for (speed in FastForwardSpeed.entries) {
                addView(RadioButton(context).apply {
                    id = View.generateViewId()
                    text = speed.label
                    minHeight = minTouchHeight
                })
            }
            setOnCheckedChangeListener { group, checkedId ->
                if (updatingUi) return@setOnCheckedChangeListener
                val idx = group.indexOfChild(group.findViewById<View>(checkedId))
                val chosen = FastForwardSpeed.entries.getOrNull(idx) ?: return@setOnCheckedChangeListener
                commitProfile(profile.withFastForwardSpeed(chosen))
            }
        }
        container.addView(speedGroup)

        container.addView(sectionHeader(context.getString(R.string.fast_forward_section_mode), pad))
        container.addView(hintText(context.getString(R.string.fast_forward_mode_hint), density))
        modeGroup = RadioGroup(context).apply {
            for (mode in FastForwardMode.entries) {
                addView(RadioButton(context).apply {
                    id = View.generateViewId()
                    text = mode.label
                    minHeight = minTouchHeight
                })
            }
            setOnCheckedChangeListener { group, checkedId ->
                if (updatingUi) return@setOnCheckedChangeListener
                val idx = group.indexOfChild(group.findViewById<View>(checkedId))
                val chosen = FastForwardMode.entries.getOrNull(idx) ?: return@setOnCheckedChangeListener
                commitProfile(profile.withFastForwardMode(chosen))
            }
        }
        container.addView(modeGroup)

        container.addView(sectionHeader(context.getString(R.string.fast_forward_section_audio), pad))
        container.addView(hintText(context.getString(R.string.fast_forward_audio_hint), density))
        audioGroup = RadioGroup(context).apply {
            for (audio in FastForwardAudioMode.entries) {
                addView(RadioButton(context).apply {
                    id = View.generateViewId()
                    text = audio.label
                    minHeight = minTouchHeight
                })
            }
            setOnCheckedChangeListener { group, checkedId ->
                if (updatingUi) return@setOnCheckedChangeListener
                val idx = group.indexOfChild(group.findViewById<View>(checkedId))
                val chosen = FastForwardAudioMode.entries.getOrNull(idx) ?: return@setOnCheckedChangeListener
                commitProfile(profile.withFastForwardAudio(chosen))
            }
        }
        container.addView(audioGroup)

        indicatorCheckBox = CheckBox(context).apply {
            text = context.getString(R.string.fast_forward_show_indicator)
            minHeight = minTouchHeight
            setOnCheckedChangeListener { _, isChecked ->
                if (updatingUi) return@setOnCheckedChangeListener
                commitProfile(profile.withShowFastForwardIndicator(isChecked))
            }
        }
        container.addView(
            indicatorCheckBox,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        )

        summaryText = TextView(context).apply {
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_HINT)
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        container.addView(summaryText)

        refreshUi()

        return showDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.fast_forward_title)
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.controls_done, null)
        )
    }

    private fun sectionHeader(title: String, pad: Int): TextView = TextView(context).apply {
        text = title
        textSize = 15f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(COLOR_SLATE)
        setPadding(0, pad, 0, pad / 4)
    }

    private fun hintText(body: String, density: Float): TextView = TextView(context).apply {
        text = body
        textSize = 12.5f
        setTextColor(COLOR_HINT)
        setPadding(0, 0, 0, (8 * density).toInt())
    }

    companion object {
        private const val COLOR_SLATE = 0xFF393950.toInt()
        private const val COLOR_ACCENT = 0xFF95204B.toInt()
        private const val COLOR_ACCENT_FOCUSED = 0xFFBA2C60.toInt()
        private const val COLOR_HINT = 0xFF4B4E5C.toInt()
    }
}

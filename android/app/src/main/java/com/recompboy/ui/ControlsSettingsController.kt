package com.recompboy.ui

import android.app.Activity
import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.recompboy.R
import com.recompboy.input.ActionSlot
import com.recompboy.input.HotkeyAction
import com.recompboy.input.InputProfile
import com.recompboy.input.InputProfileStore
import com.recompboy.input.InputRouter
import com.recompboy.input.InputTrigger
import com.recompboy.input.ProfileUpdate
import com.recompboy.input.TurboSpeed

/**
 * Reusable Controls customization dialog/drawer controller usable from both
 * GameActivity (slide-in pause drawer) and MainActivity (library settings).
 */
internal class ControlsSettingsController(
    private val context: Context,
    private val store: InputProfileStore,
    private val showDialog: (AlertDialog.Builder) -> AlertDialog,
    private val touchStore: TouchLayoutStore,
    private val editTouchLayout: () -> Unit,
    private val onHapticsChanged: (Boolean) -> Unit = {},
    private val onProfileChanged: (InputProfile) -> Unit
) {

    fun open(): AlertDialog {
        var profile = store.load()
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        container.addView(styledRowButton().apply {
            setText(R.string.touch_controls)
            setOnClickListener {
                val options = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(pad, pad, pad, pad)
                    addView(styledRowButton().apply {
                        setText(R.string.touch_edit)
                        setOnClickListener { editTouchLayout() }
                    }, rowLayoutParams(density))
                    addView(SwitchCompat(context).apply {
                        setText(R.string.touch_haptics)
                        isChecked = touchStore.hapticsEnabled
                        setOnCheckedChangeListener { _, enabled ->
                            touchStore.hapticsEnabled = enabled
                            onHapticsChanged(enabled)
                        }
                    }, rowLayoutParams(density))
                    addView(hintText(context.getString(R.string.touch_haptics_hint), density))
                }
                showDialog(AlertDialog.Builder(context).setTitle(R.string.touch_controls)
                    .setView(options).setPositiveButton(android.R.string.ok, null))
            }
        }, rowLayoutParams(density))

        val faceplate = GameBoyFaceplateView(context).apply {
            setProfile(profile)
        }
        container.addView(
            faceplate,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * density).toInt()
            }
        )

        val actionButtons = LinkedHashMap<ActionSlot, Button>()
        val hotkeyButtons = LinkedHashMap<HotkeyAction, Button>()
        lateinit var directRewindButton: Button
        lateinit var directFastForwardButton: Button
        lateinit var directGuideButton: Button
        lateinit var hotkeyEnableButton: Button
        lateinit var turboSpeedGroup: RadioGroup
        var updatingTurboRadios = false

        fun refreshUi() {
            faceplate.setProfile(profile)
            for ((slot, btn) in actionButtons) {
                val bound = profile.actionBinding(slot)?.displayLabel()
                    ?: context.getString(R.string.controls_unbound)
                btn.text = "${slot.label}   •   $bound"
            }
            val directRewindLabel = profile.directRewind?.displayLabel()
                ?: context.getString(R.string.controls_unbound)
            directRewindButton.text = "${context.getString(R.string.controls_direct_rewind)}   •   $directRewindLabel"
            val directFastForwardLabel = profile.directFastForward?.displayLabel()
                ?: context.getString(R.string.controls_unbound)
            directFastForwardButton.text = "${context.getString(R.string.controls_direct_fast_forward)}   •   $directFastForwardLabel"
            val directGuideLabel = profile.directGuide?.displayLabel()
                ?: context.getString(R.string.controls_unbound)
            directGuideButton.text = "${context.getString(R.string.controls_direct_guide)}   •   $directGuideLabel"
            val enableLabel = profile.hotkeyEnable?.displayLabel()
                ?: context.getString(R.string.controls_disabled)
            hotkeyEnableButton.text = "${context.getString(R.string.controls_hotkey_enable)}   •   $enableLabel"
            for ((action, btn) in hotkeyButtons) {
                btn.text = "${action.label}   •   ${profile.formatHotkeyChord(action)}"
            }
            updatingTurboRadios = true
            val speedIdx = TurboSpeed.entries.indexOf(profile.turboSpeed).coerceAtLeast(0)
            (turboSpeedGroup.getChildAt(speedIdx) as? RadioButton)?.isChecked = true
            updatingTurboRadios = false
        }

        fun commitUpdate(update: ProfileUpdate) {
            if (update.profile != profile) {
                profile = update.profile
                store.save(profile)
                refreshUi()
                onProfileChanged(profile)
            }
            update.notice?.let { msg ->
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }

        fun openActionCapture(slot: ActionSlot) {
            faceplate.setHighlightedSlot(slot)
            openCaptureDialog(
                title = context.getString(R.string.controls_bind_title, slot.label),
                currentLabel = profile.actionBinding(slot)?.displayLabel()
                    ?: context.getString(R.string.controls_unbound),
                allowClear = slot == ActionSlot.TURBO_A || slot == ActionSlot.TURBO_B,
                onCaptured = { trigger ->
                    commitUpdate(profile.bindAction(slot, trigger))
                }
            )
        }

        faceplate.onSlotTapped = { slot -> openActionCapture(slot) }

        container.addView(sectionHeader(context.getString(R.string.controls_section_actions), pad))
        container.addView(hintText(context.getString(R.string.controls_actions_hint), density))

        for (slot in ActionSlot.entries) {
            val btn = styledRowButton().apply {
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) faceplate.setHighlightedSlot(slot)
                }
                setOnClickListener { openActionCapture(slot) }
            }
            actionButtons[slot] = btn
            container.addView(btn, rowLayoutParams(density))
        }

        container.addView(sectionHeader(context.getString(R.string.controls_section_turbo_speed), pad))
        turboSpeedGroup = RadioGroup(context).apply {
            for (speed in TurboSpeed.entries) {
                addView(RadioButton(context).apply {
                    id = View.generateViewId()
                    text = speed.label
                    minHeight = (44 * density).toInt()
                    setOnFocusChangeListener { _, hasFocus ->
                        if (hasFocus) faceplate.setHighlightedSlot(null)
                    }
                })
            }
            setOnCheckedChangeListener { group, checkedId ->
                if (updatingTurboRadios) return@setOnCheckedChangeListener
                val idx = group.indexOfChild(group.findViewById<View>(checkedId))
                val chosen = TurboSpeed.entries.getOrNull(idx) ?: return@setOnCheckedChangeListener
                commitUpdate(ProfileUpdate(profile.withTurboSpeed(chosen)))
            }
        }
        container.addView(turboSpeedGroup)

        container.addView(sectionHeader(context.getString(R.string.controls_section_direct_shortcuts), pad))
        container.addView(hintText(context.getString(R.string.controls_direct_shortcuts_hint), density))

        directRewindButton = styledRowButton().apply {
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) faceplate.setHighlightedSlot(null)
            }
            setOnClickListener {
                openCaptureDialog(
                    title = context.getString(
                        R.string.controls_bind_title,
                        context.getString(R.string.controls_direct_rewind)
                    ),
                    currentLabel = profile.directRewind?.displayLabel()
                        ?: context.getString(R.string.controls_unbound),
                    allowClear = true,
                    onCaptured = { trigger ->
                        commitUpdate(profile.bindDirectRewind(trigger))
                    }
                )
            }
        }
        container.addView(directRewindButton, rowLayoutParams(density))

        directFastForwardButton = styledRowButton().apply {
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) faceplate.setHighlightedSlot(null)
            }
            setOnClickListener {
                openCaptureDialog(
                    title = context.getString(
                        R.string.controls_bind_title,
                        context.getString(R.string.controls_direct_fast_forward)
                    ),
                    currentLabel = profile.directFastForward?.displayLabel()
                        ?: context.getString(R.string.controls_unbound),
                    allowClear = true,
                    onCaptured = { trigger ->
                        commitUpdate(profile.bindDirectFastForward(trigger))
                    }
                )
            }
        }
        container.addView(directFastForwardButton, rowLayoutParams(density))

        directGuideButton = styledRowButton().apply {
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) faceplate.setHighlightedSlot(null)
            }
            setOnClickListener {
                openCaptureDialog(
                    title = context.getString(
                        R.string.controls_bind_title,
                        context.getString(R.string.controls_direct_guide)
                    ),
                    currentLabel = profile.directGuide?.displayLabel()
                        ?: context.getString(R.string.controls_unbound),
                    allowClear = true,
                    onCaptured = { trigger ->
                        commitUpdate(profile.bindDirectGuide(trigger))
                    }
                )
            }
        }
        container.addView(directGuideButton, rowLayoutParams(density))

        container.addView(sectionHeader(context.getString(R.string.controls_section_hotkeys), pad))
        container.addView(hintText(context.getString(R.string.controls_hotkeys_hint), density))

        hotkeyEnableButton = styledRowButton(accentIdle = true).apply {
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) faceplate.setHighlightedSlot(null)
            }
            setOnClickListener {
                openCaptureDialog(
                    title = context.getString(R.string.controls_bind_title, context.getString(R.string.controls_hotkey_enable)),
                    currentLabel = profile.hotkeyEnable?.displayLabel()
                        ?: context.getString(R.string.controls_disabled),
                    allowClear = true,
                    onCaptured = { trigger ->
                        commitUpdate(profile.bindHotkeyEnable(trigger))
                    }
                )
            }
        }
        container.addView(hotkeyEnableButton, rowLayoutParams(density))

        for (action in HotkeyAction.entries) {
            val btn = styledRowButton().apply {
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) faceplate.setHighlightedSlot(null)
                }
                setOnClickListener {
                    openCaptureDialog(
                        title = context.getString(R.string.controls_bind_title, action.label),
                        currentLabel = profile.formatHotkeyChord(action),
                        allowClear = true,
                        onCaptured = { trigger ->
                            commitUpdate(profile.bindHotkeyAction(action, trigger))
                        }
                    )
                }
            }
            hotkeyButtons[action] = btn
            container.addView(btn, rowLayoutParams(density))
        }

        val resetBtn = styledRowButton().apply {
            text = context.getString(R.string.controls_reset_defaults)
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) faceplate.setHighlightedSlot(null)
            }
            setOnClickListener {
                profile = store.reset()
                refreshUi()
                onProfileChanged(profile)
                Toast.makeText(context, R.string.controls_reset_toast, Toast.LENGTH_SHORT).show()
            }
        }
        container.addView(
            resetBtn,
            rowLayoutParams(density).apply {
                topMargin = (14 * density).toInt()
            }
        )

        refreshUi()

        return showDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.controls_title)
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.controls_done, null)
        )
    }

    private fun openCaptureDialog(
        title: String,
        currentLabel: String,
        allowClear: Boolean,
        onCaptured: (InputTrigger?) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        val pad = (18 * density).toInt()
        var openedAtUptimeMs = Long.MAX_VALUE
        var completed = false
        var l2MustReleaseFirst = false
        var r2MustReleaseFirst = false
        lateinit var dialog: AlertDialog

        fun finishWith(trigger: InputTrigger?) {
            if (completed) return
            completed = true
            dialog.dismiss()
            onCaptured(trigger)
        }

        val captureView = object : LinearLayout(context) {
            override fun onGenericMotionEvent(event: MotionEvent): Boolean {
                if (completed) return true
                val isController = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
                    (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                if (!isController) return super.onGenericMotionEvent(event)

                val lVal = maxOf(
                    sanitizeAxis(event.getAxisValue(MotionEvent.AXIS_LTRIGGER)),
                    sanitizeAxis(event.getAxisValue(MotionEvent.AXIS_BRAKE))
                )
                val rVal = maxOf(
                    sanitizeAxis(event.getAxisValue(MotionEvent.AXIS_RTRIGGER)),
                    sanitizeAxis(event.getAxisValue(MotionEvent.AXIS_GAS))
                )

                val initialWindow = event.eventTime <= openedAtUptimeMs + 80L
                if (lVal <= InputRouter.TRIGGER_RELEASE_THRESHOLD) {
                    l2MustReleaseFirst = false
                } else if (initialWindow && lVal >= InputRouter.TRIGGER_PRESS_THRESHOLD) {
                    l2MustReleaseFirst = true
                } else if (!l2MustReleaseFirst && lVal >= InputRouter.TRIGGER_PRESS_THRESHOLD) {
                    finishWith(InputTrigger.TriggerL2)
                    return true
                }

                if (rVal <= InputRouter.TRIGGER_RELEASE_THRESHOLD) {
                    r2MustReleaseFirst = false
                } else if (initialWindow && rVal >= InputRouter.TRIGGER_PRESS_THRESHOLD) {
                    r2MustReleaseFirst = true
                } else if (!r2MustReleaseFirst && rVal >= InputRouter.TRIGGER_PRESS_THRESHOLD) {
                    finishWith(InputTrigger.TriggerR2)
                    return true
                }
                return true
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            isFocusable = true
            isFocusableInTouchMode = true
            addView(TextView(context).apply {
                text = context.getString(R.string.controls_capture_prompt, currentLabel)
                textSize = 15f
                setTextColor(0xFF222734.toInt())
            })
        }

        val builder = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(captureView)
            .setNegativeButton(android.R.string.cancel, null)

        if (allowClear) {
            builder.setNeutralButton(R.string.controls_clear) { _, _ ->
                finishWith(null)
            }
        }

        dialog = showDialog(builder)
        openedAtUptimeMs = SystemClock.uptimeMillis()
        captureView.requestFocus()

        dialog.setOnKeyListener { d, keyCode, event ->
            if (completed) return@setOnKeyListener true
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) d.cancel()
                return@setOnKeyListener true
            }
            val trigger = InputTrigger.fromKeyCode(keyCode) ?: return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0 &&
                    (event.downTime == 0L || event.downTime >= openedAtUptimeMs)
                ) {
                    finishWith(trigger)
                }
                return@setOnKeyListener true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                return@setOnKeyListener true
            }
            false
        }
    }

    private fun sectionHeader(title: String, pad: Int): TextView = TextView(context).apply {
        text = title
        textSize = 15f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(0xFF393950.toInt())
        setPadding(0, pad, 0, pad / 4)
    }

    private fun hintText(body: String, density: Float): TextView = TextView(context).apply {
        text = body
        textSize = 12.5f
        setTextColor(0xFF4B4E5C.toInt())
        setPadding(0, 0, 0, (8 * density).toInt())
    }

    private fun styledRowButton(accentIdle: Boolean = false): Button = Button(context).apply {
        isAllCaps = false
        textSize = 14.5f
        setTextColor(Color.WHITE)
        val idleColor = if (accentIdle) 0xFF54395A.toInt() else 0xFF393950.toInt()
        backgroundTintList = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_focused),
                intArrayOf(android.R.attr.state_pressed),
                intArrayOf()
            ),
            intArrayOf(0xFF95204B.toInt(), 0xFF95204B.toInt(), idleColor)
        )
    }

    private fun rowLayoutParams(density: Float): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = (4 * density).toInt()
        }

    companion object {
        private fun sanitizeAxis(value: Float): Float =
            if (value.isNaN() || value.isInfinite()) 0f else value.coerceAtLeast(0f)
    }
}

/** Always use the primary activity, even when the settings drawer lives on another display. */
internal class TouchEditorDialog(
    activity: Activity,
    store: TouchLayoutStore,
    restored: Bundle? = null,
    onSaved: () -> Unit = {}
) : Dialog(activity, R.style.Theme_RecompBoy_Fullscreen) {
    private val editor = TouchLayoutEditor(activity)

    init {
        setContentView(editor)
        val target = requireNotNull(window)
        WindowCompat.setDecorFitsSystemWindows(target, false)
        WindowInsetsControllerCompat(target, target.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        editor.setHud(measureTouchHud(activity))
        editor.doOnLayout {
            editor.open(store.load(TouchOrientation.PORTRAIT), store.load(TouchOrientation.LANDSCAPE),
                savedState = restored)
        }
        editor.onCancel = { dismiss() }
        editor.onSave = {
            store.save(it)
            onSaved()
            dismiss()
        }
        setOnCancelListener { editor.cancel() }
    }

    fun draft(): Bundle = editor.exportState()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B || event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) editor.handleBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

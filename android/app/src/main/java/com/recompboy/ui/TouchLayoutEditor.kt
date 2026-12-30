package com.recompboy.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Parcelable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.WindowInsetsCompat
import com.recompboy.R
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-window interactive touch layout preview and editor.
 * Floats a collapsible, dockable toolbar over WP01's resolved geometry without shrinking the canvas.
 * Never writes preferences, never emits gameplay input, and never triggers haptic feedback.
 */
class TouchLayoutEditor @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    /** Invoked only on a valid save, carrying only orientations that changed (including resets). */
    internal var onSave: ((Map<TouchOrientation, TouchLayout>) -> Unit)? = null

    /** Invoked on Cancel, Back, or dismissal with no changes. */
    var onCancel: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val previewView: PreviewCanvasView
    private val toolbarHost: FrameLayout
    private val expandedPanel: ScrollView
    private val expandedCard: LinearLayout
    private val dragHandleStrip: FrameLayout
    private val collapsedPill: LinearLayout

    private val orientationLabel: TextView
    private val dirtyBadge: TextView
    private val selectedLabel: TextView
    private val btnMoveExpanded: Button
    private val btnHideBar: Button
    private val conflictBanner: TextView
    private val selectionRow: LinearLayout
    private val controlScroll: HorizontalScrollView
    private val controlButtons = LinkedHashMap<TouchControl, Button>()
    private val multiButton: Button
    private val selectionHint: TextView
    private val arrangementTools: LinearLayout
    private val arrangementRows = mutableListOf<LinearLayout>()
    private val arrangementButtons = linkedMapOf<TouchArrangement, Button>()
    private val undoButton: Button
    private val sizeRow: LinearLayout
    private val switchRow: LinearLayout
    private val actionRow: LinearLayout
    private val sizeLabel: TextView
    private val sizeValue: TextView
    private val btnMinus: Button
    private val btnPlus: Button
    private val sizeSeek: SeekBar
    private val scaleHint: TextView
    private val switchFf: SwitchCompat
    private val switchRewind: SwitchCompat
    private val btnReset: Button
    private val btnCancel: Button
    private val btnSave: Button

    private val collapsedLabel: TextView
    private val btnExpandBar: Button
    private val btnMoveCollapsed: Button

    private var session: TouchLayoutDraftSession? = null
    private var currentInsets = TouchInsets()
    private var hudOverride: TouchHud? = null
    private var windowOverride: TouchWindow? = null
    private var suppressUiEvents = false
    private var savedBannerNote: String? = null
    private var floatingMode = false
    private var compactToolbar = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        setBackgroundColor(COLOR_WINDOW_BG)
        isHapticFeedbackEnabled = false
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = false

        previewView = PreviewCanvasView(context).apply {
            isHapticFeedbackEnabled = false
            isFocusable = false
        }
        addView(previewView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        toolbarHost = FrameLayout(context).apply {
            isHapticFeedbackEnabled = false
            clipToPadding = false
        }
        addView(toolbarHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Expanded floating toolbar (floats centered in wide landscape; docks top/bottom in portrait/square).
        expandedCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isHapticFeedbackEnabled = false
            background = roundedBox(COLOR_PANEL_BG, COLOR_PANEL_BORDER, dp(1), dp(14))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }

        // Subtle drag-handle pill shown only in wide landscape floating mode.
        dragHandleStrip = FrameLayout(context).apply {
            isHapticFeedbackEnabled = false
            visibility = GONE
            val pill = View(context).apply {
                background = roundedBox(COLOR_PANEL_BORDER, COLOR_PANEL_BORDER, 0, dp(2))
            }
            addView(pill, LayoutParams(dp(36), dp(4), Gravity.CENTER))
        }
        expandedCard.addView(dragHandleStrip, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(14)
        ))

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isHapticFeedbackEnabled = false
        }
        val titleColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isHapticFeedbackEnabled = false
        }
        val titleTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isHapticFeedbackEnabled = false
        }
        orientationLabel = TextView(context).apply {
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        dirtyBadge = TextView(context).apply {
            text = context.getString(R.string.touch_editor_dirty_badge)
            setTextColor(COLOR_INK)
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            background = roundedBox(COLOR_ACCENT, COLOR_ACCENT, 0, dp(6))
            setPadding(dp(6), dp(1), dp(6), dp(1))
            visibility = GONE
        }
        titleTop.addView(orientationLabel, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        titleTop.addView(dirtyBadge, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(6) })

        selectedLabel = TextView(context).apply {
            setTextColor(COLOR_TEXT_SECONDARY)
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleColumn.addView(titleTop)
        titleColumn.addView(selectedLabel)
        installFloatingDrag(dragHandleStrip)
        installFloatingDrag(titleColumn)
        headerRow.addView(titleColumn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        btnMoveExpanded = toolbarButton(context.getString(R.string.touch_editor_toolbar_move_bottom)) {
            toggleToolbarDock()
        }
        btnHideBar = toolbarButton(context.getString(R.string.touch_editor_toolbar_hide)) {
            setToolbarExpanded(false)
        }
        headerRow.addView(btnMoveExpanded, compactBtnLp(marginStartDp = 6))
        headerRow.addView(btnHideBar, compactBtnLp(marginStartDp = 6))
        expandedCard.addView(headerRow, matchWrapLp())

        conflictBanner = TextView(context).apply {
            setTextColor(COLOR_CONFLICT_TEXT)
            textSize = 11.5f
            background = roundedBox(COLOR_CONFLICT_BG, COLOR_CONFLICT_STROKE, dp(1), dp(8))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = GONE
        }
        expandedCard.addView(conflictBanner, matchWrapLp(topMarginDp = 6))

        selectionRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        multiButton = toolbarButton(context.getString(R.string.touch_multi)) {
            session?.let { it.setMultiSelect(!it.selectingMultiple) }
            savedBannerNote = null
            refreshUi()
        }
        selectionRow.addView(multiButton, compactBtnLp())
        selectionHint = TextView(context).apply {
            setTextColor(COLOR_TEXT_SECONDARY)
            textSize = 12f
            setPadding(dp(8), 0, 0, 0)
        }
        selectionRow.addView(selectionHint, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        expandedCard.addView(selectionRow, matchWrapLp(topMarginDp = 4))

        // Named control list — allows selecting overlapped or too-large controls.
        controlScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isHapticFeedbackEnabled = false
            clipToPadding = false
        }
        val controlRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isHapticFeedbackEnabled = false
        }
        for (control in TouchControl.entries) {
            val chip = toolbarButton(controlLabel(control)) {
                session?.let { s ->
                    if (s.selectingMultiple) s.toggleSelection(control) else s.selectControl(control)
                    savedBannerNote = null
                    refreshUi()
                }
            }.apply {
                minWidth = dp(48)
                minimumWidth = dp(48)
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }
            controlButtons[control] = chip
            controlRow.addView(chip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(48)
            ).apply {
                marginEnd = dp(6)
            })
        }
        controlScroll.addView(controlRow)
        expandedCard.addView(controlScroll, matchWrapLp(topMarginDp = 6))

        // Size slider + minus/plus buttons for the selected control.
        sizeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isHapticFeedbackEnabled = false
        }
        sizeLabel = TextView(context).apply {
            text = context.getString(R.string.touch_editor_size_label)
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
        }
        btnMinus = toolbarButton(context.getString(R.string.touch_editor_size_minus)) {
            adjustSelectedScale(-1)
        }.apply {
            contentDescription = context.getString(R.string.touch_editor_size_decrease_cd)
            textSize = 18f
            minWidth = dp(48)
            minimumWidth = dp(48)
            setPadding(0, 0, 0, 0)
        }
        sizeSeek = SeekBar(context).apply {
            max = (TOUCH_SCALE_MAX - TOUCH_SCALE_MIN) / TOUCH_SCALE_STEP
            isHapticFeedbackEnabled = false
            isFocusable = true
            isFocusableInTouchMode = false
            contentDescription = context.getString(R.string.touch_editor_size_slider_cd)
            progressTintList = ColorStateList.valueOf(COLOR_ACCENT)
            thumbTintList = ColorStateList.valueOf(COLOR_ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(COLOR_PANEL_BORDER)
            background = focusOnlyBackground(dp(8))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser || suppressUiEvents) return
                    val s = session ?: return
                    val control = s.selectedControl ?: return
                    val percent = TOUCH_SCALE_MIN + progress * TOUCH_SCALE_STEP
                    if (s.setScale(control, percent)) {
                        savedBannerNote = null
                        refreshUi()
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        }
        btnPlus = toolbarButton(context.getString(R.string.touch_editor_size_plus)) {
            adjustSelectedScale(1)
        }.apply {
            contentDescription = context.getString(R.string.touch_editor_size_increase_cd)
            textSize = 18f
            minWidth = dp(48)
            minimumWidth = dp(48)
            setPadding(0, 0, 0, 0)
        }
        sizeValue = TextView(context).apply {
            setTextColor(COLOR_ACCENT)
            textSize = 12.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.END
            minWidth = dp(44)
        }
        sizeRow.addView(sizeLabel)
        sizeRow.addView(btnMinus, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(6) })
        sizeRow.addView(sizeSeek, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        })
        sizeRow.addView(btnPlus, LinearLayout.LayoutParams(dp(48), dp(48)))
        sizeRow.addView(sizeValue, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(4) })
        expandedCard.addView(sizeRow, matchWrapLp(topMarginDp = 4))

        scaleHint = TextView(context).apply {
            setTextColor(COLOR_TEXT_SECONDARY)
            textSize = 11f
            visibility = GONE
        }
        expandedCard.addView(scaleHint, matchWrapLp(topMarginDp = 2))

        // Shortcut visibility switches (independent; retain coordinates when hidden).
        switchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isHapticFeedbackEnabled = false
        }
        switchFf = editorSwitch(
            context.getString(R.string.touch_editor_switch_ff),
            context.getString(R.string.touch_editor_switch_ff_cd)
        ) { checked ->
            if (suppressUiEvents) return@editorSwitch
            session?.let { s ->
                if (s.setShortcutVisible(TouchControl.FAST_FORWARD, checked)) {
                    savedBannerNote = null
                    refreshUi()
                }
            }
        }
        switchRewind = editorSwitch(
            context.getString(R.string.touch_editor_switch_rewind),
            context.getString(R.string.touch_editor_switch_rewind_cd)
        ) { checked ->
            if (suppressUiEvents) return@editorSwitch
            session?.let { s ->
                if (s.setShortcutVisible(TouchControl.REWIND, checked)) {
                    savedBannerNote = null
                    refreshUi()
                }
            }
        }
        switchRow.addView(switchFf, LinearLayout.LayoutParams(0, dp(48), 1f))
        switchRow.addView(switchRewind, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) })
        expandedCard.addView(switchRow, matchWrapLp(topMarginDp = 2))

        arrangementTools = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fun arrangeButton(action: TouchArrangement, label: Int): Button =
            toolbarButton(context.getString(label)) {
                val s = session ?: return@toolbarButton
                savedBannerNote = when {
                    s.arrange(action) -> null
                    action == TouchArrangement.MATCH_SIZE -> context.getString(R.string.touch_size_limit)
                    else -> context.getString(R.string.touch_space_limit)
                }
                refreshUi()
            }.also { arrangementButtons[action] = it }
        fun addTools(vararg buttons: Button) {
            val row = LinearLayout(context)
            for ((index, button) in buttons.withIndex()) {
                button.setPadding(dp(3), 0, dp(3), 0)
                row.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    if (index > 0) marginStart = dp(5)
                })
            }
            arrangementRows.add(row)
            arrangementTools.addView(row, matchWrapLp(topMarginDp = 4))
        }
        undoButton = toolbarButton(context.getString(R.string.touch_undo)) {
            session?.undoArrangement()
            savedBannerNote = null
            refreshUi()
        }
        addTools(
            arrangeButton(TouchArrangement.ROW, R.string.touch_align_row),
            arrangeButton(TouchArrangement.COLUMN, R.string.touch_align_column),
            arrangeButton(TouchArrangement.MATCH_SIZE, R.string.touch_match_size)
        )
        addTools(
            arrangeButton(TouchArrangement.HORIZONTAL_GAPS, R.string.touch_space_horizontal),
            arrangeButton(TouchArrangement.VERTICAL_GAPS, R.string.touch_space_vertical),
            undoButton
        )
        expandedCard.addView(arrangementTools, matchWrapLp())

        // Action row: Reset this layout, Cancel, Save.
        actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isHapticFeedbackEnabled = false
        }
        btnReset = toolbarButton(context.getString(R.string.touch_editor_reset)) {
            session?.let { s ->
                s.resetCurrentLayout()
                savedBannerNote = null
                refreshUi()
            }
        }
        btnCancel = toolbarButton(context.getString(R.string.touch_editor_cancel)) {
            cancel()
        }
        btnSave = toolbarButton(context.getString(R.string.touch_editor_save)) {
            attemptSave()
        }
        actionRow.addView(btnReset, compactBtnLp())
        actionRow.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        actionRow.addView(btnCancel, compactBtnLp(marginStartDp = 6))
        actionRow.addView(btnSave, compactBtnLp(marginStartDp = 6))
        expandedCard.addView(actionRow, matchWrapLp(topMarginDp = 6))

        expandedPanel = ScrollView(context).apply {
            isFillViewport = false
            isHapticFeedbackEnabled = false
            isVerticalScrollBarEnabled = true
            addView(expandedCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        toolbarHost.addView(expandedPanel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Collapsed floating chip leaves almost the entire canvas unobstructed.
        collapsedPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isHapticFeedbackEnabled = false
            background = roundedBox(COLOR_PANEL_BG, COLOR_PANEL_BORDER, dp(1), dp(14))
            setPadding(dp(10), dp(4), dp(6), dp(4))
            visibility = GONE
        }
        collapsedLabel = TextView(context).apply {
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, dp(6), 0)
        }
        btnMoveCollapsed = toolbarButton(context.getString(R.string.touch_editor_toolbar_move_bottom)) {
            toggleToolbarDock()
        }
        btnExpandBar = toolbarButton(context.getString(R.string.touch_editor_toolbar_show)) {
            setToolbarExpanded(true)
        }
        collapsedPill.addView(collapsedLabel, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginEnd = dp(4) })
        collapsedPill.addView(btnMoveCollapsed, compactBtnLp())
        collapsedPill.addView(btnExpandBar, compactBtnLp(marginStartDp = 4))
        toolbarHost.addView(
            collapsedPill,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL)
        )

        disableHapticsRecursively(this)
    }

    /**
     * Initializes the editor from saved portrait and landscape snapshots (or restores [savedState]).
     * Pass [window] when the host supplies game-window metrics (for example from Library or a
     * companion display).
     */
    internal fun open(
        savedPortrait: TouchLayout = TouchLayout(),
        savedLandscape: TouchLayout = TouchLayout(),
        window: TouchWindow? = null,
        savedState: Bundle? = null
    ) {
        if (window != null) {
            windowOverride = window
            currentInsets = window.insets
            hudOverride = window.hud
        } else {
            windowOverride = null
        }
        val activeWindow = window ?: buildWindowFromView(width, height)
        val restored = savedState?.let(::decodeEditorBundle)
        session = if (restored != null) {
            TouchLayoutDraftSession.restore(restored, activeWindow)
        } else {
            TouchLayoutDraftSession(
                savedPortrait = savedPortrait,
                savedLandscape = savedLandscape,
                initialWindow = activeWindow
            )
        }
        savedBannerNote = null
        updateToolbarPlacement()
        refreshUi()
    }

    /** Supplies measured HUD sizes from the gameplay layout so previews match real buttons. */
    internal fun setHud(hud: TouchHud) {
        hudOverride = hud
        val current = windowOverride
        if (current != null) {
            setWindowMetrics(TouchWindow(current.width, current.height, current.density, current.insets, hud, current.portrait))
        } else {
            applyCurrentWindow()
        }
    }

    /** Supplies exact game-window metrics when hosting outside the full game surface. */
    internal fun setWindowMetrics(window: TouchWindow) {
        windowOverride = window
        currentInsets = window.insets
        hudOverride = window.hud
        val s = session ?: return
        if (s.setWindow(window)) {
            savedBannerNote = null
        }
        updateToolbarPlacement()
        refreshUi()
    }

    /** Discards unsaved edits, rolls back any active drag, and notifies [onCancel]. */
    fun cancel() {
        session?.cancel()
        onCancel?.invoke()
    }

    /** Convenience hook for Activity/modal Back and gamepad B handling. */
    fun handleBack(): Boolean {
        cancel()
        return true
    }

    /** Exports full draft state for host-managed activity recreation. */
    fun exportState(): Bundle {
        val s = session ?: return Bundle()
        return encodeEditorBundle(s.snapshot())
    }

    internal fun importState(bundle: Bundle) {
        val snapshot = decodeEditorBundle(bundle) ?: return
        val activeWindow = windowOverride ?: buildWindowFromView(width, height)
        session = TouchLayoutDraftSession.restore(snapshot, activeWindow)
        savedBannerNote = null
        updateToolbarPlacement()
        refreshUi()
    }

    override fun onSaveInstanceState(): Parcelable {
        return Bundle().apply {
            putParcelable(KEY_SUPER_STATE, super.onSaveInstanceState())
            session?.let { putBundle(KEY_EDITOR_STATE, encodeEditorBundle(it.snapshot())) }
        }
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state is Bundle) {
            @Suppress("DEPRECATION")
            val superState = state.getParcelable<Parcelable>(KEY_SUPER_STATE)
            super.onRestoreInstanceState(superState)
            state.getBundle(KEY_EDITOR_STATE)?.let(::importState)
        } else {
            super.onRestoreInstanceState(state)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val measuredW = MeasureSpec.getSize(widthMeasureSpec)
        val measuredH = MeasureSpec.getSize(heightMeasureSpec)
        if (measuredW > 0 && measuredH > 0) {
            val prevFloating = floatingMode
            val prevCompact = compactToolbar
            updateToolbarPlacement(measuredW, measuredH, requestRelayout = false)
            if (expandedPanel.visibility == VISIBLE && expandedPanel.layoutParams.height != LayoutParams.WRAP_CONTENT) {
                expandedPanel.layoutParams.height = LayoutParams.WRAP_CONTENT
            }
            if (prevFloating != floatingMode || prevCompact != compactToolbar) {
                forceToolbarRelayout()
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (measuredW > 0 && measuredH > 0 && expandedPanel.visibility == VISIBLE) {
            val maxBarH = maxExpandedBarHeight(measuredH)
            if (expandedCard.measuredHeight > maxBarH && expandedPanel.layoutParams.height != maxBarH) {
                expandedPanel.layoutParams.height = maxBarH
                expandedPanel.forceLayout()
                toolbarHost.forceLayout()
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            toolbarHost.translationX = 0f
            toolbarHost.translationY = 0f
        }
        if (windowOverride == null && w > 0 && h > 0) {
            applyCurrentWindow(w, h)
        } else {
            updateToolbarPlacement(w, h)
        }
        if (isInLayout) {
            post {
                updateToolbarPlacement()
                forceToolbarRelayout()
                expandedCard.requestLayout()
            }
        }
    }

    override fun onApplyWindowInsets(windowInsets: WindowInsets): WindowInsets {
        val safe = WindowInsetsCompat.toWindowInsetsCompat(windowInsets, this)
            .getInsets(WindowInsetsCompat.Type.displayCutout())
        val next = TouchInsets(safe.left, safe.top, safe.right, safe.bottom)
        if (windowOverride == null && currentInsets != next) {
            currentInsets = next
            applyCurrentWindow()
            if (isInLayout) {
                post {
                    updateToolbarPlacement()
                    forceToolbarRelayout()
                    expandedCard.requestLayout()
                }
            }
        }
        return super.onApplyWindowInsets(windowInsets)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            if (session?.cancelDrag() == true) {
                refreshUi()
            }
        }
    }

    override fun onDetachedFromWindow() {
        session?.cancelDrag()
        super.onDetachedFromWindow()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            event.startTracking()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && event.isTracking && !event.isCanceled) {
            return handleBack()
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun applyCurrentWindow(w: Int = width, h: Int = height) {
        val s = session ?: return
        val next = buildWindowFromView(w, h)
        if (s.setWindow(next)) {
            savedBannerNote = null
        }
        updateToolbarPlacement(w, h)
        refreshUi()
    }

    private fun buildWindowFromView(w: Int, h: Int): TouchWindow {
        val safeW = w.coerceAtLeast(0)
        val safeH = h.coerceAtLeast(0)
        val hud = hudOverride
        return if (hud != null) {
            TouchWindow(safeW, safeH, density, currentInsets, hud)
        } else {
            TouchWindow(safeW, safeH, density, currentInsets)
        }
    }

    private fun adjustSelectedScale(deltaSteps: Int) {
        val s = session ?: return
        val control = s.selectedControl ?: return
        if (s.stepScale(control, deltaSteps)) {
            savedBannerNote = null
            refreshUi()
        }
    }

    private fun setToolbarExpanded(expanded: Boolean) {
        val s = session ?: return
        s.toolbarExpanded = expanded
        toolbarHost.translationX = 0f
        toolbarHost.translationY = 0f
        updateToolbarPlacement()
        refreshUi()
    }

    private fun toggleToolbarDock() {
        val s = session ?: return
        s.toolbarAtBottom = !s.toolbarAtBottom
        toolbarHost.translationX = 0f
        toolbarHost.translationY = 0f
        updateToolbarPlacement()
        refreshUi()
    }

    private fun attemptSave() {
        val s = session ?: return
        when (val result = s.save()) {
            is TouchSaveResult.Saved -> {
                onSave?.invoke(result.changes)
            }
            is TouchSaveResult.Blocked -> {
                savedBannerNote = formatValidationMessage(result.issues)
                s.toolbarExpanded = true
                updateToolbarPlacement()
                refreshUi()
                announceForAccessibility(savedBannerNote)
            }
        }
    }

    private fun isFloatingLandscape(viewW: Int = width, viewH: Int = height): Boolean {
        val safeW = (viewW - currentInsets.left - currentInsets.right).coerceAtLeast(0)
        return viewW > viewH && safeW >= dp(560)
    }

    private fun installFloatingDrag(handle: View) {
        var dragging = false
        var startRawX = 0f
        var startRawY = 0f
        var startTx = 0f
        var startTy = 0f
        handle.setOnTouchListener { v, event ->
            if (!floatingMode || session?.toolbarExpanded == false) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = false
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startTx = toolbarHost.translationX
                    startTy = toolbarHost.translationY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!dragging && (abs(dx) >= touchSlop || abs(dy) >= touchSlop)) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        val pad = dp(8)
                        val minLeft = (currentInsets.left + pad).toFloat()
                        val maxLeft = (width - currentInsets.right - pad - toolbarHost.width).toFloat().coerceAtLeast(minLeft)
                        val minTop = (currentInsets.top + pad).toFloat()
                        val maxTop = (height - currentInsets.bottom - pad - toolbarHost.height).toFloat().coerceAtLeast(minTop)
                        toolbarHost.translationX = (startTx + dx).coerceIn(minLeft - toolbarHost.left, maxLeft - toolbarHost.left)
                        toolbarHost.translationY = (startTy + dy).coerceIn(minTop - toolbarHost.top, maxTop - toolbarHost.top)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) v.performClick()
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    true
                }
                else -> false
            }
        }
    }

    private fun forceToolbarRelayout() {
        for (i in 0 until expandedCard.childCount) {
            expandedCard.getChildAt(i).forceLayout()
        }
        expandedCard.forceLayout()
        expandedPanel.forceLayout()
        toolbarHost.forceLayout()
    }

    private fun applyCompactMode(compact: Boolean) {
        if (compactToolbar == compact) return
        compactToolbar = compact
        val btnH = dp(if (compact) 40 else 48)
        val gapSm = dp(if (compact) 3 else 4)
        val gapMd = dp(if (compact) 4 else 6)
        expandedCard.setPadding(dp(10), dp(if (compact) 6 else 8), dp(10), dp(if (compact) 6 else 8))
        fun resize(view: View) {
            view.minimumHeight = btnH
            if (view is TextView) view.minHeight = btnH
            view.layoutParams?.let { lp ->
                if (lp.height != btnH) {
                    lp.height = btnH
                    view.layoutParams = lp
                }
            }
        }
        fun topMargin(view: View, margin: Int) {
            (view.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != margin) {
                    lp.topMargin = margin
                    view.layoutParams = lp
                }
            }
        }
        resize(btnMoveExpanded)
        resize(btnHideBar)
        resize(multiButton)
        controlButtons.values.forEach(::resize)
        resize(btnMinus)
        resize(sizeSeek)
        resize(btnPlus)
        resize(switchFf)
        resize(switchRewind)
        arrangementButtons.values.forEach(::resize)
        resize(undoButton)
        resize(btnReset)
        resize(btnCancel)
        resize(btnSave)
        topMargin(selectionRow, gapSm)
        topMargin(controlScroll, gapMd)
        topMargin(sizeRow, gapSm)
        arrangementRows.forEach { topMargin(it, gapSm) }
        topMargin(actionRow, gapMd)
    }

    private fun maxExpandedBarHeight(viewH: Int = height): Int {
        if (viewH <= 0) return LayoutParams.WRAP_CONTENT
        return if (floatingMode) {
            (viewH - currentInsets.top - currentInsets.bottom - dp(16)).coerceAtLeast(dp(120))
        } else {
            (viewH * 0.62f).roundToInt()
        }
    }

    private fun updateToolbarPlacement(
        viewW: Int = width,
        viewH: Int = height,
        requestRelayout: Boolean = true
    ) {
        val atBottom = session?.toolbarAtBottom == true
        val expanded = session?.toolbarExpanded != false
        val floating = isFloatingLandscape(viewW, viewH)
        if (floating != floatingMode) {
            floatingMode = floating
            toolbarHost.translationX = 0f
            toolbarHost.translationY = 0f
        }
        val lp = toolbarHost.layoutParams as LayoutParams
        val pad = dp(8)
        if (floating) {
            val safeW = (viewW - currentInsets.left - currentInsets.right).coerceAtLeast(0)
            val gameW = (viewH * (160f / 144f)).roundToInt()
            val cardW = minOf(dp(396), gameW).coerceAtMost((safeW - 2 * pad).coerceAtLeast(dp(240)))
            val minLeft = currentInsets.left + pad
            val maxLeft = (viewW - currentInsets.right - pad - cardW).coerceAtLeast(minLeft)
            val cardLeft = ((viewW - cardW) / 2).coerceIn(minLeft, maxLeft)
            lp.width = cardW
            @Suppress("RtlHardcoded")
            lp.gravity = Gravity.LEFT or (if (atBottom) Gravity.BOTTOM else Gravity.TOP)
            lp.leftMargin = cardLeft
            lp.rightMargin = 0
            lp.topMargin = if (atBottom) 0 else currentInsets.top + pad
            lp.bottomMargin = if (atBottom) currentInsets.bottom + pad else 0
            if (toolbarHost.paddingLeft != 0 || toolbarHost.paddingTop != 0 ||
                toolbarHost.paddingRight != 0 || toolbarHost.paddingBottom != 0
            ) {
                toolbarHost.setPadding(0, 0, 0, 0)
            }
            dragHandleStrip.visibility = VISIBLE
            applyCompactMode(viewH > 0 && viewH < dp(460))
        } else {
            lp.width = LayoutParams.MATCH_PARENT
            lp.gravity = if (atBottom) Gravity.BOTTOM else Gravity.TOP
            lp.leftMargin = 0
            lp.rightMargin = 0
            lp.topMargin = 0
            lp.bottomMargin = 0
            val pLeft = currentInsets.left + pad
            val pTop = if (atBottom) pad else currentInsets.top + pad
            val pRight = currentInsets.right + pad
            val pBottom = if (atBottom) currentInsets.bottom + pad else pad
            if (toolbarHost.paddingLeft != pLeft || toolbarHost.paddingTop != pTop ||
                toolbarHost.paddingRight != pRight || toolbarHost.paddingBottom != pBottom
            ) {
                toolbarHost.setPadding(pLeft, pTop, pRight, pBottom)
            }
            toolbarHost.translationX = 0f
            toolbarHost.translationY = 0f
            dragHandleStrip.visibility = GONE
            applyCompactMode(false)
        }
        if (requestRelayout) {
            toolbarHost.layoutParams = lp
        }
        expandedPanel.visibility = if (expanded) VISIBLE else GONE
        collapsedPill.visibility = if (expanded) GONE else VISIBLE

        if (requestRelayout) {
            val maxBarHeight = maxExpandedBarHeight(viewH)
            val expandedLp = expandedPanel.layoutParams
            if (viewH > 0 && expandedCard.measuredHeight > maxBarHeight) {
                expandedLp.height = maxBarHeight
            } else {
                expandedLp.height = LayoutParams.WRAP_CONTENT
            }
            expandedPanel.layoutParams = expandedLp
        }

        val moveText = context.getString(
            if (atBottom) R.string.touch_editor_toolbar_move_top else R.string.touch_editor_toolbar_move_bottom
        )
        btnMoveExpanded.text = moveText
        btnMoveCollapsed.text = moveText
    }

    private fun refreshUi() {
        val s = session ?: return
        val resolved = s.resolved
        val issues = s.validationIssues()
        val activeConflicts = resolved.conflicts.flatMap { conflict ->
            listOfNotNull(conflict.control, conflict.other)
        }.toSet()
        val selected = s.selectedControl
        val selectedVisible = selected != null && s.isControlVisible(selected)
        val scale = if (selected != null) s.scalePercentOf(selected) else 100

        orientationLabel.text = orientationLabel(s.orientation)
        dirtyBadge.visibility = if (s.hasAnyChanges()) VISIBLE else GONE

        val multi = s.selectingMultiple
        val selection = s.selection
        val count = selection.size
        val reference = selection.firstOrNull()?.let(::controlLabel)
        multiButton.setText(if (multi) R.string.touch_done_selecting else R.string.touch_multi)
        // Keep tools in place when a row needs spacing immediately after alignment.
        val conflict = issues.firstOrNull()?.takeIf { it.orientation == s.orientation }?.conflict
        val warning = if (!multi || savedBannerNote != null) null else conflict?.let {
            val target = when (it.problem) {
                TouchProblem.OVERLAP -> it.other?.let(::controlLabel)
                TouchProblem.BADGE -> context.getString(R.string.touch_badge_label)
                TouchProblem.TOO_LARGE -> null
            }
            if (target == null) context.getString(R.string.touch_shrink, controlLabel(it.control))
            else context.getString(R.string.touch_overlap, controlLabel(it.control), target)
        }
        selectionHint.setTextColor(if (warning != null) COLOR_CONFLICT_TEXT else COLOR_TEXT_SECONDARY)
        selectionHint.text = warning ?: when {
            !multi -> context.getString(R.string.touch_move_hint)
            count < 2 -> context.getString(R.string.touch_select_hint)
            count == 2 -> context.getString(R.string.touch_gap_hint)
            else -> context.getString(R.string.touch_arrange_hint)
        }
        sizeRow.visibility = if (multi) GONE else VISIBLE
        switchRow.visibility = if (multi) GONE else VISIBLE
        arrangementTools.visibility = if (multi) VISIBLE else GONE
        for ((action, button) in arrangementButtons) {
            button.isEnabled = count >= action.minimum
            button.alpha = if (button.isEnabled) 1f else .45f
        }
        undoButton.isEnabled = s.canUndoArrangement
        undoButton.alpha = if (undoButton.isEnabled) 1f else .45f
        selectedLabel.text = when {
            multi && reference != null -> context.getString(R.string.touch_selection, count, reference)
            multi -> context.getString(R.string.touch_multi)
            selected == null -> context.getString(R.string.touch_editor_collapsed_none_format, orientationLabel(s.orientation))
            selectedVisible -> context.getString(R.string.touch_editor_selected_scale_format, controlLabel(selected), scale)
            else -> context.getString(R.string.touch_editor_selected_hidden_format, controlLabel(selected))
        }

        // Conflict banner
        val message = savedBannerNote ?: if (issues.isNotEmpty()) formatValidationMessage(issues) else null
        if (message != null && warning == null) {
            conflictBanner.text = message
            conflictBanner.visibility = VISIBLE
        } else {
            conflictBanner.visibility = GONE
        }

        // Collapsed status chip
        collapsedLabel.text = if (issues.isNotEmpty()) {
            context.getString(R.string.touch_editor_collapsed_conflict_format, orientationLabel(s.orientation), issues.size)
        } else if (multi) {
            selectedLabel.text
        } else if (selected != null && selectedVisible) {
            context.getString(R.string.touch_editor_collapsed_format, orientationLabel(s.orientation), controlLabel(selected), scale)
        } else {
            context.getString(R.string.touch_editor_collapsed_none_format, orientationLabel(s.orientation))
        }
        collapsedLabel.setTextColor(if (issues.isNotEmpty()) COLOR_CONFLICT_TEXT else COLOR_TEXT_PRIMARY)

        // Named control chips
        for ((control, chip) in controlButtons) {
            val isSelected = control in selection
            chip.isSelected = isSelected
            val isVisible = s.isControlVisible(control)
            val isConflict = control in activeConflicts
            val name = controlLabel(control)
            val label = buildString {
                if (isConflict) append("! ")
                if (isVisible) append(name)
                else append(context.getString(R.string.touch_editor_hidden_chip_format, name))
            }
            chip.text = label
            chip.contentDescription = when {
                isConflict -> context.getString(R.string.touch_editor_control_conflict_cd, name)
                !isVisible -> context.getString(R.string.touch_editor_control_hidden_cd, name)
                else -> name
            }
            chip.isEnabled = !multi || isVisible
            chip.alpha = if (isVisible || isSelected) 1f else 0.65f
            chip.background = buttonBackground(
                fill = when {
                    isSelected -> COLOR_BERRY
                    isConflict -> COLOR_CONFLICT_BG
                    else -> COLOR_BUTTON_BG
                },
                stroke = when {
                    isConflict -> COLOR_CONFLICT_STROKE
                    isSelected -> COLOR_ACCENT
                    else -> COLOR_PANEL_BORDER
                }
            )
            chip.setTextColor(if (isConflict && !isSelected) COLOR_CONFLICT_TEXT else COLOR_TEXT_PRIMARY)
        }

        // Scale controls
        suppressUiEvents = true
        sizeSeek.isEnabled = selectedVisible
        btnMinus.isEnabled = selectedVisible && scale > TOUCH_SCALE_MIN
        btnPlus.isEnabled = selectedVisible && scale < TOUCH_SCALE_MAX
        sizeSeek.progress = ((scale - TOUCH_SCALE_MIN) / TOUCH_SCALE_STEP).coerceIn(0, sizeSeek.max)
        sizeValue.text = context.getString(R.string.touch_editor_size_value_format, scale)
        sizeRowAlpha(if (selectedVisible) 1f else 0.45f)
        if (!multi && selected != null && !selectedVisible) {
            scaleHint.text = context.getString(R.string.touch_editor_hidden_scale_hint, controlLabel(selected))
            scaleHint.visibility = VISIBLE
        } else {
            scaleHint.visibility = GONE
        }

        switchFf.isChecked = s.activeLayout.showFastForward
        switchRewind.isChecked = s.activeLayout.showRewind
        suppressUiEvents = false

        // Save button clearly reflects blocked vs ready state while staying focusable for feedback.
        val blocked = issues.isNotEmpty()
        btnSave.background = buttonBackground(
            fill = if (blocked) COLOR_BUTTON_DISABLED else COLOR_SAVE_BG,
            stroke = if (blocked) COLOR_CONFLICT_STROKE else COLOR_SAVE_BORDER
        )
        btnSave.setTextColor(if (blocked) COLOR_CONFLICT_TEXT else Color.WHITE)
        btnSave.contentDescription = if (blocked) {
            context.getString(R.string.touch_editor_save_blocked_cd)
        } else {
            context.getString(R.string.touch_editor_save)
        }

        previewView.updateState(resolved, selection, activeConflicts)
        previewView.invalidate()
        expandedPanel.post { updateToolbarMaxHeight() }
    }

    private fun updateToolbarMaxHeight() {
        if (height <= 0 || expandedPanel.visibility != VISIBLE) return
        val maxBarHeight = maxExpandedBarHeight()
        val lp = expandedPanel.layoutParams
        val desired = if (expandedCard.measuredHeight > maxBarHeight) maxBarHeight else LayoutParams.WRAP_CONTENT
        if (lp.height != desired) {
            lp.height = desired
            expandedPanel.layoutParams = lp
        }
    }

    private fun sizeRowAlpha(alpha: Float) {
        sizeLabel.alpha = alpha
        sizeSeek.alpha = alpha
        btnMinus.alpha = alpha
        btnPlus.alpha = alpha
        sizeValue.alpha = alpha
    }

    private fun formatValidationMessage(issues: List<TouchValidationIssue>): String {
        val s = session ?: return ""
        val lines = LinkedHashSet<String>()
        val otherOrientation = issues.firstOrNull { it.orientation != s.orientation }?.orientation
        for (issue in issues) {
            val orient = orientationLabel(issue.orientation)
            val ctrl = controlLabel(issue.conflict.control)
            val isShortcut = issue.conflict.control == TouchControl.FAST_FORWARD ||
                issue.conflict.control == TouchControl.REWIND
            val line = when (issue.conflict.problem) {
                TouchProblem.OVERLAP -> {
                    val other = issue.conflict.other?.let(::controlLabel) ?: ""
                    context.getString(R.string.touch_editor_conflict_overlap, orient, ctrl, other)
                }
                TouchProblem.BADGE -> context.getString(
                    if (isShortcut) R.string.touch_editor_conflict_badge_shortcut
                    else R.string.touch_editor_conflict_badge,
                    orient, ctrl
                )
                TouchProblem.TOO_LARGE -> context.getString(
                    R.string.touch_editor_conflict_too_large, orient, ctrl
                )
            }
            lines.add(line)
        }
        if (otherOrientation != null) {
            lines.add(context.getString(R.string.touch_editor_other_conflict_hint, orientationLabel(otherOrientation)))
        }
        return lines.joinToString("\n")
    }

    private fun orientationLabel(orientation: TouchOrientation): String = when (orientation) {
        TouchOrientation.PORTRAIT -> context.getString(R.string.touch_editor_orientation_portrait)
        TouchOrientation.LANDSCAPE -> context.getString(R.string.touch_editor_orientation_landscape)
    }

    private fun controlLabel(control: TouchControl): String = when (control) {
        TouchControl.DPAD -> context.getString(R.string.touch_editor_control_dpad)
        TouchControl.A -> context.getString(R.string.touch_editor_control_a)
        TouchControl.B -> context.getString(R.string.touch_editor_control_b)
        TouchControl.SELECT -> context.getString(R.string.touch_editor_control_select)
        TouchControl.START -> context.getString(R.string.touch_editor_control_start)
        TouchControl.MENU -> context.getString(R.string.menu)
        TouchControl.FAST_FORWARD -> context.getString(R.string.touch_editor_control_fast_forward)
        TouchControl.REWIND -> context.getString(R.string.touch_editor_control_rewind)
    }

    private fun toolbarButton(label: String, onClick: () -> Unit): Button = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(COLOR_TEXT_PRIMARY)
        minHeight = dp(48)
        minimumHeight = dp(48)
        minWidth = dp(48)
        minimumWidth = dp(48)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        backgroundTintList = null
        background = buttonBackground(COLOR_BUTTON_BG, COLOR_PANEL_BORDER)
        stateListAnimator = null
        defaultFocusHighlightEnabled = false
        isFocusable = true
        isFocusableInTouchMode = false
        isHapticFeedbackEnabled = false
        setOnClickListener { onClick() }
    }

    private fun editorSwitch(label: String, cd: String, onChecked: (Boolean) -> Unit): SwitchCompat =
        SwitchCompat(context).apply {
            text = label
            contentDescription = cd
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 12f
            minHeight = dp(48)
            isFocusable = true
            isFocusableInTouchMode = false
            isHapticFeedbackEnabled = false
            background = focusOnlyBackground(dp(8))
            setPadding(dp(6), 0, dp(6), 0)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(COLOR_ACCENT, COLOR_TEXT_SECONDARY)
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.argb(140, 204, 223, 137), Color.argb(110, 86, 90, 112))
            )
            setOnCheckedChangeListener { _, checked -> onChecked(checked) }
        }

    private fun buttonBackground(fill: Int, stroke: Int): StateListDrawable {
        val focused = roundedBox(fill, COLOR_ACCENT, dp(2), dp(10))
        val pressed = roundedBox(blendLight(fill), COLOR_ACCENT, dp(2), dp(10))
        val normal = roundedBox(fill, stroke, dp(1), dp(10))
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun focusOnlyBackground(radiusPx: Int): StateListDrawable {
        val focused = roundedBox(Color.argb(40, 204, 223, 137), COLOR_ACCENT, dp(2), radiusPx)
        val normal = roundedBox(Color.TRANSPARENT, Color.TRANSPARENT, 0, radiusPx)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun roundedBox(fill: Int, stroke: Int, strokePx: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = radiusPx.toFloat()
            if (strokePx > 0) setStroke(strokePx, stroke)
        }

    private fun blendLight(color: Int): Int {
        val r = (Color.red(color) + 28).coerceAtMost(255)
        val g = (Color.green(color) + 28).coerceAtMost(255)
        val b = (Color.blue(color) + 28).coerceAtMost(255)
        return Color.argb(Color.alpha(color), r, g, b)
    }

    private fun compactBtnLp(marginStartDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).apply {
            if (marginStartDp > 0) marginStart = dp(marginStartDp)
        }

    private fun matchWrapLp(topMarginDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            if (topMarginDp > 0) topMargin = dp(topMarginDp)
        }

    private fun disableHapticsRecursively(view: View) {
        view.isHapticFeedbackEnabled = false
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                disableHapticsRecursively(view.getChildAt(i))
            }
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    /** Full-window preview canvas driven purely by WP01 geometry and TouchPainter. */
    private inner class PreviewCanvasView(context: Context) : View(context) {
        private val painter = TouchPainter()
        private var resolved: ResolvedTouchLayout? = null
        private var selected = emptySet<TouchControl>()
        private var pendingSelection: TouchControl? = null
        private var conflictingControls: Set<TouchControl> = emptySet()

        private val rectF = RectF()

        private val cutoutPaint = Paint().apply {
            color = Color.argb(120, 0, 0, 0)
            style = Paint.Style.FILL
        }
        private val gameFramePaint = Paint().apply {
            color = Color.rgb(34, 37, 52)
            style = Paint.Style.FILL
        }
        private val lcdBgPaint = Paint().apply {
            color = Color.rgb(52, 66, 46)
            style = Paint.Style.FILL
        }
        private val lcdBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(160, 148, 173, 108)
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
        }
        private val gameTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 224, 236, 200)
            textAlign = Paint.Align.CENTER
            textSize = 13f * density
            isFakeBoldText = true
        }
        private val safeAreaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(95, 220, 235, 224)
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            pathEffect = DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
        }
        private val menuPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(199, 149, 32, 75)
            style = Paint.Style.FILL
        }
        private val shortcutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(199, 57, 57, 80)
            style = Paint.Style.FILL
        }
        private val hudStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(145, 220, 235, 224)
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(204, 28, 30, 38)
            style = Paint.Style.FILL
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_TEXT_SECONDARY
            textAlign = Paint.Align.CENTER
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_ACCENT
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }
        private val conflictPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_CONFLICT_STROKE
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }
        private val conflictDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_CONFLICT_STROKE
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
            pathEffect = DashPathEffect(floatArrayOf(8f * density, 5f * density), 0f)
        }
        private val alertCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_CONFLICT_STROKE
            style = Paint.Style.FILL
        }
        private val alertTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
            textSize = 11f * density
        }

        private val previewLabelText = context.getString(R.string.touch_editor_preview_label)
        private val menuLabelText = context.getString(R.string.menu)
        private val ffLabelText = context.getString(R.string.hud_ff_label)
        private val rewindLabelText = context.getString(R.string.touch_editor_control_rewind)
        private val rewindShortText = context.getString(R.string.touch_editor_rewind_short)
        private val badgeSampleText = context.getString(R.string.touch_editor_speed_badge_sample)

        fun updateState(
            layout: ResolvedTouchLayout,
            selectedControl: Set<TouchControl>,
            conflicts: Set<TouchControl>
        ) {
            resolved = layout
            selected = selectedControl
            conflictingControls = conflicts
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val layout = resolved ?: return

            drawGamePreview(canvas, layout.game)
            drawCutoutShading(canvas, layout.window)

            // Safe area outline so players can see drag bounds.
            if (layout.area.width > 0f && layout.area.height > 0f) {
                rectF.set(layout.area.left, layout.area.top, layout.area.right, layout.area.bottom)
                canvas.drawRect(rectF, safeAreaPaint)
            }

            // Shared WP01 painter draws D-pad, A, B, Select and Start identically to gameplay.
            if (layout.controls.containsKey(TouchControl.DPAD)) {
                painter.draw(canvas, layout, mask = 0)
            }

            // Host-rendered fixed HUD & optional shortcuts matching WP01 bounds.
            drawHudPill(canvas, layout.menu, menuLabelText, menuPaint)
            drawSpeedBadge(canvas, layout.badge)
            layout.controls[TouchControl.FAST_FORWARD]?.let {
                drawHudPill(canvas, it.bounds, ffLabelText, shortcutPaint)
            }
            layout.controls[TouchControl.REWIND]?.let {
                val label = if (it.bounds.width < it.bounds.height * 1.45f) rewindShortText else rewindLabelText
                drawHudPill(canvas, it.bounds, label, shortcutPaint)
            }

            // Selection highlight.
            for (sel in selected) {
                layout.controls[sel]?.let { region ->
                    drawHighlight(canvas, region.bounds, sel.circular, selectedPaint, pad = 4f * density)
                }
            }

            // Conflict highlights for overlapping controls, badge and oversized items.
            val badgeConflict = layout.conflicts.any { it.problem == TouchProblem.BADGE }
            val tooLargeSet = layout.conflicts.filter { it.problem == TouchProblem.TOO_LARGE }.map { it.control }.toSet()

            if (badgeConflict) {
                drawHighlight(canvas, layout.badge, circular = false, conflictPaint, pad = 3f * density)
                drawAlertBadge(canvas, layout.badge.right, layout.badge.top)
            }
            for (control in conflictingControls) {
                val region = layout.controls[control] ?: continue
                val stroke = if (control in tooLargeSet) conflictDashPaint else conflictPaint
                drawHighlight(canvas, region.bounds, control.circular, stroke, pad = 3f * density)
                val bx = if (control.circular) region.bounds.cx + region.bounds.radius * 0.72f else region.bounds.right
                val by = if (control.circular) region.bounds.cy - region.bounds.radius * 0.72f else region.bounds.top
                drawAlertBadge(canvas, bx, by)
            }
        }

        private fun drawGamePreview(canvas: Canvas, game: TouchRect) {
            if (game.width <= 0f || game.height <= 0f) return
            rectF.set(game.left, game.top, game.right, game.bottom)
            canvas.drawRect(rectF, gameFramePaint)

            // Fit a 160:144 placeholder frame centered inside the game bounds.
            val aspect = 160f / 144f
            val lcdW = min(game.width, game.height * aspect)
            val lcdH = lcdW / aspect
            val l = game.cx - lcdW * 0.5f
            val t = game.cy - lcdH * 0.5f
            rectF.set(l, t, l + lcdW, t + lcdH)
            canvas.drawRect(rectF, lcdBgPaint)
            canvas.drawRect(rectF, lcdBorderPaint)

            // Subtle placeholder label centered in the game area.
            canvas.drawText(previewLabelText, game.cx, game.cy + gameTextPaint.textSize * 0.35f, gameTextPaint)
        }

        private fun drawCutoutShading(canvas: Canvas, window: TouchWindow) {
            val ins = window.insets
            val w = window.width.toFloat()
            val h = window.height.toFloat()
            if (ins.top > 0) canvas.drawRect(0f, 0f, w, ins.top.toFloat(), cutoutPaint)
            if (ins.bottom > 0) canvas.drawRect(0f, h - ins.bottom, w, h, cutoutPaint)
            if (ins.left > 0) canvas.drawRect(0f, 0f, ins.left.toFloat(), h, cutoutPaint)
            if (ins.right > 0) canvas.drawRect(w - ins.right, 0f, w, h, cutoutPaint)
        }

        private fun drawHudPill(canvas: Canvas, rect: TouchRect, label: String, fill: Paint) {
            if (rect.width <= 0f || rect.height <= 0f) return
            val corner = min(12f * density, rect.height * 0.35f)
            rectF.set(rect.left, rect.top, rect.right, rect.bottom)
            canvas.drawRoundRect(rectF, corner, corner, fill)
            canvas.drawRoundRect(rectF, corner, corner, hudStrokePaint)
            hudTextPaint.textSize = min(rect.height * 0.34f, (rect.width * 0.72f) / label.length.coerceAtLeast(1) * 1.45f)
                .coerceAtLeast(8f * density)
            canvas.drawText(label, rect.cx, rect.cy + hudTextPaint.textSize * 0.35f, hudTextPaint)
        }

        private fun drawSpeedBadge(canvas: Canvas, rect: TouchRect) {
            if (rect.width <= 0f || rect.height <= 0f) return
            val corner = 4f * density
            rectF.set(rect.left, rect.top, rect.right, rect.bottom)
            canvas.drawRoundRect(rectF, corner, corner, badgeBgPaint)
            canvas.drawRoundRect(rectF, corner, corner, safeAreaPaint)
            val baseSize = (rect.height * 0.46f).coerceAtLeast(8f * density)
            badgeTextPaint.textSize = baseSize
            val measured = badgeTextPaint.measureText(badgeSampleText)
            val maxW = rect.width * 0.86f
            if (measured > maxW && measured > 0f) {
                badgeTextPaint.textSize = (baseSize * (maxW / measured)).coerceAtLeast(7f * density)
            }
            canvas.drawText(badgeSampleText, rect.cx, rect.cy + badgeTextPaint.textSize * 0.35f, badgeTextPaint)
        }

        private fun drawHighlight(canvas: Canvas, rect: TouchRect, circular: Boolean, paint: Paint, pad: Float) {
            if (circular) {
                canvas.drawCircle(rect.cx, rect.cy, rect.radius + pad, paint)
            } else {
                rectF.set(rect.left - pad, rect.top - pad, rect.right + pad, rect.bottom + pad)
                val r = min(rect.height * 0.5f + pad, 14f * density + pad)
                canvas.drawRoundRect(rectF, r, r, paint)
            }
        }

        private fun drawAlertBadge(canvas: Canvas, x: Float, y: Float) {
            val r = 9f * density
            val cx = x.coerceIn(r, (width - r).coerceAtLeast(r))
            val cy = y.coerceIn(r, (height - r).coerceAtLeast(r))
            canvas.drawCircle(cx, cy, r, alertCirclePaint)
            canvas.drawText("!", cx, cy + alertTextPaint.textSize * 0.35f, alertTextPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val s = session ?: return false
            if (s.selectingMultiple) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> pendingSelection = s.resolved.controlAt(event.x, event.y)
                    MotionEvent.ACTION_UP -> {
                        val control = pendingSelection
                        pendingSelection = null
                        if (control != null && control == s.resolved.controlAt(event.x, event.y)) {
                            s.toggleSelection(control)
                            savedBannerNote = null
                            refreshUi()
                        }
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> pendingSelection = null
                }
                return true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val pointerId = event.getPointerId(0)
                    val hit = s.beginDrag(pointerId, event.getX(0), event.getY(0))
                    if (hit != null) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        savedBannerNote = null
                        refreshUi()
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Ignore additional fingers while dragging.
                    return s.isDragging
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!s.isDragging) return false
                    for (i in 0 until event.pointerCount) {
                        val id = event.getPointerId(i)
                        if (s.dragTo(id, event.getX(i), event.getY(i))) {
                            savedBannerNote = null
                            refreshUi()
                            return true
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (!s.isDragging) return false
                    val id = event.getPointerId(event.actionIndex)
                    if (s.endDrag(id)) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        refreshUi()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val id = event.getPointerId(event.actionIndex)
                    val ended = s.endDrag(id)
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (ended) refreshUi()
                    return ended
                }
                MotionEvent.ACTION_CANCEL -> {
                    val cancelled = s.cancelDrag()
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (cancelled) refreshUi()
                    return cancelled
                }
            }
            return super.onTouchEvent(event)
        }
    }

    companion object {
        private const val KEY_SUPER_STATE = "super"
        private const val KEY_EDITOR_STATE = "editor_state"
        private const val KEY_SAVED_PORTRAIT = "saved_portrait"
        private const val KEY_SAVED_LANDSCAPE = "saved_landscape"
        private const val KEY_DRAFT_PORTRAIT = "draft_portrait"
        private const val KEY_DRAFT_LANDSCAPE = "draft_landscape"
        private const val KEY_SEL_PORTRAIT = "sel_portrait"
        private const val KEY_SEL_LANDSCAPE = "sel_landscape"
        private const val KEY_ACTIVE_ORIENTATION = "active_orientation"
        private const val KEY_TOOLBAR_EXPANDED = "toolbar_expanded"
        private const val KEY_TOOLBAR_BOTTOM = "toolbar_bottom"
        private const val KEY_WIN_PORTRAIT = "win_portrait"
        private const val KEY_WIN_LANDSCAPE = "win_landscape"

        private val COLOR_WINDOW_BG = Color.rgb(20, 22, 32)
        private val COLOR_PANEL_BG = Color.argb(232, 37, 39, 61)
        private val COLOR_PANEL_BORDER = Color.rgb(86, 90, 112)
        private val COLOR_BUTTON_BG = Color.rgb(60, 64, 91)
        private val COLOR_BUTTON_DISABLED = Color.rgb(58, 44, 52)
        private val COLOR_BERRY = Color.rgb(152, 32, 77)
        private val COLOR_SAVE_BG = Color.rgb(56, 118, 72)
        private val COLOR_SAVE_BORDER = Color.rgb(122, 194, 134)
        private val COLOR_ACCENT = Color.rgb(204, 223, 137)
        private val COLOR_INK = Color.rgb(37, 39, 61)
        private val COLOR_TEXT_PRIMARY = Color.rgb(245, 246, 240)
        private val COLOR_TEXT_SECONDARY = Color.rgb(196, 200, 214)
        private val COLOR_CONFLICT_BG = Color.argb(120, 122, 30, 42)
        private val COLOR_CONFLICT_STROKE = Color.rgb(255, 92, 108)
        private val COLOR_CONFLICT_TEXT = Color.rgb(255, 224, 228)

        internal fun encodeEditorBundle(snapshot: TouchEditorSnapshot): Bundle = Bundle().apply {
            putString(KEY_SAVED_PORTRAIT, encodeTouchLayout(snapshot.savedPortrait))
            putString(KEY_SAVED_LANDSCAPE, encodeTouchLayout(snapshot.savedLandscape))
            putString(KEY_DRAFT_PORTRAIT, encodeTouchLayout(snapshot.portraitDraft))
            putString(KEY_DRAFT_LANDSCAPE, encodeTouchLayout(snapshot.landscapeDraft))
            putString(KEY_SEL_PORTRAIT, snapshot.selectedPortrait?.id)
            putString(KEY_SEL_LANDSCAPE, snapshot.selectedLandscape?.id)
            putString(KEY_ACTIVE_ORIENTATION, snapshot.activeOrientation.name)
            putBoolean(KEY_TOOLBAR_EXPANDED, snapshot.toolbarExpanded)
            putBoolean(KEY_TOOLBAR_BOTTOM, snapshot.toolbarAtBottom)
            snapshot.portraitWindow?.let { putBundle(KEY_WIN_PORTRAIT, encodeWindowBundle(it)) }
            snapshot.landscapeWindow?.let { putBundle(KEY_WIN_LANDSCAPE, encodeWindowBundle(it)) }
        }

        internal fun decodeEditorBundle(bundle: Bundle): TouchEditorSnapshot? {
            if (!bundle.containsKey(KEY_DRAFT_PORTRAIT) || !bundle.containsKey(KEY_DRAFT_LANDSCAPE)) {
                return null
            }
            val savedP = decodeTouchLayout(bundle.getString(KEY_SAVED_PORTRAIT))
            val savedL = decodeTouchLayout(bundle.getString(KEY_SAVED_LANDSCAPE))
            val draftP = decodeTouchLayout(bundle.getString(KEY_DRAFT_PORTRAIT))
            val draftL = decodeTouchLayout(bundle.getString(KEY_DRAFT_LANDSCAPE))
            val selP = bundle.getString(KEY_SEL_PORTRAIT)?.let { id -> TouchControl.entries.find { it.id == id } }
            val selL = bundle.getString(KEY_SEL_LANDSCAPE)?.let { id -> TouchControl.entries.find { it.id == id } }
            val orientName = bundle.getString(KEY_ACTIVE_ORIENTATION)
            val orientation = TouchOrientation.entries.find { it.name == orientName } ?: TouchOrientation.PORTRAIT
            return TouchEditorSnapshot(
                savedPortrait = savedP,
                savedLandscape = savedL,
                portraitDraft = draftP,
                landscapeDraft = draftL,
                selectedPortrait = selP,
                selectedLandscape = selL,
                activeOrientation = orientation,
                toolbarExpanded = bundle.getBoolean(KEY_TOOLBAR_EXPANDED, true),
                toolbarAtBottom = bundle.getBoolean(KEY_TOOLBAR_BOTTOM, false),
                portraitWindow = bundle.getBundle(KEY_WIN_PORTRAIT)?.let(::decodeWindowBundle),
                landscapeWindow = bundle.getBundle(KEY_WIN_LANDSCAPE)?.let(::decodeWindowBundle)
            )
        }

        private fun encodeWindowBundle(w: TouchWindowSnapshot): Bundle = Bundle().apply {
            putInt("w", w.width)
            putInt("h", w.height)
            putFloat("d", w.density)
            putInt("il", w.insets.left)
            putInt("it", w.insets.top)
            putInt("ir", w.insets.right)
            putInt("ib", w.insets.bottom)
            putInt("hm", w.hud.menuWidth)
            putInt("hf", w.hud.fastForwardWidth)
            putInt("hr", w.hud.rewindWidth)
            putInt("hh", w.hud.buttonHeight)
            putInt("hbw", w.hud.badgeWidth)
            putInt("hbh", w.hud.badgeHeight)
            if (w.hasPortraitSplit != null) putBoolean("ps", w.hasPortraitSplit)
        }

        private fun decodeWindowBundle(b: Bundle): TouchWindowSnapshot? {
            val d = b.getFloat("d", 0f)
            if (!d.isFinite() || d <= 0f) return null
            val hasSplit = if (b.containsKey("ps")) b.getBoolean("ps") else null
            return TouchWindowSnapshot(
                width = b.getInt("w", 0).coerceAtLeast(0),
                height = b.getInt("h", 0).coerceAtLeast(0),
                density = d,
                insets = TouchInsets(
                    b.getInt("il", 0).coerceAtLeast(0),
                    b.getInt("it", 0).coerceAtLeast(0),
                    b.getInt("ir", 0).coerceAtLeast(0),
                    b.getInt("ib", 0).coerceAtLeast(0)
                ),
                hud = TouchHud(
                    b.getInt("hm", 0).coerceAtLeast(0),
                    b.getInt("hf", 0).coerceAtLeast(0),
                    b.getInt("hr", 0).coerceAtLeast(0),
                    b.getInt("hh", 0).coerceAtLeast(0),
                    b.getInt("hbw", 0).coerceAtLeast(0),
                    b.getInt("hbh", 0).coerceAtLeast(0)
                ),
                hasPortraitSplit = hasSplit
            )
        }
    }
}

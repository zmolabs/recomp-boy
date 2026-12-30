package com.recompboy.ui

import kotlin.math.roundToInt

/** Serializable window geometry snapshot for restoring draft validation across recreation. */
internal data class TouchWindowSnapshot(
    val width: Int,
    val height: Int,
    val density: Float,
    val insets: TouchInsets = TouchInsets(),
    val hud: TouchHud,
    val hasPortraitSplit: Boolean? = null
) {
    fun toWindow(): TouchWindow {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val safeWidth = width.coerceAtLeast(0)
        val safeHeight = height.coerceAtLeast(0)
        val safeInsets = TouchInsets(
            insets.left.coerceAtLeast(0),
            insets.top.coerceAtLeast(0),
            insets.right.coerceAtLeast(0),
            insets.bottom.coerceAtLeast(0)
        )
        val portrait = when (hasPortraitSplit) {
            false -> null
            true, null -> portraitControls(safeWidth, safeHeight, safeInsets.top, safeInsets.bottom, safeDensity)
        }
        return TouchWindow(safeWidth, safeHeight, safeDensity, safeInsets, hud, portrait)
    }

    companion object {
        fun fromWindow(window: TouchWindow): TouchWindowSnapshot = TouchWindowSnapshot(
            width = window.width,
            height = window.height,
            density = window.density,
            insets = window.insets,
            hud = window.hud,
            hasPortraitSplit = window.portrait != null
        )
    }
}

/** Pure snapshot holding everything needed to restore editor drafts across activity recreation. */
internal data class TouchEditorSnapshot(
    val savedPortrait: TouchLayout,
    val savedLandscape: TouchLayout,
    val portraitDraft: TouchLayout,
    val landscapeDraft: TouchLayout,
    val selectedPortrait: TouchControl?,
    val selectedLandscape: TouchControl?,
    val activeOrientation: TouchOrientation,
    val toolbarExpanded: Boolean = true,
    val toolbarAtBottom: Boolean = false,
    val portraitWindow: TouchWindowSnapshot? = null,
    val landscapeWindow: TouchWindowSnapshot? = null
)

internal data class TouchValidationIssue(
    val orientation: TouchOrientation,
    val conflict: TouchConflict
)

internal sealed interface TouchSaveResult {
    data class Saved(val changes: Map<TouchOrientation, TouchLayout>) : TouchSaveResult
    data class Blocked(val issues: List<TouchValidationIssue>) : TouchSaveResult
}

internal const val TOUCH_SCALE_MIN = 50
internal const val TOUCH_SCALE_MAX = 200
internal const val TOUCH_SCALE_STEP = 5

internal fun snapTouchScale(percent: Int): Int {
    val clamped = percent.coerceIn(TOUCH_SCALE_MIN, TOUCH_SCALE_MAX)
    val steps = ((clamped - TOUCH_SCALE_MIN) / TOUCH_SCALE_STEP.toFloat()).roundToInt()
    return (TOUCH_SCALE_MIN + steps * TOUCH_SCALE_STEP).coerceIn(TOUCH_SCALE_MIN, TOUCH_SCALE_MAX)
}

/**
 * Pure, reversible editing session for portrait and landscape touch layout drafts.
 * Stores edits only as fractional centers and uniform scales so resizes never accumulate error.
 */
internal class TouchLayoutDraftSession(
    val savedPortrait: TouchLayout = TouchLayout(),
    val savedLandscape: TouchLayout = TouchLayout(),
    initialWindow: TouchWindow,
    portraitWindow: TouchWindow? = null,
    landscapeWindow: TouchWindow? = null,
    initialSelectedPortrait: TouchControl? = TouchControl.DPAD,
    initialSelectedLandscape: TouchControl? = TouchControl.DPAD
) {
    private var portraitDraft: TouchLayout = savedPortrait
    private var landscapeDraft: TouchLayout = savedLandscape

    private var selectedPortrait: TouchControl? = initialSelectedPortrait
    private var selectedLandscape: TouchControl? = initialSelectedLandscape

    // Selection and undo are transient tools. Only the resulting edits belong to the draft.
    var selectingMultiple = false
        private set
    private val group = linkedSetOf<TouchControl>()
    val selection: Set<TouchControl>
        get() = if (selectingMultiple) group else setOfNotNull(selectedControl)
    private var beforeArrangement: TouchLayout? = null
    val canUndoArrangement get() = beforeArrangement != null

    fun setMultiSelect(enabled: Boolean) {
        cancelDrag()
        if (!enabled) group.firstOrNull()?.let { setSelected(orientation, it) }
        selectingMultiple = enabled
        group.clear()
        beforeArrangement = null
    }

    fun toggleSelection(control: TouchControl) {
        if (!selectingMultiple || !isControlVisible(control)) return
        if (!group.add(control)) group.remove(control)
    }

    fun arrange(action: TouchArrangement): Boolean {
        val next = arrangeControls(activeLayout, resolved, group.toList(), action) ?: return false
        if (next != activeLayout) {
            beforeArrangement = activeLayout
            setDraft(orientation, next)
            reResolve()
        }
        return true
    }

    fun undoArrangement() {
        val previous = beforeArrangement ?: return
        setDraft(orientation, previous)
        beforeArrangement = null
        reResolve()
    }

    private val windows = mutableMapOf<TouchOrientation, TouchWindow>()

    var window: TouchWindow = initialWindow
        private set

    var resolved: ResolvedTouchLayout = resolveTouchLayout(initialWindow, draftFor(initialWindow.orientation), draft = true)
        private set

    var toolbarExpanded: Boolean = true
    var toolbarAtBottom: Boolean = false

    private var dragPointerId: Int? = null
    private var dragControl: TouchControl? = null
    private var dragGrabOffsetX: Float = 0f
    private var dragGrabOffsetY: Float = 0f
    private var dragStartLayout: TouchLayout? = null
    private var dragStartSelected: TouchControl? = null

    init {
        if (portraitWindow != null) windows[TouchOrientation.PORTRAIT] = portraitWindow
        if (landscapeWindow != null) windows[TouchOrientation.LANDSCAPE] = landscapeWindow
        windows[initialWindow.orientation] = initialWindow
    }

    val orientation: TouchOrientation
        get() = window.orientation

    val activeLayout: TouchLayout
        get() = draftFor(orientation)

    val selectedControl: TouchControl?
        get() = selectedFor(orientation)

    val isDragging: Boolean
        get() = dragPointerId != null

    val activeDragControl: TouchControl?
        get() = dragControl

    fun savedFor(orientation: TouchOrientation): TouchLayout = when (orientation) {
        TouchOrientation.PORTRAIT -> savedPortrait
        TouchOrientation.LANDSCAPE -> savedLandscape
    }

    fun draftFor(orientation: TouchOrientation): TouchLayout = when (orientation) {
        TouchOrientation.PORTRAIT -> portraitDraft
        TouchOrientation.LANDSCAPE -> landscapeDraft
    }

    fun selectedFor(orientation: TouchOrientation): TouchControl? = when (orientation) {
        TouchOrientation.PORTRAIT -> selectedPortrait
        TouchOrientation.LANDSCAPE -> selectedLandscape
    }

    fun isDirty(orientation: TouchOrientation): Boolean =
        draftFor(orientation) != savedFor(orientation)

    fun hasAnyChanges(): Boolean =
        isDirty(TouchOrientation.PORTRAIT) || isDirty(TouchOrientation.LANDSCAPE)

    fun isControlVisible(control: TouchControl): Boolean =
        control in resolved.controls

    fun scalePercentOf(control: TouchControl): Int =
        activeLayout.edits[control]?.scalePercent ?: 100

    fun controlsAt(x: Float, y: Float): List<TouchControl> =
        TouchControl.entries.filter { resolved.controls[it]?.contains(x, y) == true }

    fun selectControl(control: TouchControl?) {
        if (control != dragControl && isDragging) {
            cancelDrag()
        }
        setSelected(orientation, control)
    }

    /**
     * Updates the preview window. Orientation changes switch to that orientation's draft
     * and roll back any active drag on the previous orientation. Same-orientation resizes
     * reproject directly from stored fractions without accumulating rounding errors.
     */
    fun setWindow(next: TouchWindow): Boolean {
        val orientationChanged = next.orientation != window.orientation
        if (orientationChanged) {
            setMultiSelect(false)
        }
        window = next
        windows[next.orientation] = next
        if (!orientationChanged && dragControl != null && dragControl !in resolveTouchLayout(next, activeLayout, draft = true).controls) {
            cancelDrag()
        }
        reResolve()
        return orientationChanged
    }

    /**
     * Starts a single-pointer drag. Additional pointers are ignored while a drag is active.
     * If the currently selected control sits under the touch point, it takes priority so
     * overlapped controls can be dragged apart after selection from the list.
     */
    fun beginDrag(pointerId: Int, x: Float, y: Float): TouchControl? {
        if (dragPointerId != null) return null
        val selected = selectedControl
        val hit = if (selected != null && resolved.controls[selected]?.contains(x, y) == true) {
            selected
        } else {
            resolved.controlAt(x, y)
        } ?: return null

        val bounds = resolved.controls[hit]?.bounds ?: return null
        dragPointerId = pointerId
        dragControl = hit
        dragStartLayout = activeLayout
        dragStartSelected = selected
        dragGrabOffsetX = x - bounds.cx
        dragGrabOffsetY = y - bounds.cy
        setSelected(orientation, hit)
        return hit
    }

    fun dragTo(pointerId: Int, x: Float, y: Float): Boolean {
        if (dragPointerId != pointerId) return false
        val control = dragControl ?: return false
        val region = resolved.controls[control] ?: return false
        val targetCx = x - dragGrabOffsetX
        val targetCy = y - dragGrabOffsetY
        val newCenter = resolved.area.centerFraction(region.bounds, targetCx, targetCy)
        val current = activeLayout
        val existingEdit = current.edits[control] ?: TouchEdit()
        val updatedEdit = existingEdit.copy(center = newCenter)
        val nextEdits = LinkedHashMap(current.edits)
        nextEdits[control] = updatedEdit
        setDraft(orientation, current.copy(edits = nextEdits))
        reResolve()
        return true
    }

    fun endDrag(pointerId: Int): Boolean {
        if (dragPointerId != pointerId) return false
        clearDrag()
        return true
    }

    /** Rolls back an interrupted drag to the exact layout snapshot captured at drag start. */
    fun cancelDrag(): Boolean {
        if (dragPointerId == null) return false
        val previousLayout = dragStartLayout
        val previousSelected = dragStartSelected
        if (previousLayout != null) {
            setDraft(orientation, previousLayout)
        }
        setSelected(orientation, previousSelected)
        clearDrag()
        reResolve()
        return true
    }

    fun setScale(control: TouchControl, scalePercent: Int): Boolean {
        if (!isControlVisible(control)) return false
        if (isDragging) cancelDrag()
        val snapped = snapTouchScale(scalePercent)
        val current = activeLayout
        val existing = current.edits[control] ?: TouchEdit()
        if (existing.scalePercent == snapped) return false
        val updated = existing.copy(scalePercent = snapped)
        val nextEdits = LinkedHashMap(current.edits)
        if (updated == TouchEdit()) {
            nextEdits.remove(control)
        } else {
            nextEdits[control] = updated
        }
        setDraft(orientation, current.copy(edits = nextEdits))
        reResolve()
        return true
    }

    fun stepScale(control: TouchControl, deltaSteps: Int): Boolean {
        if (!isControlVisible(control)) return false
        val current = scalePercentOf(control)
        return setScale(control, current + deltaSteps * TOUCH_SCALE_STEP)
    }

    /**
     * Toggles Fast forward or Rewind visibility while preserving its saved center and scale.
     */
    fun setShortcutVisible(control: TouchControl, visible: Boolean): Boolean {
        if (control != TouchControl.FAST_FORWARD && control != TouchControl.REWIND) return false
        if (!visible && dragControl == control) {
            cancelDrag()
        }
        val current = activeLayout
        val next = when (control) {
            TouchControl.FAST_FORWARD -> {
                if (current.showFastForward == visible) return false
                current.copy(showFastForward = visible)
            }
            TouchControl.REWIND -> {
                if (current.showRewind == visible) return false
                current.copy(showRewind = visible)
            }
            else -> return false
        }
        setDraft(orientation, next)
        reResolve()
        return true
    }

    /** Resets only the active orientation's draft back to built-in defaults. */
    fun resetCurrentLayout() {
        setMultiSelect(false)
        setDraft(orientation, TouchLayout())
        reResolve()
    }

    fun resolvedFor(targetOrientation: TouchOrientation): ResolvedTouchLayout? {
        if (targetOrientation == orientation) return resolved
        val targetWindow = validationWindowFor(targetOrientation) ?: return null
        return resolveTouchLayout(targetWindow, draftFor(targetOrientation), draft = true)
    }

    /**
     * Checks conflicts in the active draft and in the other orientation if it has been edited.
     * Untouched conflicts in the other orientation do not block saving the current orientation.
     */
    fun validationIssues(): List<TouchValidationIssue> {
        val issues = mutableListOf<TouchValidationIssue>()
        for (conflict in resolved.conflicts) {
            issues.add(TouchValidationIssue(orientation, conflict))
        }
        val other = if (orientation == TouchOrientation.PORTRAIT) {
            TouchOrientation.LANDSCAPE
        } else {
            TouchOrientation.PORTRAIT
        }
        if (isDirty(other)) {
            val otherResolved = resolvedFor(other)
            if (otherResolved != null) {
                for (conflict in otherResolved.conflicts) {
                    issues.add(TouchValidationIssue(other, conflict))
                }
            }
        }
        return issues
    }

    fun save(): TouchSaveResult {
        val issues = validationIssues()
        if (issues.isNotEmpty()) {
            return TouchSaveResult.Blocked(issues)
        }
        clearDrag()
        val changes = linkedMapOf<TouchOrientation, TouchLayout>()
        if (portraitDraft != savedPortrait) changes[TouchOrientation.PORTRAIT] = portraitDraft
        if (landscapeDraft != savedLandscape) changes[TouchOrientation.LANDSCAPE] = landscapeDraft
        return TouchSaveResult.Saved(changes)
    }

    fun cancel(): Map<TouchOrientation, TouchLayout> {
        cancelDrag()
        return emptyMap()
    }

    /**
     * Captures committed drafts for activity recreation. Any in-progress drag is rolled back
     * in the returned snapshot so interrupted gestures never survive recreation.
     */
    fun snapshot(): TouchEditorSnapshot {
        val committedPortrait = if (orientation == TouchOrientation.PORTRAIT && dragStartLayout != null) {
            dragStartLayout!!
        } else {
            portraitDraft
        }
        val committedLandscape = if (orientation == TouchOrientation.LANDSCAPE && dragStartLayout != null) {
            dragStartLayout!!
        } else {
            landscapeDraft
        }
        val committedSelectedPortrait = if (orientation == TouchOrientation.PORTRAIT && isDragging) {
            dragStartSelected
        } else {
            selectedPortrait
        }
        val committedSelectedLandscape = if (orientation == TouchOrientation.LANDSCAPE && isDragging) {
            dragStartSelected
        } else {
            selectedLandscape
        }
        return TouchEditorSnapshot(
            savedPortrait = savedPortrait,
            savedLandscape = savedLandscape,
            portraitDraft = committedPortrait,
            landscapeDraft = committedLandscape,
            selectedPortrait = committedSelectedPortrait,
            selectedLandscape = committedSelectedLandscape,
            activeOrientation = orientation,
            toolbarExpanded = toolbarExpanded,
            toolbarAtBottom = toolbarAtBottom,
            portraitWindow = windows[TouchOrientation.PORTRAIT]?.let(TouchWindowSnapshot::fromWindow),
            landscapeWindow = windows[TouchOrientation.LANDSCAPE]?.let(TouchWindowSnapshot::fromWindow)
        )
    }

    private fun validationWindowFor(target: TouchOrientation): TouchWindow? {
        windows[target]?.let { return it }
        if (window.width == window.height) return null
        val swappedW = window.height
        val swappedH = window.width
        val candidate = TouchWindow(swappedW, swappedH, window.density, hud = window.hud)
        return if (candidate.orientation == target) candidate else null
    }

    private fun setDraft(target: TouchOrientation, layout: TouchLayout) {
        when (target) {
            TouchOrientation.PORTRAIT -> portraitDraft = layout
            TouchOrientation.LANDSCAPE -> landscapeDraft = layout
        }
    }

    private fun setSelected(target: TouchOrientation, control: TouchControl?) {
        when (target) {
            TouchOrientation.PORTRAIT -> selectedPortrait = control
            TouchOrientation.LANDSCAPE -> selectedLandscape = control
        }
    }

    private fun clearDrag() {
        dragPointerId = null
        dragControl = null
        dragGrabOffsetX = 0f
        dragGrabOffsetY = 0f
        dragStartLayout = null
        dragStartSelected = null
    }

    private fun reResolve() {
        resolved = resolveTouchLayout(window, activeLayout, draft = true)
    }

    companion object {
        fun restore(snapshot: TouchEditorSnapshot, currentWindow: TouchWindow): TouchLayoutDraftSession {
            val session = TouchLayoutDraftSession(
                savedPortrait = snapshot.savedPortrait,
                savedLandscape = snapshot.savedLandscape,
                initialWindow = currentWindow,
                portraitWindow = snapshot.portraitWindow?.toWindow(),
                landscapeWindow = snapshot.landscapeWindow?.toWindow(),
                initialSelectedPortrait = snapshot.selectedPortrait,
                initialSelectedLandscape = snapshot.selectedLandscape
            )
            session.portraitDraft = snapshot.portraitDraft
            session.landscapeDraft = snapshot.landscapeDraft
            session.toolbarExpanded = snapshot.toolbarExpanded
            session.toolbarAtBottom = snapshot.toolbarAtBottom
            session.reResolve()
            return session
        }
    }
}

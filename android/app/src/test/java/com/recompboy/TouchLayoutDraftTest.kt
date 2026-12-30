package com.recompboy

import com.recompboy.ui.TouchCenter
import com.recompboy.ui.TouchControl.A
import com.recompboy.ui.TouchControl.B
import com.recompboy.ui.TouchControl.DPAD
import com.recompboy.ui.TouchControl.FAST_FORWARD
import com.recompboy.ui.TouchControl.MENU
import com.recompboy.ui.TouchControl.REWIND
import com.recompboy.ui.TouchControl.SELECT
import com.recompboy.ui.TouchControl.START
import com.recompboy.ui.TouchEdit
import com.recompboy.ui.TouchInsets
import com.recompboy.ui.TouchLayout
import com.recompboy.ui.TouchLayoutDraftSession
import com.recompboy.ui.TouchOrientation.LANDSCAPE
import com.recompboy.ui.TouchOrientation.PORTRAIT
import com.recompboy.ui.TouchProblem
import com.recompboy.ui.TouchSaveResult
import com.recompboy.ui.TouchWindow
import com.recompboy.ui.snapTouchScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchLayoutDraftTest {
    private val portrait = TouchWindow(1080, 2340, 3f, TouchInsets(top = 103))
    private val landscape = TouchWindow(2340, 1080, 3f, TouchInsets(left = 103, right = 63))
    private val compactPortrait = TouchWindow(1080, 1920, 3f, TouchInsets(top = 103))
    private val tallPortrait = TouchWindow(1080, 2520, 3f, TouchInsets(top = 103))
    private val square = TouchWindow(720, 720, 2f)

    @Test
    fun portraitMoveLandscapeResetReturnToPortraitSaveAndCancelSeparately() {
        val savedLandscape = TouchLayout(
            edits = mapOf(A to TouchEdit(TouchCenter(.8f, .4f), 120)),
            showFastForward = false,
            showRewind = true
        )
        val savedPortrait = TouchLayout(
            edits = mapOf(SELECT to TouchEdit(scalePercent = 110))
        )
        val session = TouchLayoutDraftSession(
            savedPortrait = savedPortrait,
            savedLandscape = savedLandscape,
            initialWindow = portrait
        )

        // Move A in portrait.
        val startA = session.resolved.controls.getValue(A).bounds
        assertEquals(A, session.beginDrag(1, startA.cx, startA.cy))
        assertTrue(session.dragTo(1, startA.cx - 120f, startA.cy - 90f))
        assertTrue(session.endDrag(1))
        val movedPortrait = session.draftFor(PORTRAIT)
        assertTrue(session.isDirty(PORTRAIT))
        assertFalse(session.isDirty(LANDSCAPE))
        assertEquals(A, session.selectedFor(PORTRAIT))

        // Rotate to landscape (switches draft and keeps separate selection).
        assertTrue(session.setWindow(landscape))
        assertEquals(LANDSCAPE, session.orientation)
        assertEquals(DPAD, session.selectedFor(LANDSCAPE))
        assertEquals(savedLandscape, session.draftFor(LANDSCAPE))

        // Reset landscape explicitly to built-in defaults.
        session.resetCurrentLayout()
        assertEquals(TouchLayout(), session.draftFor(LANDSCAPE))
        assertTrue(session.isDirty(LANDSCAPE))
        assertTrue(session.isDirty(PORTRAIT))

        // Return to portrait: both drafts survive intact.
        assertTrue(session.setWindow(portrait))
        assertEquals(movedPortrait, session.draftFor(PORTRAIT))
        assertEquals(TouchLayout(), session.draftFor(LANDSCAPE))
        assertEquals(A, session.selectedFor(PORTRAIT))

        // Cancel returns no changes and leaves saved snapshots intact.
        assertEquals(emptyMap<Any, Any>(), session.cancel())
        assertEquals(savedPortrait, session.savedFor(PORTRAIT))
        assertEquals(savedLandscape, session.savedFor(LANDSCAPE))

        // Save returns only changed layouts, including the explicit landscape reset.
        val save = session.save()
        assertTrue(save is TouchSaveResult.Saved)
        val changes = (save as TouchSaveResult.Saved).changes
        assertEquals(setOf(PORTRAIT, LANDSCAPE), changes.keys)
        assertEquals(movedPortrait, changes[PORTRAIT])
        assertEquals(TouchLayout(), changes[LANDSCAPE])
    }

    @Test
    fun rotationCancelsActiveDragAndResizeReprojectsWithoutRoundingDrift() {
        val session = TouchLayoutDraftSession(initialWindow = portrait)
        val startPad = session.resolved.controls.getValue(DPAD).bounds

        // Committed move to establish a fractional center.
        assertEquals(DPAD, session.beginDrag(0, startPad.cx, startPad.cy))
        assertTrue(session.dragTo(0, startPad.cx + 150f, startPad.cy - 60f))
        assertTrue(session.endDrag(0))
        val committedDraft = session.draftFor(PORTRAIT)
        val originalBounds = session.resolved.controls.getValue(DPAD).bounds

        // Repeated same-orientation resizes keep the exact stored fraction and reproject identically.
        assertFalse(session.setWindow(compactPortrait))
        assertFalse(session.setWindow(tallPortrait))
        assertFalse(session.setWindow(portrait))
        assertEquals(committedDraft, session.draftFor(PORTRAIT))
        assertEquals(originalBounds, session.resolved.controls.getValue(DPAD).bounds)

        // Start a drag in portrait and rotate before releasing: drag must roll back.
        assertEquals(DPAD, session.beginDrag(7, originalBounds.cx, originalBounds.cy))
        assertTrue(session.dragTo(7, originalBounds.cx - 200f, originalBounds.cy + 180f))
        assertTrue(session.isDragging)
        assertTrue(session.setWindow(landscape))
        assertFalse(session.isDragging)
        assertEquals(committedDraft, session.draftFor(PORTRAIT))
        assertFalse(session.isDirty(LANDSCAPE))
        assertTrue(session.setWindow(portrait))
        assertEquals(originalBounds, session.resolved.controls.getValue(DPAD).bounds)
    }

    @Test
    fun grabOffsetEdgeClampingAndSinglePointerTrackingWork() {
        val session = TouchLayoutDraftSession(initialWindow = landscape)
        val startA = session.resolved.controls.getValue(A).bounds
        val grabX = startA.cx + 25f
        val grabY = startA.cy - 18f

        assertEquals(A, session.beginDrag(10, grabX, grabY))
        // Additional pointer must be ignored for begin, move and end.
        assertNull(session.beginDrag(11, startA.cx - 100f, startA.cy))
        assertFalse(session.dragTo(11, 50f, 50f))
        assertFalse(session.endDrag(11))

        // Move primary pointer by (-100, +70): center shifts by exactly (-100, +70), preserving grab offset.
        assertTrue(session.dragTo(10, grabX - 100f, grabY + 70f))
        val movedA = session.resolved.controls.getValue(A).bounds
        assertEquals(startA.cx - 100f, movedA.cx, 0.01f)
        assertEquals(startA.cy + 70f, movedA.cy, 0.01f)

        // Edge clamping keeps control strictly inside the safe area.
        val area = session.resolved.area
        assertTrue(session.dragTo(10, -5000f, -5000f))
        val clampedMin = session.resolved.controls.getValue(A).bounds
        assertEquals(area.left, clampedMin.left, 0.01f)
        assertEquals(area.top, clampedMin.top, 0.01f)

        assertTrue(session.dragTo(10, 9000f, 9000f))
        val clampedMax = session.resolved.controls.getValue(A).bounds
        assertEquals(area.right, clampedMax.right, 0.01f)
        assertEquals(area.bottom, clampedMax.bottom, 0.01f)

        // Interrupted drag rolls back cleanly to the pre-drag layout (no edit left behind).
        assertTrue(session.cancelDrag())
        assertFalse(session.isDragging)
        assertFalse(session.isDirty(LANDSCAPE))
        assertEquals(startA, session.resolved.controls.getValue(A).bounds)
    }

    @Test
    fun resizeLimitsAndSeparateAbSizingAndDpadUnit() {
        val session = TouchLayoutDraftSession(initialWindow = landscape)
        val baseA = session.resolved.controls.getValue(A).bounds
        val baseB = session.resolved.controls.getValue(B).bounds
        val basePad = session.resolved.controls.getValue(DPAD).bounds

        assertEquals(50, snapTouchScale(12))
        assertEquals(200, snapTouchScale(350))
        assertEquals(105, snapTouchScale(103))
        assertEquals(110, snapTouchScale(108))

        assertTrue(session.setScale(A, 150))
        assertTrue(session.setScale(B, 75))
        assertFalse(session.setScale(B, 75))
        assertEquals(150, session.scalePercentOf(A))
        assertEquals(75, session.scalePercentOf(B))
        assertEquals(100, session.scalePercentOf(DPAD))
        assertEquals(baseA.radius * 1.5f, session.resolved.controls.getValue(A).bounds.radius, 0.01f)
        assertEquals(baseB.radius * 0.75f, session.resolved.controls.getValue(B).bounds.radius, 0.01f)

        // Step limits clamp at 50% and 200%.
        assertTrue(session.setScale(A, 200))
        assertFalse(session.stepScale(A, 1))
        assertEquals(200, session.scalePercentOf(A))
        assertTrue(session.setScale(B, 50))
        assertFalse(session.stepScale(B, -1))
        assertEquals(50, session.scalePercentOf(B))

        // Returning an unmoved control to 100% clears its edit entry.
        assertTrue(session.setScale(B, 100))
        assertNull(session.activeLayout.edits[B])

        // D-pad scales and moves as one unit.
        assertTrue(session.setScale(DPAD, 125))
        val scaledPad = session.resolved.controls.getValue(DPAD).bounds
        assertEquals(basePad.radius * 1.25f, scaledPad.radius, 0.01f)
        assertEquals(DPAD, session.beginDrag(2, scaledPad.cx + scaledPad.radius * 0.6f, scaledPad.cy))
        assertTrue(session.dragTo(2, scaledPad.cx + scaledPad.radius * 0.6f + 80f, scaledPad.cy - 40f))
        assertTrue(session.endDrag(2))
        assertEquals(scaledPad.cx + 80f, session.resolved.controls.getValue(DPAD).bounds.cx, 0.01f)
        assertEquals(scaledPad.cy - 40f, session.resolved.controls.getValue(DPAD).bounds.cy, 0.01f)
        assertEquals(scaledPad.radius, session.resolved.controls.getValue(DPAD).bounds.radius, 0.01f)
    }

    @Test
    fun hideAndShowShortcutsKeepPositionsAndScales() {
        val session = TouchLayoutDraftSession(initialWindow = landscape)
        val ffBase = session.resolved.controls.getValue(FAST_FORWARD).bounds
        assertEquals(FAST_FORWARD, session.beginDrag(0, ffBase.cx, ffBase.cy))
        assertTrue(session.dragTo(0, 600f, 320f))
        assertTrue(session.endDrag(0))
        assertTrue(session.setScale(FAST_FORWARD, 130))
        val placedFf = session.activeLayout.edits.getValue(FAST_FORWARD)
        val placedFfBounds = session.resolved.controls.getValue(FAST_FORWARD).bounds

        assertTrue(session.setShortcutVisible(FAST_FORWARD, false))
        assertNull(session.resolved.controls[FAST_FORWARD])
        assertEquals(placedFf, session.activeLayout.edits[FAST_FORWARD])
        // Hidden shortcut cannot be resized until turned back on.
        assertFalse(session.setScale(FAST_FORWARD, 150))

        // Rewind toggles independently.
        assertTrue(session.setShortcutVisible(REWIND, true))
        val rwBase = session.resolved.controls.getValue(REWIND).bounds
        assertEquals(REWIND, session.beginDrag(1, rwBase.cx, rwBase.cy))
        assertTrue(session.dragTo(1, 900f, 320f))
        assertTrue(session.endDrag(1))
        val placedRw = session.activeLayout.edits.getValue(REWIND)
        assertTrue(session.setShortcutVisible(REWIND, false))
        assertEquals(placedRw, session.activeLayout.edits[REWIND])
        assertNull(session.resolved.controls[REWIND])

        // Re-showing restores the exact position and scale.
        assertTrue(session.setShortcutVisible(FAST_FORWARD, true))
        assertEquals(placedFfBounds, session.resolved.controls.getValue(FAST_FORWARD).bounds)
        assertTrue(session.setShortcutVisible(REWIND, true))
        assertEquals(placedRw, session.activeLayout.edits[REWIND])
    }

    @Test
    fun temporaryOverlapsAllowedSaveBlocksBothOrientationsAndRecoveryWorks() {
        val session = TouchLayoutDraftSession(initialWindow = landscape)
        val aBounds = session.resolved.controls.getValue(A).bounds
        val bBounds = session.resolved.controls.getValue(B).bounds

        // Drag B onto A — temporary overlap stays allowed while rearranging.
        assertEquals(B, session.beginDrag(0, bBounds.cx, bBounds.cy))
        assertTrue(session.dragTo(0, aBounds.cx, aBounds.cy))
        assertTrue(session.endDrag(0))
        assertTrue(session.resolved.conflicts.any { it.problem == TouchProblem.OVERLAP && it.control == B && it.other == A })

        // Selecting the overlapped item explicitly gives it drag priority.
        val stacked = session.controlsAt(aBounds.cx, aBounds.cy)
        assertTrue(A in stacked && B in stacked)
        session.selectControl(B)
        assertEquals(B, session.beginDrag(3, aBounds.cx, aBounds.cy))
        assertTrue(session.endDrag(3))

        // Rotate to portrait (valid!): save must still be blocked by the edited landscape draft.
        assertTrue(session.setWindow(portrait))
        assertTrue(session.resolved.conflicts.isEmpty())
        val blocked = session.save()
        assertTrue(blocked is TouchSaveResult.Blocked)
        val issues = (blocked as TouchSaveResult.Blocked).issues
        assertTrue(issues.any { it.orientation == LANDSCAPE && it.conflict.control == B && it.conflict.other == A })

        // Rotate back and reset landscape -> clears conflict and allows Save.
        assertTrue(session.setWindow(landscape))
        session.resetCurrentLayout()
        assertTrue(session.validationIssues().isEmpty())
        val saved = session.save()
        assertTrue(saved is TouchSaveResult.Saved)
        assertEquals(emptyMap<Any, Any>(), (saved as TouchSaveResult.Saved).changes)
    }

    @Test
    fun untouchedOrientationPreservedEvenIfConflictingOnAnotherSize() {
        val conflictingPortrait = TouchLayout(
            edits = mapOf(
                A to TouchEdit(TouchCenter(.5f, .5f), 200),
                B to TouchEdit(TouchCenter(.5f, .5f), 200)
            )
        )
        val session = TouchLayoutDraftSession(
            savedPortrait = conflictingPortrait,
            savedLandscape = TouchLayout(),
            initialWindow = landscape
        )

        // Edit only landscape and save: untouched portrait must NOT be touched or block landscape save.
        assertTrue(session.setScale(START, 115))
        val result = session.save()
        assertTrue(result is TouchSaveResult.Saved)
        val changes = (result as TouchSaveResult.Saved).changes
        assertEquals(setOf(LANDSCAPE), changes.keys)
        assertFalse(PORTRAIT in changes)
        assertEquals(conflictingPortrait, session.savedFor(PORTRAIT))

        // Opening portrait itself exposes the saved conflict and lets the user reset to recover.
        assertTrue(session.setWindow(portrait))
        assertTrue(session.validationIssues().any { it.orientation == PORTRAIT && it.conflict.problem == TouchProblem.OVERLAP })
        assertTrue(session.save() is TouchSaveResult.Blocked)
        session.resetCurrentLayout()
        assertTrue(session.validationIssues().isEmpty())
        val recovered = session.save() as TouchSaveResult.Saved
        assertEquals(TouchLayout(), recovered.changes[PORTRAIT])
        assertEquals(session.draftFor(LANDSCAPE), recovered.changes[LANDSCAPE])
    }

    @Test
    fun snapshotRestoresDraftsSelectionAndRollsBackMidDrag() {
        val savedPortrait = TouchLayout(showRewind = true)
        val session = TouchLayoutDraftSession(savedPortrait = savedPortrait, initialWindow = portrait)
        assertTrue(session.setScale(A, 140))
        assertTrue(session.setWindow(landscape))
        assertTrue(session.setScale(B, 85))
        session.selectControl(B)
        session.toolbarExpanded = false
        session.toolbarAtBottom = true

        // Begin an uncommitted drag before taking the snapshot (simulating recreation mid-drag).
        val bBounds = session.resolved.controls.getValue(B).bounds
        assertEquals(B, session.beginDrag(5, bBounds.cx, bBounds.cy))
        assertTrue(session.dragTo(5, 100f, 100f))
        val draggedCenter = session.draftFor(LANDSCAPE).edits[B]?.center

        val snap = session.snapshot()
        assertNotEquals(draggedCenter, snap.landscapeDraft.edits[B]?.center)

        val restored = TouchLayoutDraftSession.restore(snap, square)
        assertEquals(savedPortrait, restored.savedFor(PORTRAIT))
        assertEquals(140, restored.draftFor(PORTRAIT).edits[A]?.scalePercent)
        assertEquals(85, restored.draftFor(LANDSCAPE).edits[B]?.scalePercent)
        assertNull(restored.draftFor(LANDSCAPE).edits[B]?.center)
        assertEquals(B, restored.selectedFor(LANDSCAPE))
        assertFalse(restored.toolbarExpanded)
        assertTrue(restored.toolbarAtBottom)
        assertFalse(restored.isDragging)
        assertTrue(restored.isDirty(PORTRAIT))
        assertTrue(restored.isDirty(LANDSCAPE))
    }

    @Test
    fun zeroSizeWindowAllowsSelectionAndResetRecovery() {
        val oversized = TouchLayout(edits = mapOf(A to TouchEdit(scalePercent = 200)))
        val session = TouchLayoutDraftSession(
            savedLandscape = oversized,
            initialWindow = TouchWindow(0, 0, 3f)
        )
        assertTrue(session.validationIssues().any { it.orientation == LANDSCAPE && it.conflict.control == A && it.conflict.problem == TouchProblem.TOO_LARGE })
        assertTrue(session.save() is TouchSaveResult.Blocked)
        session.selectControl(A)
        assertEquals(A, session.selectedControl)
        session.resetCurrentLayout()
        assertEquals(TouchLayout(), session.draftFor(LANDSCAPE))
    }

    @Test
    fun menuAndBadgeConflictsExplainAffectedControlAndShortcutHideResolvesThem() {
        val session = TouchLayoutDraftSession(initialWindow = landscape)
        assertTrue(session.setShortcutVisible(REWIND, true))
        val rw = session.resolved.controls.getValue(REWIND).bounds
        val badge = session.resolved.badge

        assertEquals(REWIND, session.beginDrag(0, rw.cx, rw.cy))
        assertTrue(session.dragTo(0, badge.cx, badge.cy))
        assertTrue(session.endDrag(0))
        assertTrue(session.validationIssues().any {
            it.orientation == LANDSCAPE && it.conflict.control == REWIND && it.conflict.problem == TouchProblem.BADGE
        })
        assertTrue(session.save() is TouchSaveResult.Blocked)

        // Hiding Rewind removes the active conflict while keeping its coordinates.
        val savedEdit = session.activeLayout.edits[REWIND]
        assertTrue(session.setShortcutVisible(REWIND, false))
        assertTrue(session.validationIssues().isEmpty())
        assertEquals(savedEdit, session.activeLayout.edits[REWIND])
        assertTrue(session.save() is TouchSaveResult.Saved)
    }

    @Test
    fun hidingDraggedShortcutRollsBackInterruptedDrag() {
        val session = TouchLayoutDraftSession(initialWindow = landscape)
        val ff = session.resolved.controls.getValue(FAST_FORWARD).bounds
        assertEquals(FAST_FORWARD, session.beginDrag(1, ff.cx, ff.cy))
        assertTrue(session.dragTo(1, 500f, 500f))
        assertTrue(session.isDragging)
        assertTrue(session.setShortcutVisible(FAST_FORWARD, false))
        assertFalse(session.isDragging)
        assertNull(session.activeLayout.edits[FAST_FORWARD])
        assertFalse(session.activeLayout.showFastForward)
    }

    @Test
    fun menuCanBeDraggedResizedAndResetButNeverHidden() {
        val session = TouchLayoutDraftSession(initialWindow = landscape)
        val startMenu = session.resolved.menu
        assertFalse(session.setShortcutVisible(MENU, false))
        assertTrue(session.isControlVisible(MENU))

        assertEquals(MENU, session.beginDrag(0, startMenu.cx, startMenu.cy))
        assertTrue(session.dragTo(0, 1170f, 200f))
        assertTrue(session.endDrag(0))
        assertTrue(session.setScale(MENU, 120))
        assertEquals(120, session.scalePercentOf(MENU))
        assertEquals(1170f, session.resolved.menu.cx, 0.5f)
        assertEquals(startMenu.height * 1.2f, session.resolved.menu.height, 0.01f)
        assertTrue(session.save() is TouchSaveResult.Saved)

        session.resetCurrentLayout()
        assertEquals(startMenu, session.resolved.menu)
    }
}

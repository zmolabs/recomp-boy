package com.recompboy

import com.recompboy.ui.TouchArrangement.*
import com.recompboy.ui.TouchCenter
import com.recompboy.ui.TouchControl
import com.recompboy.ui.TouchControl.*
import com.recompboy.ui.TouchEdit
import com.recompboy.ui.TouchLayout
import com.recompboy.ui.TouchLayoutDraftSession
import com.recompboy.ui.TouchSaveResult
import com.recompboy.ui.TouchWindow
import org.junit.Assert.*
import org.junit.Test

class TouchArrangementTest {
    private val layout = TouchLayout(mapOf(
        A to TouchEdit(TouchCenter(.8f, .8f), 120),
        B to TouchEdit(TouchCenter(.5f, .4f), 80),
        SELECT to TouchEdit(TouchCenter(.15f, .2f))
    ))
    private val session = TouchLayoutDraftSession(
        savedLandscape = layout, initialWindow = TouchWindow(1400, 900, 2f)
    ).apply { setMultiSelect(true) }

    private fun bounds(control: TouchControl) = session.resolved.controls.getValue(control).bounds
    private fun select(vararg controls: TouchControl) = controls.forEach(session::toggleSelection)

    @Test fun firstSelectionSetsRowAndColumn() {
        select(B, A)
        val a = bounds(A)
        val b = bounds(B)
        assertTrue(session.arrange(ROW))
        assertEquals(b.cy, bounds(A).cy, .01f)
        assertEquals(a.cx, bounds(A).cx, .01f)
        session.undoArrangement()
        assertEquals(layout, session.activeLayout)
        assertFalse(session.canUndoArrangement)
        assertTrue(session.arrange(COLUMN))
        assertEquals(b.cx, bounds(A).cx, .01f)
        assertEquals(a.cy, bounds(A).cy, .01f)
    }

    @Test fun matchesVisibleSizeWithoutMovingCenters() {
        select(A, B)
        val b = bounds(B)
        assertTrue(session.arrange(MATCH_SIZE))
        assertEquals(bounds(A).height, bounds(B).height, .01f)
        assertEquals(b.cx, bounds(B).cx, .01f)
        assertEquals(b.cy, bounds(B).cy, .01f)
        assertEquals(layout.edits[SELECT], session.activeLayout.edits[SELECT])
    }

    @Test fun distributesUnequalWidthsInSpatialOrder() {
        select(B, SELECT, A)
        val left = bounds(SELECT)
        val right = bounds(A)
        val y = bounds(B).cy
        assertTrue(session.arrange(HORIZONTAL_GAPS))
        assertEquals(left.left, bounds(SELECT).left, .01f)
        assertEquals(right.right, bounds(A).right, .01f)
        assertEquals(bounds(B).left - left.right, right.left - bounds(B).right, .01f)
        assertEquals(y, bounds(B).cy, .01f)
    }

    @Test fun distributesVerticallyAndSurvivesDraftRestore() {
        select(A, B, SELECT)
        assertTrue(session.arrange(VERTICAL_GAPS))
        assertEquals(bounds(B).top - bounds(SELECT).bottom, bounds(A).top - bounds(B).bottom, .01f)
        val restored = TouchLayoutDraftSession.restore(session.snapshot(), session.window)
        assertEquals(session.activeLayout, restored.activeLayout)
        assertFalse(restored.selectingMultiple)
    }

    @Test fun hiddenAndDeselectedButtonsDoNotCount() {
        select(A, B, B, REWIND)
        assertEquals(setOf(A), session.selection)
        assertFalse(session.arrange(ROW))
        select(SELECT)
        assertFalse(session.arrange(HORIZONTAL_GAPS))
        assertEquals(layout, session.activeLayout)
    }

    @Test fun conflictsBlockSaveAndUndoRestoresLastStep() {
        select(B, A, SELECT)
        assertTrue(session.arrange(ROW))
        val row = session.activeLayout
        assertTrue(session.arrange(COLUMN))
        assertTrue(session.save() is TouchSaveResult.Blocked)
        assertFalse(session.arrange(HORIZONTAL_GAPS))
        session.undoArrangement()
        assertEquals(row, session.activeLayout)
        assertTrue(session.save() is TouchSaveResult.Saved)
    }

    @Test fun sizeLimitsRejectTheWholeChange() {
        select(DPAD, A, SELECT)
        assertFalse(session.arrange(MATCH_SIZE))
        assertEquals(layout, session.activeLayout)
    }

    @Test fun rotationAndResetClearTemporaryTools() {
        select(A, B)
        session.arrange(ROW)
        session.setWindow(TouchWindow(900, 1400, 2f))
        assertFalse(session.selectingMultiple)
        assertFalse(session.canUndoArrangement)
        assertEquals(TouchLayout(), session.activeLayout)
        session.setMultiSelect(true)
        select(A, B)
        session.arrange(ROW)
        session.resetCurrentLayout()
        assertFalse(session.selectingMultiple)
        assertFalse(session.canUndoArrangement)
        assertEquals(TouchLayout(), session.activeLayout)
    }

    @Test fun menuParticipatesInMultiSelectAlignmentAndSpacing() {
        val s = TouchLayoutDraftSession(
            savedLandscape = TouchLayout(
                edits = mapOf(
                    MENU to TouchEdit(TouchCenter(.9f, .2f)),
                    FAST_FORWARD to TouchEdit(TouchCenter(.6f, .4f)),
                    REWIND to TouchEdit(TouchCenter(.3f, .6f))
                ),
                showRewind = true
            ),
            initialWindow = TouchWindow(1400, 900, 2f)
        ).apply { setMultiSelect(true) }
        s.toggleSelection(MENU)
        s.toggleSelection(FAST_FORWARD)
        s.toggleSelection(REWIND)
        val menuY = s.resolved.menu.cy
        assertTrue(s.arrange(ROW))
        assertEquals(menuY, s.resolved.controls.getValue(FAST_FORWARD).bounds.cy, .01f)
        assertEquals(menuY, s.resolved.controls.getValue(REWIND).bounds.cy, .01f)
        assertTrue(s.arrange(HORIZONTAL_GAPS))
        val rw = s.resolved.controls.getValue(REWIND).bounds
        val ff = s.resolved.controls.getValue(FAST_FORWARD).bounds
        val menu = s.resolved.menu
        assertEquals(ff.left - rw.right, menu.left - ff.right, .01f)
    }
}

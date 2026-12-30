package com.recompboy

import com.recompboy.nativebridge.NativeEngine
import com.recompboy.ui.ResolvedTouchLayout
import com.recompboy.ui.TouchCenter
import com.recompboy.ui.TouchControl
import com.recompboy.ui.TouchControl.A
import com.recompboy.ui.TouchControl.B
import com.recompboy.ui.TouchControl.DPAD
import com.recompboy.ui.TouchControl.FAST_FORWARD
import com.recompboy.ui.TouchControl.MENU
import com.recompboy.ui.TouchControl.REWIND
import com.recompboy.ui.TouchControl.SELECT
import com.recompboy.ui.TouchControl.START
import com.recompboy.ui.TouchEdit
import com.recompboy.ui.TouchHud
import com.recompboy.ui.TouchInsets
import com.recompboy.ui.TouchLayout
import com.recompboy.ui.TouchOrientation
import com.recompboy.ui.TouchProblem
import com.recompboy.ui.TouchRect
import com.recompboy.ui.TouchWindow
import com.recompboy.ui.resolveTouchLayout
import com.recompboy.ui.dpadMask
import com.recompboy.ui.portraitControls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchLayoutTest {
    @Test
    fun phoneControlsFitBelowTheImageAndClearTheBottomEdge() {
        for (height in listOf(1920, 2340)) {
            val layout = requireNotNull(portraitControls(1080, height, 103, 0, 3f))
            assertEquals(972, layout.gameHeight)
            assertEquals(144, layout.rowHeight)
            assertTrue(103 + layout.gameHeight < layout.hudTop)
            val radius = layout.unit * .155f
            assertTrue(layout.hudTop + layout.rowHeight < layout.padY - radius)
            assertTrue(layout.padY + radius < layout.pillY)
            assertTrue(layout.pillY + layout.rowHeight <= height - 36)
            assertTrue(layout.padY < height - 325)
        }
    }

    @Test
    fun shorterPortraitReservesControlSpaceAndRespectsBothCutouts() {
        val layout = requireNotNull(portraitControls(1080, 1600, 90, 60, 3f))
        assertTrue(layout.gameHeight in 1 until 972)
        assertTrue(layout.gameHeight + 90 <= layout.hudTop)
        assertTrue(layout.pillY + layout.rowHeight <= 1600 - 60)
    }

    @Test
    fun landscapeAndSquareKeepTheExistingOverlay() {
        assertNull(portraitControls(2340, 1080, 0, 0, 3f))
        assertNull(portraitControls(720, 720, 0, 0, 2f))
    }

    @Test
    fun driftOnEachArmStaysCardinalAndCornersStillCombine() {
        for ((x, horizontal) in listOf(-1 to NativeEngine.INPUT_LEFT, 1 to NativeEngine.INPUT_RIGHT)) {
            for ((y, vertical) in listOf(-1 to NativeEngine.INPUT_UP, 1 to NativeEngine.INPUT_DOWN)) {
                assertEquals(horizontal, dpadMask(x * 80f, y * 42f, 100f))
                assertEquals(vertical, dpadMask(x * 42f, y * 80f, 100f))
                assertEquals(horizontal or vertical, dpadMask(x * 70f, y * 60f, 100f))
            }
        }
    }

    @Test
    fun centerAndOutsideAreNeutral() {
        assertEquals(0, dpadMask(0f, 0f, 100f))
        assertEquals(0, dpadMask(20f, -20f, 100f))
        assertEquals(0, dpadMask(-146f, 0f, 100f))
        assertEquals(NativeEngine.INPUT_UP, dpadMask(0f, -140f, 100f))
    }

    private val phone = TouchWindow(1080, 2340, 3f, TouchInsets(top = 103))
    private val wide = TouchWindow(2340, 1080, 3f)

    private fun ResolvedTouchLayout.rect(id: TouchControl) = controls.getValue(id).bounds
    private fun ResolvedTouchLayout.hit(rect: TouchRect) = hitTestPoint(rect.cx, rect.cy)

    private fun checkFits(window: TouchWindow, layout: TouchLayout = TouchLayout()) {
        val result = resolveTouchLayout(window, layout, draft = true)
        assertTrue("$window: ${result.conflicts}", result.conflicts.isEmpty())
        for (control in result.controls.values) {
            val r = control.bounds
            assertTrue(r.left >= result.area.left - .001f && r.top >= result.area.top - .001f)
            assertTrue(r.right <= result.area.right + .001f && r.bottom <= result.area.bottom + .001f)
            assertEquals(control.id, result.controlAt(r.cx, r.cy))
            assertTrue(control.hit.width >= 48 * window.density && control.hit.height >= 48 * window.density)
        }
    }

    @Test
    fun defaultsAndOptionalShortcutsFitPhonesAndSquare() {
        for (height in listOf(1920, 2340, 2520)) {
            val portrait = TouchWindow(1080, height, 3f, TouchInsets(top = 103))
            val landscape = TouchWindow(height, 1080, 3f, TouchInsets(left = 103, right = 63))
            val split = resolveTouchLayout(portrait)
            assertEquals(103f, split.game.top, .001f)
            assertEquals(972f, split.game.height, .001f)
            assertEquals(split.game.bottom, split.area.top, .001f)
            assertEquals(1080f, resolveTouchLayout(landscape).game.height, .001f)
            for (window in listOf(portrait, landscape)) {
                checkFits(window)
                checkFits(window, TouchLayout(showRewind = true))
            }
        }
        val square = TouchWindow(720, 720, 2f)
        assertEquals(TouchOrientation.LANDSCAPE, square.orientation)
        checkFits(square)
        val overlay = resolveTouchLayout(square)
        val padY = 720f * (1f - .062f - .06f * 1.4f - .155f)
        assertEquals(padY, overlay.rect(DPAD).cy, .001f)
        assertEquals(padY + 720f * (.155f - .085f), overlay.rect(B).cy, .001f)
        checkFits(square, TouchLayout(showRewind = true))
        checkFits(TouchWindow(1080, 1600, 3f, TouchInsets(15, 90, 30, 60)))
    }

    @Test
    fun veryShortPortraitUsesOverlayButKeepsPortraitPreference() {
        val short = TouchWindow(800, 810, 4f, TouchInsets(top = 30, bottom = 30))
        assertNull(short.portrait)
        assertEquals(TouchOrientation.PORTRAIT, short.orientation)
        checkFits(short)
        val result = resolveTouchLayout(short)
        assertEquals(810f, result.game.height, 0f)
        assertEquals(30f, result.area.top, 0f)
        assertEquals(780f, result.area.bottom, 0f)
    }

    @Test
    fun defaultsKeepTheOriginalPhoneCentersAndThumbRoll() {
        val result = resolveTouchLayout(phone)
        val pad = result.rect(DPAD)
        val a = result.rect(A)
        val b = result.rect(B)
        assertEquals(1080f * .215f, pad.cx, .001f)
        assertEquals(phone.portrait!!.padY, pad.cy, .001f)
        assertEquals(1080f * .855f, a.cx, .001f)
        assertEquals(a.cx - a.radius * 2.15f, b.cx, .001f)
        assertEquals(NativeEngine.INPUT_A, result.hit(a))
        assertEquals(NativeEngine.INPUT_B, result.hit(b))
        assertEquals(NativeEngine.INPUT_A or NativeEngine.INPUT_B,
            result.hitTestPoint((a.cx + b.cx) / 2, (a.cy + b.cy) / 2))
        assertEquals(0, result.hit(pad))
        assertEquals(NativeEngine.INPUT_LEFT or NativeEngine.INPUT_UP,
            result.hitTestPoint(pad.cx - pad.radius * .7f, pad.cy - pad.radius * .6f))
        assertEquals(NativeEngine.INPUT_RIGHT, result.hitTestPoint(pad.cx + pad.radius * 1.4f, pad.cy))
        assertEquals(0, result.hitTestPoint(pad.cx + pad.radius * 1.46f, pad.cy))
        assertEquals(NativeEngine.INPUT_SELECT, result.hit(result.rect(SELECT)))
        assertEquals(NativeEngine.INPUT_START, result.hit(result.rect(START)))
    }

    @Test
    fun independentlyMovedAndResizedTargetsUseNewCentersAndEdges() {
        val old = resolveTouchLayout(wide)
        val edits = mapOf(A to TouchEdit(TouchCenter(.4f, .3f), 150), B to TouchEdit(TouchCenter(.7f, .3f), 75))
        val result = resolveTouchLayout(wide, TouchLayout(edits))
        assertTrue(result.conflicts.isEmpty())
        for ((id, bit) in listOf(A to NativeEngine.INPUT_A, B to NativeEngine.INPUT_B)) {
            val r = result.rect(id)
            assertEquals(old.rect(id).radius * edits.getValue(id).scalePercent / 100, r.radius, .001f)
            assertEquals(bit, result.hit(r))
            assertEquals(bit, result.hitTestPoint(r.cx + 1.34f * r.radius, r.cy))
            assertEquals(0, result.hitTestPoint(r.cx + 1.36f * r.radius, r.cy))
            assertEquals(0, result.hit(old.rect(id)))
            assertEquals(edits.getValue(id).center!!.x, result.area.centerFraction(r, r.cx, r.cy).x, .0001f)
        }
    }

    @Test
    fun densityAndInsetsReprojectEditedCentersAndRecomputeUntouchedDefaults() {
        val layout = TouchLayout(mapOf(A to TouchEdit(TouchCenter(1f, 0f), 75)), showFastForward = false)
        for (density in listOf(2f, 3f)) {
            val window = TouchWindow(1080, 2340, density, TouchInsets(30, 100, 40, 35))
            val result = resolveTouchLayout(window, layout)
            assertTrue(result.conflicts.isEmpty())
            val a = result.rect(A)
            assertEquals(1040f, a.right, .001f)
            assertEquals(result.game.bottom, a.top, .001f)
            assertEquals(0, result.hitTestPoint(a.cx, a.top - 1))
            assertEquals(TouchCenter(0f, 1f), result.area.centerFraction(a, -100f, 5000f))
            assertEquals(resolveTouchLayout(window).rect(B), result.rect(B))
        }
    }

    @Test
    fun shortcutsRespectMeasurementsAndMenuAnchorAndNeverEmitGameBits() {
        val window = TouchWindow(2340, 1080, 3f, TouchInsets(right = 60),
            TouchHud(210, 155, 180, 144, 170, 80))
        val original = resolveTouchLayout(window)
        val both = resolveTouchLayout(window, TouchLayout(showRewind = true))
        val neither = resolveTouchLayout(window, TouchLayout(showFastForward = false))
        assertEquals(original.menu, both.menu)
        assertEquals(original.menu, neither.menu)
        assertEquals(2244f, both.menu.right, .001f)
        assertEquals(210f, both.menu.width, .001f)
        assertEquals(170f, both.badge.width, .001f)
        assertEquals(both.menu.left - 24, both.rect(FAST_FORWARD).right, .001f)
        assertEquals(both.rect(FAST_FORWARD).left - 24, both.rect(REWIND).right, .001f)
        assertNull(original.controls[REWIND])
        for (id in listOf(FAST_FORWARD, REWIND)) {
            assertEquals(0, both.hit(both.rect(id)))
            assertNull(neither.controls[id])
            assertNull(neither.controlAt(both.rect(id).cx, both.rect(id).cy))
        }
        assertEquals(0, both.hit(both.menu))
        assertEquals(0, both.hit(both.badge))
    }

    @Test
    fun rewindAvoidsBadgeButExplicitConflictsStayEditable() {
        val result = resolveTouchLayout(phone, TouchLayout(showRewind = true))
        assertTrue(result.conflicts.isEmpty())
        assertEquals(result.badge.top, result.rect(REWIND).bottom, .001f)
        assertEquals(result.rect(FAST_FORWARD).left - 24, result.rect(REWIND).right, .001f)
        val overlap = TouchLayout(mapOf(REWIND to TouchEdit(TouchCenter(0f, 0f))), showRewind = true)
        val draft = resolveTouchLayout(wide, overlap, draft = true)
        assertTrue(draft.conflicts.any { it.control == REWIND && it.problem == TouchProblem.BADGE })
        val hidden = resolveTouchLayout(wide, overlap.copy(showRewind = false), draft = true)
        assertTrue(hidden.conflicts.isEmpty())
        assertNull(hidden.controls[REWIND])
    }

    @Test
    fun visibleTargetsBeatUnrelatedPaddingAndHiddenShortcutsDoNotBlockInput() {
        val result = resolveTouchLayout(wide)
        val pad = result.rect(DPAD)
        val x = pad.right + pad.radius * .3f
        val center = result.area.centerFraction(result.rect(FAST_FORWARD), x + 70, pad.cy)
        val shortcut = TouchLayout(mapOf(FAST_FORWARD to TouchEdit(center)))
        val visible = resolveTouchLayout(wide, shortcut)
        assertTrue(visible.conflicts.isEmpty())
        assertEquals(0, visible.hitTestPoint(x, pad.cy))
        assertEquals(NativeEngine.INPUT_RIGHT,
            resolveTouchLayout(wide, shortcut.copy(showFastForward = false)).hitTestPoint(x, pad.cy))
        for ((id, mask) in listOf(A to NativeEngine.INPUT_A, SELECT to NativeEngine.INPUT_SELECT)) {
            val r = result.rect(id)
            val position = result.area.centerFraction(r, x + r.width / 2 - 2, pad.cy)
            val moved = resolveTouchLayout(wide, TouchLayout(mapOf(id to TouchEdit(position))))
            assertTrue(moved.conflicts.isEmpty())
            assertEquals(mask, moved.hitTestPoint(x, pad.cy))
        }
    }

    @Test
    fun conflictingDraftIsInspectableAndSavedLayoutRecoversWhenWindowFitsAgain() {
        val layout = TouchLayout(mapOf(A to TouchEdit(TouchCenter(.5f, .35f)), B to TouchEdit(TouchCenter(.62f, .35f))))
        val large = resolveTouchLayout(wide, layout)
        assertTrue(large.conflicts.isEmpty())
        val square = TouchWindow(720, 720, 2f)
        val draft = resolveTouchLayout(square, layout, draft = true)
        assertTrue(draft.conflicts.any { it.problem == TouchProblem.OVERLAP && it.control == B && it.other == A })
        val fallback = resolveTouchLayout(square, layout)
        assertTrue(fallback.usingDefaults)
        assertEquals(draft.conflicts, fallback.conflicts)
        assertEquals(resolveTouchLayout(square).controls, fallback.controls)
        assertEquals(large.controls, resolveTouchLayout(wide, layout).controls)
        val menu = resolveTouchLayout(wide, TouchLayout(mapOf(A to TouchEdit(TouchCenter(1f, 0f)))), draft = true)
        assertTrue(menu.conflicts.any { it.problem == TouchProblem.OVERLAP && it.control == MENU && it.other == A })
    }

    @Test
    fun menuMovesAndResizesIndependentlyNeverEmitsInputAndFallsBackOnConflict() {
        val original = resolveTouchLayout(wide)
        val moved = TouchLayout(mapOf(MENU to TouchEdit(TouchCenter(.5f, .15f), 125)))
        val result = resolveTouchLayout(wide, moved)
        assertTrue(result.conflicts.isEmpty())
        assertEquals(result.rect(MENU), result.menu)
        assertEquals(original.menu.width * 1.25f, result.menu.width, .001f)
        assertEquals(original.menu.height * 1.25f, result.menu.height, .001f)
        // Moving Menu leaves unedited Fast forward at its original slot.
        assertEquals(original.rect(FAST_FORWARD), result.rect(FAST_FORWARD))
        assertEquals(MENU, result.controlAt(result.menu.cx, result.menu.cy))
        assertEquals(0, result.hit(result.menu))

        // Conflicting saved Menu edit falls back to default Menu position.
        val overlapping = TouchLayout(mapOf(MENU to TouchEdit(TouchCenter(0f, 0f))))
        val draft = resolveTouchLayout(wide, overlapping, draft = true)
        assertTrue(draft.conflicts.any { it.control == MENU && it.problem == TouchProblem.BADGE })
        val fallback = resolveTouchLayout(wide, overlapping)
        assertTrue(fallback.usingDefaults)
        assertEquals(original.menu, fallback.menu)
    }

    @Test
    fun degenerateWindowIsNeutralAndHasFiniteCoordinates() {
        val result = resolveTouchLayout(TouchWindow(0, 0, 3f))
        assertTrue(result.conflicts.any { it.problem == TouchProblem.TOO_LARGE })
        assertEquals(0, result.hitTestPoint(0f, 0f))
        for (region in result.controls.values) {
            val bounds = region.bounds
            assertTrue(bounds.cx.isFinite() && bounds.cy.isFinite())
            assertEquals(TouchCenter(.5f, .5f), result.area.centerFraction(bounds, 0f, 0f))
        }
    }

    @Test
    fun narrowPortraitKeepsTheMenuAndFindsFreeShortcutSpace() {
        val window = TouchWindow(840, 1920, 3f)
        checkFits(window, TouchLayout(showRewind = true))
        assertEquals(resolveTouchLayout(window, TouchLayout(showFastForward = false)).menu,
            resolveTouchLayout(window).menu)
    }

    @Test
    fun scaledShortcutsAndMinimumTargetsStayReachableAtTheEdge() {
        val edit = TouchLayout(mapOf(
            FAST_FORWARD to TouchEdit(TouchCenter(.7f, .3f), 150),
            REWIND to TouchEdit(TouchCenter(.4f, .3f), 50),
            A to TouchEdit(TouchCenter(0f, .4f), 50)
        ), showRewind = true)
        val result = resolveTouchLayout(wide, edit)
        assertTrue(result.conflicts.isEmpty())
        assertEquals(216f, result.rect(FAST_FORWARD).height, .001f)
        assertEquals(72f, result.rect(REWIND).height, .001f)
        assertEquals(144f, result.controls.getValue(REWIND).hit.height, .001f)
        assertEquals(0f, result.rect(A).left, .001f)
        assertEquals(NativeEngine.INPUT_A, result.hitTestPoint(143f, result.rect(A).cy))
        assertEquals(0, result.hitTestPoint(145f, result.rect(A).cy))
    }
}

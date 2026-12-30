package com.recompboy.ui

import com.recompboy.nativebridge.NativeEngine
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Portrait coordinates in the full window, excluding the camera and bottom cutouts. */
internal data class PortraitControls(
    val gameHeight: Int,
    val hudTop: Int,
    val padY: Float,
    val pillY: Float,
    val rowHeight: Int,
    val unit: Float
)

internal fun portraitControls(
    width: Int, height: Int, top: Int, bottom: Int, density: Float
): PortraitControls? {
    if (height <= width || width <= 0) return null
    val available = height - top - bottom
    val row = (48 * density).roundToInt()
    val gap = (12 * density).roundToInt()
    val unit = minOf(width.toFloat(), 440 * density)
    // Give Aspect fit its full 160:144 image whenever the three control rows fit.
    val controlsHeight = (unit * .31f).roundToInt() + 2 * row + 4 * gap
    val gameHeight = minOf((width * .9f).roundToInt(), available - controlsHeight)
    if (gameHeight <= 0) return null
    val padY = top + (available + gameHeight) * .5f
    val spacing = minOf((available - gameHeight - row) * .5f - gap, unit * .32f)
    return PortraitControls(
        gameHeight, (padY - spacing - row * .5f).roundToInt(), padY,
        padY + spacing - row * .5f, row, unit
    )
}

/** Favor the dominant axis on the arms. A diagonal needs both axes near a corner. */
internal fun dpadMask(
    dx: Float, dy: Float, radius: Float, inReach: Boolean = hypot(dx, dy) <= radius * 1.45f
): Int {
    if (radius <= 0 || !inReach) return 0
    val threshold = maxOf(radius * .25f, maxOf(abs(dx), abs(dy)) * .625f)
    var mask = 0
    if (dx > threshold) mask = mask or NativeEngine.INPUT_RIGHT
    if (dx < -threshold) mask = mask or NativeEngine.INPUT_LEFT
    if (dy < -threshold) mask = mask or NativeEngine.INPUT_UP
    if (dy > threshold) mask = mask or NativeEngine.INPUT_DOWN
    return mask
}

internal enum class TouchOrientation { PORTRAIT, LANDSCAPE }

internal enum class TouchControl(val id: String, val circular: Boolean = false) {
    DPAD("dpad", true), A("a", true), B("b", true),
    SELECT("select"), START("start"),
    MENU("menu"), FAST_FORWARD("fast_forward"), REWIND("rewind")
}

/** Fractions of the travel left over after accounting for the control's size. */
internal data class TouchCenter(val x: Float, val y: Float) {
    init {
        require(x in 0f..1f && y in 0f..1f)
    }
}

internal data class TouchEdit(val center: TouchCenter? = null, val scalePercent: Int = 100) {
    init {
        require(scalePercent in 50..200 && scalePercent % 5 == 0)
    }
}

internal data class TouchLayout(
    val edits: Map<TouchControl, TouchEdit> = emptyMap(),
    val showFastForward: Boolean = true,
    val showRewind: Boolean = false
)

internal data class TouchInsets(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0)

/** Pixel measurements at 100%, independent of the current shortcut visibility. */
internal data class TouchHud(
    val menuWidth: Int,
    val fastForwardWidth: Int,
    val rewindWidth: Int,
    val buttonHeight: Int,
    val badgeWidth: Int,
    val badgeHeight: Int
)

internal class TouchWindow(
    val width: Int, val height: Int, val density: Float,
    val insets: TouchInsets = TouchInsets(),
    val hud: TouchHud = TouchHud(
        (64 * density).roundToInt(), (48 * density).roundToInt(), (48 * density).roundToInt(),
        (48 * density).roundToInt(), (64 * density).roundToInt(), (24 * density).roundToInt()
    ),
    val portrait: PortraitControls? = portraitControls(width, height, insets.top, insets.bottom, density)
) {
    val orientation = if (height > width) TouchOrientation.PORTRAIT else TouchOrientation.LANDSCAPE
}

internal data class TouchRect(val cx: Float, val cy: Float, val width: Float, val height: Float) {
    val left get() = cx - width / 2
    val right get() = cx + width / 2
    val top get() = cy - height / 2
    val bottom get() = cy + height / 2
    val radius get() = width / 2

    fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom

    fun intersects(other: TouchRect) =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun centerFraction(control: TouchRect, x: Float, y: Float): TouchCenter {
        fun fraction(offset: Float, travel: Float) =
            if (travel <= 0f) .5f else (offset / travel).coerceIn(0f, 1f)
        return TouchCenter(
            fraction(x - left - control.width / 2, width - control.width),
            fraction(y - top - control.height / 2, height - control.height)
        )
    }

    fun fit(area: TouchRect, center: TouchCenter? = null): TouchRect {
        fun axis(pos: Float, origin: Float, length: Float, size: Float, fraction: Float?): Float {
            if (size >= length) return origin + length / 2
            val start = origin + size / 2
            val travel = length - size
            return if (fraction == null) pos.coerceIn(start, start + travel) else start + fraction * travel
        }
        return copy(
            cx = axis(cx, area.left, area.width, width, center?.x),
            cy = axis(cy, area.top, area.height, height, center?.y)
        )
    }
}

internal data class TouchRegion(val id: TouchControl, val bounds: TouchRect, val hit: TouchRect) {
    private fun inside(rect: TouchRect, x: Float, y: Float): Boolean {
        if (!id.circular) return rect.contains(x, y)
        val dx = x - rect.cx
        val dy = y - rect.cy
        return dx * dx + dy * dy <= rect.radius * rect.radius
    }

    fun contains(x: Float, y: Float) = inside(bounds, x, y)
    fun hits(x: Float, y: Float) = inside(hit, x, y)

    /** Only visible shapes collide. Rectangular targets include the corners of the pills. */
    fun overlaps(other: TouchRect, circular: Boolean = false): Boolean {
        val dx = abs(bounds.cx - other.cx)
        val dy = abs(bounds.cy - other.cy)
        if (!id.circular && !circular) return bounds.intersects(other)
        if (id.circular && circular) return hypot(dx, dy) < bounds.radius + other.radius
        val box = if (id.circular) other else bounds
        val radius = if (id.circular) bounds.radius else other.radius
        return hypot(maxOf(0f, dx - box.width / 2), maxOf(0f, dy - box.height / 2)) < radius
    }
}

internal enum class TouchProblem { TOO_LARGE, BADGE, OVERLAP }
internal data class TouchConflict(val control: TouchControl, val problem: TouchProblem, val other: TouchControl? = null)

internal class ResolvedTouchLayout(
    val window: TouchWindow,
    val game: TouchRect,
    val area: TouchRect,
    val menu: TouchRect,
    val badge: TouchRect,
    val controls: Map<TouchControl, TouchRegion>,
    val conflicts: List<TouchConflict>,
    val usingDefaults: Boolean = false
) {
    fun controlAt(x: Float, y: Float): TouchControl? =
        TouchControl.entries.firstOrNull { controls[it]?.contains(x, y) == true }

    fun hitTestPoint(x: Float, y: Float): Int {
        if (!area.contains(x, y) || menu.contains(x, y) || badge.contains(x, y) ||
            controls[TouchControl.FAST_FORWARD]?.contains(x, y) == true ||
            controls[TouchControl.REWIND]?.contains(x, y) == true
        ) return 0

        val select = controls.getValue(TouchControl.SELECT)
        val start = controls.getValue(TouchControl.START)
        if (select.contains(x, y)) return NativeEngine.INPUT_SELECT
        if (start.contains(x, y)) return NativeEngine.INPUT_START

        val pad = controls.getValue(TouchControl.DPAD)
        val a = controls.getValue(TouchControl.A)
        val b = controls.getValue(TouchControl.B)
        val dx = x - pad.bounds.cx
        val dy = y - pad.bounds.cy
        val onPad = pad.contains(x, y)
        val direction = dpadMask(dx, dy, pad.bounds.radius, onPad || pad.hits(x, y))
        if (onPad) return direction

        // A thumb can bridge both action buttons, even on one button's visible rim.
        var actions = 0
        val onA = a.contains(x, y)
        val onB = b.contains(x, y)
        if (onA || a.hits(x, y)) actions = actions or NativeEngine.INPUT_A
        if (onB || b.hits(x, y)) actions = actions or NativeEngine.INPUT_B
        if (onA || onB) return actions
        if (direction != 0) return direction
        if (actions != 0) return actions
        if (select.hit.contains(x, y)) return NativeEngine.INPUT_SELECT
        if (start.hit.contains(x, y)) return NativeEngine.INPUT_START
        return 0
    }
}

/** Drafts retain conflicting geometry so the editor can indicate and repair it. */
internal fun resolveTouchLayout(
    window: TouchWindow, layout: TouchLayout = TouchLayout(), draft: Boolean = false
): ResolvedTouchLayout {
    val phone = window.portrait
    val w = window.width.toFloat()
    val h = window.height.toFloat()
    val inset = window.insets
    val safeWidth = (w - inset.left - inset.right).coerceAtLeast(0f)
    val game = if (phone == null) {
        TouchRect(w / 2, h / 2, w, h)
    } else {
        TouchRect(w / 2, inset.top + phone.gameHeight / 2f, w, phone.gameHeight.toFloat())
    }
    val top = if (phone == null) inset.top.toFloat() else game.bottom
    val available = (h - inset.bottom - top).coerceAtLeast(0f)
    val area = TouchRect(inset.left + safeWidth / 2, top + available / 2, safeWidth, available)

    val hud = window.hud
    val margin = (12 * window.density).roundToInt()
    val gap = (8 * window.density).roundToInt()
    val hudTop = phone?.hudTop ?: (inset.top + margin)
    // Match the original centered row, including GameLayout's end margin.
    val menuRight = if (phone == null) area.right - margin
        else w / 2 - margin + (hud.fastForwardWidth + gap + hud.menuWidth) / 2f
    val menuBase = TouchRect(
        menuRight - hud.menuWidth / 2f, hudTop + hud.buttonHeight / 2f,
        hud.menuWidth.toFloat(), hud.buttonHeight.toFloat()
    ).fit(area)
    val badge = TouchRect(
        area.left + margin + hud.badgeWidth / 2f, (phone?.hudTop ?: inset.top) + margin + hud.badgeHeight / 2f,
        hud.badgeWidth.toFloat(), hud.badgeHeight.toFloat()
    ).fit(area)

    val regions = linkedMapOf<TouchControl, TouchRegion>()
    val conflicts = mutableListOf<TouchConflict>()
    fun place(id: TouchControl, base: TouchRect): TouchRect {
        val edit = layout.edits[id]
        val scale = (edit?.scalePercent ?: 100) / 100f
        var rect = base.copy(width = base.width * scale, height = base.height * scale).fit(area, edit?.center)
        // In narrow windows even the original FF slot can intersect the speed badge.
        if ((id == TouchControl.REWIND && edit?.center == null) ||
            (id == TouchControl.FAST_FORWARD && edit == null && rect.intersects(badge))
        ) {
            rect = placeShortcut(rect, area, badge, regions.values)
        }
        if (rect.width > area.width || rect.height > area.height || rect.width <= 0 || rect.height <= 0) {
            conflicts.add(TouchConflict(id, TouchProblem.TOO_LARGE))
        }
        val reach = when (id) {
            TouchControl.DPAD -> 1.45f
            TouchControl.A, TouchControl.B -> 1.35f
            else -> 1f
        }
        val minimum = 48 * window.density
        val hit = rect.copy(width = maxOf(rect.width * reach, minimum), height = maxOf(rect.height * reach, minimum))
        // Shift minimum-size padding inward at the edges. Keep normal thumb rolls concentric.
        val region = TouchRegion(id, rect, if (id.circular && rect.width * reach >= minimum) hit else hit.fit(area))
        if (region.overlaps(badge)) conflicts.add(TouchConflict(id, TouchProblem.BADGE))
        for (other in regions.values) {
            if (region.overlaps(other.bounds, other.id.circular)) {
                conflicts.add(TouchConflict(id, TouchProblem.OVERLAP, other.id))
            }
        }
        regions[id] = region
        return rect
    }

    val unit = minOf(phone?.unit ?: minOf(w, h), safeWidth)
    val edge = unit * .06f
    val pillW = unit * if (phone != null) .22f else .16f
    val pillH = phone?.rowHeight?.toFloat() ?: (unit * .062f)
    val pillY = (phone?.pillY ?: (area.bottom - edge * .7f - pillH)) + pillH / 2
    val padR = unit * .155f
    val padY = phone?.padY ?: (area.bottom - pillH - edge * 1.4f - padR)
    val buttonR = unit * .085f
    val aX = area.right - edge - buttonR
    place(TouchControl.DPAD, TouchRect(area.left + edge + padR, padY, 2 * padR, 2 * padR))
    place(TouchControl.A, TouchRect(aX, padY + padR - buttonR * 1.85f, 2 * buttonR, 2 * buttonR))
    place(TouchControl.B, TouchRect(aX - buttonR * 2.15f, padY + padR - buttonR, 2 * buttonR, 2 * buttonR))
    place(TouchControl.SELECT, TouchRect(area.cx - 14f - pillW / 2, pillY, pillW, pillH))
    place(TouchControl.START, TouchRect(area.cx + 14f + pillW / 2, pillY, pillW, pillH))
    val menu = place(TouchControl.MENU, menuBase)
    val ff = TouchRect(
        menuBase.left - gap - hud.fastForwardWidth / 2f, menuBase.cy, hud.fastForwardWidth.toFloat(), menuBase.height
    )
    val anchor = if (layout.showFastForward) place(TouchControl.FAST_FORWARD, ff) else menuBase
    if (layout.showRewind) {
        place(TouchControl.REWIND, TouchRect(
            anchor.left - gap - hud.rewindWidth / 2f, anchor.cy, hud.rewindWidth.toFloat(), menuBase.height
        ))
    }
    if (!draft && conflicts.isNotEmpty() && layout != TouchLayout()) {
        val defaults = resolveTouchLayout(window)
        return ResolvedTouchLayout(window, game, area, defaults.menu, badge, defaults.controls, conflicts, usingDefaults = true)
    }
    return ResolvedTouchLayout(window, game, area, menu, badge, regions, conflicts)
}

/** For an unplaced shortcut, try the anchor and the nearest free edges of occupied boxes. */
private fun placeShortcut(
    target: TouchRect, area: TouchRect, badge: TouchRect, others: Collection<TouchRegion>
): TouchRect {
    val occupied = others.map { it.bounds } + listOf(badge)
    fun free(r: TouchRect) = occupied.none { r.intersects(it) }
    if (free(target)) return target
    val xs = mutableListOf(target.cx)
    val ys = mutableListOf(target.cy)
    for (r in occupied) {
        xs.add(r.left - target.width / 2)
        xs.add(r.right + target.width / 2)
        ys.add(r.top - target.height / 2)
        ys.add(r.bottom + target.height / 2)
    }
    var nearest = target
    var distance = Float.POSITIVE_INFINITY
    for (x in xs) for (y in ys) {
        val candidate = target.copy(cx = x, cy = y).fit(area)
        val d = hypot(candidate.cx - target.cx, candidate.cy - target.cy)
        if (d < distance && free(candidate)) {
            nearest = candidate
            distance = d
        }
    }
    return nearest
}

package com.recompboy.ui

import kotlin.math.roundToInt

internal enum class TouchArrangement(val minimum: Int) {
    ROW(2), COLUMN(2), MATCH_SIZE(2), HORIZONTAL_GAPS(3), VERTICAL_GAPS(3)
}

/** Use the first tap as the reference. Spacing instead preserves the outer edges
 * in spatial order. Build all edits from one snapshot so shortcut auto-placement
 * cannot move the reference partway through the operation.
 */
internal fun arrangeControls(
    layout: TouchLayout,
    resolved: ResolvedTouchLayout,
    selection: List<TouchControl>,
    action: TouchArrangement
): TouchLayout? {
    val controls = selection.distinct().map { resolved.controls[it] ?: return null }
    if (controls.size < action.minimum || controls.any { it.bounds.height <= 0f }) return null
    val area = resolved.area
    val anchor = controls.first().bounds
    val edits = layout.edits.toMutableMap()

    fun place(region: TouchRegion, target: TouchRect, scale: Int = edits[region.id]?.scalePercent ?: 100) {
        if (target == region.bounds && region.id != TouchControl.REWIND &&
            region.id != TouchControl.FAST_FORWARD
        ) return
        val center = area.centerFraction(target, target.cx, target.cy)
        edits[region.id] = TouchEdit(center, scale)
    }

    when (action) {
        TouchArrangement.ROW, TouchArrangement.COLUMN -> {
            val row = action == TouchArrangement.ROW
            val largest = controls.maxOf { if (row) it.bounds.height else it.bounds.width }
            if (largest > (if (row) area.height else area.width)) return null
            val line = if (row) {
                anchor.cy.coerceIn(area.top + largest / 2, area.bottom - largest / 2)
            } else {
                anchor.cx.coerceIn(area.left + largest / 2, area.right - largest / 2)
            }
            for (region in controls) {
                place(region, if (row) region.bounds.copy(cy = line) else region.bounds.copy(cx = line))
            }
        }
        TouchArrangement.MATCH_SIZE -> {
            for (region in controls) {
                val rect = region.bounds
                val oldScale = edits[region.id]?.scalePercent ?: 100
                val desired = (oldScale * anchor.height / rect.height).roundToInt()
                if (desired !in TOUCH_SCALE_MIN..TOUCH_SCALE_MAX) return null
                val scale = snapTouchScale(desired)
                val factor = scale.toFloat() / oldScale
                place(region, rect.copy(width = rect.width * factor, height = rect.height * factor), scale)
            }
        }
        TouchArrangement.HORIZONTAL_GAPS, TouchArrangement.VERTICAL_GAPS -> {
            val horizontal = action == TouchArrangement.HORIZONTAL_GAPS
            fun TouchRect.length() = if (horizontal) width else height
            val sorted = controls.sortedBy { if (horizontal) it.bounds.cx else it.bounds.cy }
            val start = sorted.first().bounds.run { if (horizontal) left else top }
            val end = sorted.last().bounds.run { if (horizontal) right else bottom }
            val occupied = sorted.sumOf { it.bounds.length().toDouble() }.toFloat()
            val gap = (end - start - occupied) / (sorted.size - 1)
            if (gap < 0f) return null
            var edge = start
            for (region in sorted) {
                val rect = region.bounds
                val center = edge + rect.length() / 2
                place(region, if (horizontal) rect.copy(cx = center) else rect.copy(cy = center))
                edge += rect.length() + gap
            }
        }
    }
    return layout.copy(edits = edits)
}

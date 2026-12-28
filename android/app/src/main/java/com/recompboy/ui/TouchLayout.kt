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
internal fun dpadMask(dx: Float, dy: Float, radius: Float): Int {
    if (hypot(dx, dy) > radius * 1.45f) return 0
    val threshold = maxOf(radius * .25f, maxOf(abs(dx), abs(dy)) * .625f)
    var mask = 0
    if (dx > threshold) mask = mask or NativeEngine.INPUT_RIGHT
    if (dx < -threshold) mask = mask or NativeEngine.INPUT_LEFT
    if (dy < -threshold) mask = mask or NativeEngine.INPUT_UP
    if (dy > threshold) mask = mask or NativeEngine.INPUT_DOWN
    return mask
}

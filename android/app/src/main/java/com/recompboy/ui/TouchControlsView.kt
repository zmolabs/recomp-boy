package com.recompboy.ui

import android.content.Context
import android.graphics.Canvas
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.google.android.material.button.MaterialButton

class TouchControlsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    var onInputMaskChanged: ((Int) -> Unit)? = null
    var canPlay: () -> Boolean = { false }
    private val hapticEffect = touchHapticEffect(Build.MANUFACTURER, Build.DEVICE)
    internal val feedback = TouchFeedback { performHapticFeedback(hapticEffect) }
    private val painter = TouchPainter()
    internal var geometry: ResolvedTouchLayout? = null
        set(value) {
            if (field === value) return
            cancelInput()
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        geometry?.let { painter.draw(canvas, it, feedback.mask) }
    }

    fun cancelInput() {
        val old = feedback.mask
        feedback.cancel()
        if (old != 0) {
            onInputMaskChanged?.invoke(0)
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        cancelInput()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val layout = geometry ?: return true
        val action = event.actionMasked
        if (!canPlay() || action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
            cancelInput()
            return true
        }
        val lifting = action == MotionEvent.ACTION_POINTER_UP
        var mask = 0
        for (i in 0 until event.pointerCount) {
            if (lifting && i == event.actionIndex) continue
            mask = mask or layout.hitTestPoint(event.getX(i), event.getY(i))
        }
        val old = feedback.mask
        feedback.update(mask, down = action == MotionEvent.ACTION_DOWN, releasing = lifting)
        if (feedback.mask != old) {
            onInputMaskChanged?.invoke(feedback.mask)
            invalidate()
        }
        return true
    }
}

/** Click synchronously on release so a queued click cannot outlive its game state. */
class TouchShortcut(context: Context, attrs: AttributeSet) : MaterialButton(context, attrs) {
    var canPlay: () -> Boolean = { false }
    var onTouchClick: (() -> Unit)? = null

    override fun performClick(): Boolean = canPlay() && isShown && super.performClick()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val inside = event.x >= 0 && event.x < width && event.y >= 0 && event.y < height
        when {
            !canPlay() || !inside -> isPressed = false
            event.actionMasked == MotionEvent.ACTION_DOWN -> isPressed = true
            event.actionMasked == MotionEvent.ACTION_MOVE -> Unit
            event.actionMasked == MotionEvent.ACTION_UP && isPressed -> {
                isPressed = false
                if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) onTouchClick?.invoke()
                performClick()
            }
            else -> isPressed = false
        }
        return true
    }

    override fun onDetachedFromWindow() {
        isPressed = false
        super.onDetachedFromWindow()
    }
}

package com.recompboy.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.recompboy.nativebridge.NativeEngine
import kotlin.math.hypot
import kotlin.math.min

/**
 * Lightweight multi-touch Game Boy control overlay (D-pad, A, B, Select, Start).
 * Designed to sit cleanly in pillarbox margins on landscape screens and bottom area in portrait.
 */
class TouchControlsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onInputMaskChanged: ((Int) -> Unit)? = null

    internal var portrait: PortraitControls? = null
        set(value) {
            if (field == value) return
            field = value
            updateGeometry(width, height)
            invalidate()
        }

    private var currentMask = 0
    private var dpadCx = 0f
    private var dpadCy = 0f
    private var dpadRadius = 0f

    private var btnACx = 0f
    private var btnACy = 0f
    private var btnBCx = 0f
    private var btnBCy = 0f
    private var btnRadius = 0f

    private val selectRect = RectF()
    private val startRect = RectF()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(105, 37, 36, 48)
        style = Paint.Style.FILL
    }
    private val portraitArmPaint = Paint(fillPaint).apply { color = Color.rgb(75, 75, 95) }
    private val actionPaint = Paint(fillPaint).apply { color = Color.argb(160, 149, 32, 75) }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 169, 187, 88)
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(135, 220, 235, 224)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 240, 248, 242)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGeometry(w, h)
    }

    private fun updateGeometry(w: Int, h: Int) {
        // A held pointer belongs to the old hit regions until the next touch event.
        if (currentMask != 0) {
            currentMask = 0
            onInputMaskChanged?.invoke(0)
        }
        val phone = portrait
        val unit = phone?.unit ?: min(w, h).toFloat()
        val margin = unit * 0.06f

        val pillW = unit * (if (phone != null) .22f else .16f)
        val pillH = phone?.rowHeight?.toFloat() ?: (unit * .062f)
        val pillY = phone?.pillY ?: (h - margin * .7f - pillH)
        val midX = w * 0.5f
        selectRect.set(midX - pillW - 14f, pillY, midX - 14f, pillY + pillH)
        startRect.set(midX + 14f, pillY, midX + pillW + 14f, pillY + pillH)

        dpadRadius = unit * 0.155f
        dpadCx = margin + dpadRadius
        dpadCy = phone?.padY ?: (h - pillH - margin * 1.4f - dpadRadius)

        btnRadius = unit * 0.085f
        btnACx = w - margin - btnRadius
        btnACy = dpadCy + dpadRadius - btnRadius * 1.85f
        btnBCx = btnACx - btnRadius * 2.15f
        btnBCy = dpadCy + dpadRadius - btnRadius

        textPaint.textSize = btnRadius * 0.72f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // D-pad base & directional arms
        canvas.drawCircle(dpadCx, dpadCy, dpadRadius, fillPaint)
        canvas.drawCircle(dpadCx, dpadCy, dpadRadius, strokePaint)

        val armW = dpadRadius * 0.34f
        val armL = dpadRadius * 0.88f
        drawDpadArm(canvas, dpadCx - armW, dpadCy - armL, dpadCx + armW, dpadCy - armW * 0.5f, NativeEngine.INPUT_UP)
        drawDpadArm(canvas, dpadCx - armW, dpadCy + armW * 0.5f, dpadCx + armW, dpadCy + armL, NativeEngine.INPUT_DOWN)
        drawDpadArm(canvas, dpadCx - armL, dpadCy - armW, dpadCx - armW * 0.5f, dpadCy + armW, NativeEngine.INPUT_LEFT)
        drawDpadArm(canvas, dpadCx + armW * 0.5f, dpadCy - armW, dpadCx + armL, dpadCy + armW, NativeEngine.INPUT_RIGHT)

        // A and B buttons
        drawActionButton(canvas, btnACx, btnACy, "A", NativeEngine.INPUT_A)
        drawActionButton(canvas, btnBCx, btnBCy, "B", NativeEngine.INPUT_B)

        // Select and Start pills
        drawPill(canvas, selectRect, "SELECT", NativeEngine.INPUT_SELECT)
        drawPill(canvas, startRect, "START", NativeEngine.INPUT_START)
    }

    private fun drawDpadArm(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, bit: Int) {
        val paint = when {
            currentMask and bit != 0 -> activePaint
            portrait != null -> portraitArmPaint
            else -> fillPaint
        }
        canvas.drawRoundRect(l, t, r, b, 10f, 10f, paint)
    }

    private fun drawActionButton(canvas: Canvas, cx: Float, cy: Float, label: String, bit: Int) {
        val paint = if ((currentMask and bit) != 0) activePaint else actionPaint
        canvas.drawCircle(cx, cy, btnRadius, paint)
        canvas.drawCircle(cx, cy, btnRadius, strokePaint)
        canvas.drawText(label, cx, cy + textPaint.textSize * 0.35f, textPaint)
    }

    private fun drawPill(canvas: Canvas, rect: RectF, label: String, bit: Int) {
        val paint = if ((currentMask and bit) != 0) activePaint else fillPaint
        val r = rect.height() * 0.5f
        canvas.drawRoundRect(rect, r, r, paint)
        canvas.drawRoundRect(rect, r, r, strokePaint)
        val savedSize = textPaint.textSize
        textPaint.textSize = min(rect.height() * .44f, rect.width() * .18f)
        canvas.drawText(label, rect.centerX(), rect.centerY() + textPaint.textSize * 0.35f, textPaint)
        textPaint.textSize = savedSize
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        var mask = 0
        val action = event.actionMasked
        val skipIndex = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP ||
            action == MotionEvent.ACTION_CANCEL
        ) {
            event.actionIndex
        } else {
            -1
        }

        if (action != MotionEvent.ACTION_CANCEL) {
            for (i in 0 until event.pointerCount) {
                if (i == skipIndex) continue
                val x = event.getX(i)
                val y = event.getY(i)
                mask = mask or hitTestPoint(x, y)
            }
        }

        if (mask != currentMask) {
            currentMask = mask
            onInputMaskChanged?.invoke(mask)
            invalidate()
        }
        return true
    }

    private fun hitTestPoint(x: Float, y: Float): Int {
        // The visible pills take priority over the extended thumb-roll areas.
        if (selectRect.contains(x, y)) return NativeEngine.INPUT_SELECT
        if (startRect.contains(x, y)) return NativeEngine.INPUT_START

        // D-pad (generous hit radius for smooth thumb rolling)
        val dx = x - dpadCx
        val dy = y - dpadCy
        val direction = dpadMask(dx, dy, dpadRadius)
        if (direction != 0) return direction

        // A / B buttons (allow simultaneous press when thumb bridges both)
        var bits = 0
        if (hypot(x - btnACx, y - btnACy) <= btnRadius * 1.35f) {
            bits = bits or NativeEngine.INPUT_A
        }
        if (hypot(x - btnBCx, y - btnBCy) <= btnRadius * 1.35f) {
            bits = bits or NativeEngine.INPUT_B
        }

        // Select / Start pills
        if (selectRect.contains(x, y)) bits = bits or NativeEngine.INPUT_SELECT
        if (startRect.contains(x, y)) bits = bits or NativeEngine.INPUT_START
        return bits
    }
}

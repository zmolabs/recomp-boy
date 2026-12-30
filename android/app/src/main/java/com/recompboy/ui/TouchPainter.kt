package com.recompboy.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.recompboy.nativebridge.NativeEngine
import kotlin.math.min

/** Game controls only. The host supplies the Menu, shortcut buttons and speed badge. */
internal class TouchPainter {
    private var currentMask = 0
    private var splitPortrait = false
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

    fun draw(canvas: Canvas, layout: ResolvedTouchLayout, mask: Int = 0) {
        currentMask = mask
        splitPortrait = layout.window.portrait != null
        val pad = layout.controls.getValue(TouchControl.DPAD).bounds
        val dpadCx = pad.cx
        val dpadCy = pad.cy
        val dpadRadius = pad.radius
        canvas.drawCircle(dpadCx, dpadCy, dpadRadius, fillPaint)
        canvas.drawCircle(dpadCx, dpadCy, dpadRadius, strokePaint)

        val armW = dpadRadius * 0.34f
        val armL = dpadRadius * 0.88f
        drawDpadArm(canvas, dpadCx - armW, dpadCy - armL, dpadCx + armW, dpadCy - armW * 0.5f, NativeEngine.INPUT_UP)
        drawDpadArm(canvas, dpadCx - armW, dpadCy + armW * 0.5f, dpadCx + armW, dpadCy + armL, NativeEngine.INPUT_DOWN)
        drawDpadArm(canvas, dpadCx - armL, dpadCy - armW, dpadCx - armW * 0.5f, dpadCy + armW, NativeEngine.INPUT_LEFT)
        drawDpadArm(canvas, dpadCx + armW * 0.5f, dpadCy - armW, dpadCx + armL, dpadCy + armW, NativeEngine.INPUT_RIGHT)

        // A and B buttons
        drawActionButton(canvas, layout.controls.getValue(TouchControl.A).bounds, "A", NativeEngine.INPUT_A)
        drawActionButton(canvas, layout.controls.getValue(TouchControl.B).bounds, "B", NativeEngine.INPUT_B)

        // Select and Start pills
        drawPill(canvas, layout.controls.getValue(TouchControl.SELECT).bounds, "SELECT", NativeEngine.INPUT_SELECT)
        drawPill(canvas, layout.controls.getValue(TouchControl.START).bounds, "START", NativeEngine.INPUT_START)
    }

    private fun drawDpadArm(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, bit: Int) {
        val paint = when {
            currentMask and bit != 0 -> activePaint
            splitPortrait -> portraitArmPaint
            else -> fillPaint
        }
        canvas.drawRoundRect(l, t, r, b, 10f, 10f, paint)
    }

    private fun drawActionButton(canvas: Canvas, rect: TouchRect, label: String, bit: Int) {
        val cx = rect.cx
        val cy = rect.cy
        val btnRadius = rect.radius
        textPaint.textSize = btnRadius * .72f
        val paint = if ((currentMask and bit) != 0) activePaint else actionPaint
        canvas.drawCircle(cx, cy, btnRadius, paint)
        canvas.drawCircle(cx, cy, btnRadius, strokePaint)
        canvas.drawText(label, cx, cy + textPaint.textSize * 0.35f, textPaint)
    }

    private fun drawPill(canvas: Canvas, rect: TouchRect, label: String, bit: Int) {
        val paint = if ((currentMask and bit) != 0) activePaint else fillPaint
        val r = rect.height * 0.5f
        canvas.drawRoundRect(rect.left, rect.top, rect.right, rect.bottom, r, r, paint)
        canvas.drawRoundRect(rect.left, rect.top, rect.right, rect.bottom, r, r, strokePaint)
        textPaint.textSize = min(rect.height * .44f, rect.width * .18f)
        canvas.drawText(label, rect.cx, rect.cy + textPaint.textSize * 0.35f, textPaint)
    }
}

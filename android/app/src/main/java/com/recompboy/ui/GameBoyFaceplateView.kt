package com.recompboy.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.recompboy.input.ActionSlot
import com.recompboy.input.InputProfile
import com.recompboy.input.InputTrigger
import kotlin.math.hypot
import kotlin.math.min

/**
 * Vector Game Boy faceplate reference matching Recomp Boy's DMG shell aesthetic.
 *
 * Shows canonical D-pad, diagonal B (lower-left) and A (upper-right) action
 * buttons, Turbo B / Turbo A indicators, and Select / Start pills with live
 * binding labels, focus highlighting, and direct tap-to-bind support.
 */
class GameBoyFaceplateView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onSlotTapped: ((ActionSlot) -> Unit)? = null

    private var profile: InputProfile = InputProfile.DEFAULT
    private var highlightedSlot: ActionSlot? = null

    private var scaleFactor = 1f
    private var originX = 0f
    private var originY = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        color = COLOR_INK_MUTED
        pathEffect = DashPathEffect(floatArrayOf(3.5f, 3f), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val tmpRect = RectF()
    private val turboBRect = RectF(158f, 60f, 222f, 84f)
    private val turboARect = RectF(230f, 52f, 294f, 76f)

    fun setProfile(newProfile: InputProfile) {
        if (profile != newProfile) {
            profile = newProfile
            invalidate()
        }
    }

    fun setHighlightedSlot(slot: ActionSlot?) {
        if (highlightedSlot != slot) {
            highlightedSlot = slot
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val defaultW = (320f * density).toInt()
        val measuredW = resolveSize(defaultW, widthMeasureSpec)
        val idealH = (measuredW * (VIRTUAL_H / VIRTUAL_W)).toInt()
            .coerceIn((150f * density).toInt(), (230f * density).toInt())
        val measuredH = resolveSize(idealH, heightMeasureSpec)
        setMeasuredDimension(measuredW, measuredH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        scaleFactor = min(width / VIRTUAL_W, height / VIRTUAL_H)
        originX = (width - VIRTUAL_W * scaleFactor) * 0.5f
        originY = (height - VIRTUAL_H * scaleFactor) * 0.5f

        canvas.save()
        canvas.translate(originX, originY)
        canvas.scale(scaleFactor, scaleFactor)

        drawShell(canvas)
        drawDpad(canvas)
        drawSelectStart(canvas)
        drawActionCluster(canvas)

        canvas.restore()
    }

    private fun drawShell(c: Canvas) {
        // Outer shadow + DMG shell body
        fillPaint.color = COLOR_SHELL_SHADOW
        tmpRect.set(3f, 5f, VIRTUAL_W - 1f, VIRTUAL_H - 1f)
        c.drawRoundRect(tmpRect, 14f, 14f, fillPaint)

        fillPaint.color = COLOR_SHELL
        tmpRect.set(1f, 1f, VIRTUAL_W - 3f, VIRTUAL_H - 4f)
        c.drawRoundRect(tmpRect, 14f, 14f, fillPaint)

        // Subtle top paper highlight
        fillPaint.color = COLOR_PAPER
        tmpRect.set(12f, 2.5f, VIRTUAL_W - 14f, 4.5f)
        c.drawRoundRect(tmpRect, 1f, 1f, fillPaint)

        strokePaint.color = COLOR_INK
        strokePaint.strokeWidth = 2f
        tmpRect.set(1f, 1f, VIRTUAL_W - 3f, VIRTUAL_H - 4f)
        c.drawRoundRect(tmpRect, 14f, 14f, strokePaint)

        // Top bezel & olive LCD header strip
        fillPaint.color = COLOR_BEZEL
        tmpRect.set(14f, 11f, VIRTUAL_W - 16f, 43f)
        c.drawRoundRect(tmpRect, 6f, 6f, fillPaint)

        fillPaint.color = COLOR_LCD
        tmpRect.set(24f, 17f, VIRTUAL_W - 26f, 37f)
        c.drawRoundRect(tmpRect, 3f, 3f, fillPaint)

        textPaint.color = COLOR_LCD_INK
        textPaint.textSize = 9.2f
        c.drawText("RECOMP BOY  •  CONTROLS", VIRTUAL_W * 0.5f, 30.2f, textPaint)
    }

    private fun drawDpad(c: Canvas) {
        val cx = 70f
        val cy = 118f
        // Recessed dish
        fillPaint.color = COLOR_RECESS
        c.drawCircle(cx, cy, 34f, fillPaint)

        // Cross arms
        fillPaint.color = COLOR_DPAD
        tmpRect.set(cx - 9.5f, cy - 26f, cx + 9.5f, cy + 26f)
        c.drawRoundRect(tmpRect, 3.5f, 3.5f, fillPaint)
        tmpRect.set(cx - 26f, cy - 9.5f, cx + 26f, cy + 9.5f)
        c.drawRoundRect(tmpRect, 3.5f, 3.5f, fillPaint)

        // Center thumb pivot dimple
        fillPaint.color = COLOR_INK
        c.drawCircle(cx, cy, 6.2f, fillPaint)

        textPaint.color = COLOR_INK_MUTED
        textPaint.textSize = 8f
        c.drawText("D-PAD", cx, cy + 45f, textPaint)
    }

    private fun drawSelectStart(c: Canvas) {
        val selectIsEnable = profile.hotkeyEnable == InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_SELECT)
        val startIsEnable = profile.hotkeyEnable == InputTrigger.Key(InputTrigger.KEYCODE_BUTTON_START)
        drawAngledPill(c, 108f, 182f, if (selectIsEnable) "SEL ★" else "SELECT", selectIsEnable)
        drawAngledPill(c, 156f, 182f, if (startIsEnable) "STR ★" else "START", startIsEnable)
    }

    private fun drawAngledPill(c: Canvas, cx: Float, cy: Float, label: String, accent: Boolean) {
        c.save()
        c.rotate(-22f, cx, cy)
        fillPaint.color = if (accent) COLOR_ACCENT else COLOR_SLATE
        tmpRect.set(cx - 17f, cy - 5.2f, cx + 17f, cy + 5.2f)
        c.drawRoundRect(tmpRect, 5.2f, 5.2f, fillPaint)
        c.restore()

        textPaint.color = if (accent) COLOR_ACCENT else COLOR_INK_MUTED
        textPaint.textSize = 7.2f
        c.drawText(label, cx + 2f, cy + 16.5f, textPaint)
    }

    private fun drawActionCluster(c: Canvas) {
        // Authentic angled Game Boy oval recess behind B and A
        c.save()
        c.rotate(-24f, 229f, 134f)
        fillPaint.color = COLOR_RECESS
        tmpRect.set(174f, 108f, 284f, 160f)
        c.drawRoundRect(tmpRect, 26f, 26f, fillPaint)
        c.restore()

        // Dashed connectors linking Turbo pills to B and A
        c.drawLine(turboBRect.centerX(), turboBRect.bottom + 1f, BTN_B_X, BTN_B_Y - BTN_R - 2f, dashPaint)
        c.drawLine(turboARect.centerX(), turboARect.bottom + 1f, BTN_A_X, BTN_A_Y - BTN_R - 2f, dashPaint)

        // Turbo pills above B and A
        drawTurboPill(c, turboBRect, "T·B", profile.turboB, highlightedSlot == ActionSlot.TURBO_B)
        drawTurboPill(c, turboARect, "T·A", profile.turboA, highlightedSlot == ActionSlot.TURBO_A)

        // Diagonal B (lower-left) and A (upper-right) face buttons
        drawFaceButton(c, BTN_B_X, BTN_B_Y, "B", profile.buttonB, highlightedSlot == ActionSlot.B)
        drawFaceButton(c, BTN_A_X, BTN_A_Y, "A", profile.buttonA, highlightedSlot == ActionSlot.A)
    }

    private fun drawFaceButton(
        c: Canvas,
        cx: Float,
        cy: Float,
        gbLabel: String,
        bound: InputTrigger,
        highlighted: Boolean
    ) {
        if (highlighted) {
            fillPaint.color = COLOR_HIGHLIGHT_HALO
            c.drawCircle(cx, cy, BTN_R + 5.5f, fillPaint)
        }
        fillPaint.color = if (highlighted) COLOR_HIGHLIGHT else COLOR_ACCENT
        c.drawCircle(cx, cy, BTN_R, fillPaint)

        strokePaint.color = if (highlighted) COLOR_INK else COLOR_ACCENT_DARK
        strokePaint.strokeWidth = if (highlighted) 2.6f else 1.8f
        c.drawCircle(cx, cy, BTN_R, strokePaint)

        textPaint.color = if (highlighted) COLOR_INK else Color.WHITE
        textPaint.textSize = 15f
        c.drawText(gbLabel, cx, cy + 5.3f, textPaint)

        // Bound physical key pill underneath the Game Boy button
        val badgeText = shortenLabel(bound.displayLabel())
        val badgeW = (badgeText.length * 6.5f + 16f).coerceIn(32f, 64f)
        val badgeTop = cy + BTN_R + 5f
        tmpRect.set(cx - badgeW * 0.5f, badgeTop, cx + badgeW * 0.5f, badgeTop + 17f)
        fillPaint.color = if (highlighted) COLOR_HIGHLIGHT else COLOR_SLATE
        c.drawRoundRect(tmpRect, 8.5f, 8.5f, fillPaint)
        if (highlighted) {
            strokePaint.color = COLOR_INK
            strokePaint.strokeWidth = 1.4f
            c.drawRoundRect(tmpRect, 8.5f, 8.5f, strokePaint)
        }

        textPaint.color = if (highlighted) COLOR_INK else Color.WHITE
        textPaint.textSize = 8.4f
        c.drawText(badgeText, cx, badgeTop + 11.6f, textPaint)
    }

    private fun drawTurboPill(
        c: Canvas,
        rect: RectF,
        prefix: String,
        bound: InputTrigger?,
        highlighted: Boolean
    ) {
        if (highlighted) {
            fillPaint.color = COLOR_HIGHLIGHT_HALO
            tmpRect.set(rect.left - 3.5f, rect.top - 3.5f, rect.right + 3.5f, rect.bottom + 3.5f)
            c.drawRoundRect(tmpRect, 13f, 13f, fillPaint)
        }
        fillPaint.color = when {
            highlighted -> COLOR_HIGHLIGHT
            bound != null -> COLOR_SLATE
            else -> COLOR_UNBOUND_BG
        }
        c.drawRoundRect(rect, 11f, 11f, fillPaint)

        strokePaint.color = if (highlighted) COLOR_INK else COLOR_SLATE
        strokePaint.strokeWidth = if (highlighted) 2f else 1.3f
        c.drawRoundRect(rect, 11f, 11f, strokePaint)

        val value = bound?.let { shortenLabel(it.displayLabel()) } ?: "—"
        textPaint.color = when {
            highlighted -> COLOR_INK
            bound != null -> Color.WHITE
            else -> COLOR_INK_MUTED
        }
        textPaint.textSize = 8.2f
        c.drawText("$prefix:$value", rect.centerX(), rect.centerY() + 3f, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (scaleFactor <= 0f) return super.onTouchEvent(event)
        val vx = (event.x - originX) / scaleFactor
        val vy = (event.y - originY) / scaleFactor
        val hit = hitTestSlot(vx, vy)
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (hit != null) {
                    highlightedSlot = hit
                    invalidate()
                    true
                } else {
                    false
                }
            }
            MotionEvent.ACTION_UP -> {
                if (hit != null) {
                    performClick()
                    onSlotTapped?.invoke(hit)
                    true
                } else {
                    false
                }
            }
            else -> hit != null
        }
    }

    override fun performClick(): Boolean = super.performClick()

    private fun hitTestSlot(vx: Float, vy: Float): ActionSlot? {
        if (hypot(vx - BTN_A_X, vy - BTN_A_Y) <= BTN_R + 12f) return ActionSlot.A
        if (hypot(vx - BTN_B_X, vy - BTN_B_Y) <= BTN_R + 12f) return ActionSlot.B
        if (vx in (turboARect.left - 6f)..(turboARect.right + 6f) &&
            vy in (turboARect.top - 6f)..(turboARect.bottom + 6f)
        ) {
            return ActionSlot.TURBO_A
        }
        if (vx in (turboBRect.left - 6f)..(turboBRect.right + 6f) &&
            vy in (turboBRect.top - 6f)..(turboBRect.bottom + 6f)
        ) {
            return ActionSlot.TURBO_B
        }
        return null
    }

    private fun shortenLabel(label: String): String =
        if (label.length <= 7) label else label.take(6) + "…"

    companion object {
        private const val VIRTUAL_W = 320f
        private const val VIRTUAL_H = 210f

        private const val BTN_R = 19f
        private const val BTN_B_X = 194f
        private const val BTN_B_Y = 144f
        private const val BTN_A_X = 264f
        private const val BTN_A_Y = 118f

        private const val COLOR_SHELL = 0xFFC9C8C0.toInt()
        private const val COLOR_SHELL_SHADOW = 0xFF8F8E88.toInt()
        private const val COLOR_RECESS = 0xFFB4B3AB.toInt()
        private const val COLOR_PAPER = 0xFFEDECE1.toInt()
        private const val COLOR_INK = 0xFF222734.toInt()
        private const val COLOR_INK_MUTED = 0xFF4B4E5C.toInt()
        private const val COLOR_BEZEL = 0xFF5A5C6C.toInt()
        private const val COLOR_LCD = 0xFF9BA863.toInt()
        private const val COLOR_LCD_INK = 0xFF253019.toInt()
        private const val COLOR_DPAD = 0xFF2B2D3A.toInt()
        private const val COLOR_ACCENT = 0xFF95204B.toInt()
        private const val COLOR_ACCENT_DARK = 0xFF6B1435.toInt()
        private const val COLOR_SLATE = 0xFF393950.toInt()
        private const val COLOR_UNBOUND_BG = 0xFFD9D8D0.toInt()
        private const val COLOR_HIGHLIGHT = 0xFFBDD36B.toInt()
        private const val COLOR_HIGHLIGHT_HALO = 0x66BDD36B.toInt()
    }
}

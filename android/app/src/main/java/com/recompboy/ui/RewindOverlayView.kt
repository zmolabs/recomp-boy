package com.recompboy.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.recompboy.R
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Nintendo Switch Online-style horizontal filmstrip rewind scrubber.
 * Operable via both touch (horizontal drag / tap / buttons) and gamepad/D-pad
 * (Left/Right, L1/R1, A to confirm, B/Back to cancel).
 */
class RewindOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    data class RewindSlot(
        val index: Int,
        val timestampMs: Long,
        val bitmap: Bitmap
    )

    var onConfirmSlot: ((Int) -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    private var slots: List<RewindSlot> = emptyList()
    private var selectedIndex: Int = 0
    private var latestTimestampMs: Long = 0L

    private val previewImage: ImageView
    private val headerLabel: TextView
    private val filmstripView: FilmstripCanvasView

    init {
        setBackgroundColor(Color.argb(243, 43, 43, 60))
        isClickable = true
        isFocusable = true

        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
        }

        headerLabel = TextView(context).apply {
            setTextColor(Color.parseColor("#EDECE1"))
            textSize = 15f
            gravity = Gravity.CENTER
            text = "Rewind"
        }
        root.addView(
            headerLabel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        previewImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
        }
        root.addView(
            previewImage,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        filmstripView = FilmstripCanvasView(context).apply {
            onSelectedChanged = { newIdx ->
                selectSlot(newIdx)
            }
        }
        root.addView(
            filmstripView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (108 * density).toInt()
            )
        )

        val controlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (10 * density).toInt(), 0, 0)
        }

        val btnCancel = Button(context).apply {
            text = "Cancel (B)"
            setTextColor(Color.WHITE)
            backgroundTintList = context.getColorStateList(R.color.shelf_key)
            setOnClickListener { onCancel?.invoke() }
        }
        val btnConfirm = Button(context).apply {
            text = "Resume Here (A)"
            setTextColor(Color.WHITE)
            backgroundTintList = context.getColorStateList(R.color.play_key)
            setOnClickListener { confirmSelection() }
        }

        val btnLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = (8 * density).toInt()
            marginEnd = (8 * density).toInt()
        }
        controlsRow.addView(btnCancel, btnLp)
        controlsRow.addView(btnConfirm, btnLp)
        root.addView(
            controlsRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        addView(
            root,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    fun openWithSlots(loadedSlots: List<RewindSlot>) {
        recycleBitmaps()
        slots = loadedSlots
        if (slots.isEmpty()) {
            visibility = View.GONE
            return
        }
        latestTimestampMs = slots.last().timestampMs
        selectedIndex = slots.lastIndex
        filmstripView.setSlots(slots, selectedIndex)
        updatePreview()
        visibility = View.VISIBLE
        requestFocus()
    }

    fun closeOverlay() {
        visibility = View.GONE
        recycleBitmaps()
        slots = emptyList()
    }

    fun stepSelection(delta: Int) {
        if (slots.isEmpty()) return
        selectSlot((selectedIndex + delta).coerceIn(0, slots.lastIndex))
    }

    fun confirmSelection() {
        if (slots.isEmpty()) {
            onCancel?.invoke()
            return
        }
        onConfirmSlot?.invoke(slots[selectedIndex].index)
    }

    private fun selectSlot(index: Int) {
        if (slots.isEmpty()) return
        val clamped = index.coerceIn(0, slots.lastIndex)
        if (clamped != selectedIndex) {
            selectedIndex = clamped
            filmstripView.setSelectedIndex(selectedIndex)
            updatePreview()
        }
    }

    private fun updatePreview() {
        val slot = slots.getOrNull(selectedIndex) ?: return
        previewImage.setImageBitmap(slot.bitmap)
        val relLabel = formatRelativeLabel(slot.timestampMs, latestTimestampMs)
        headerLabel.text = "Rewind  •  $relLabel  (${selectedIndex + 1}/${slots.size})  •  D-Pad / Drag to scrub"
    }

    private fun recycleBitmaps() {
        previewImage.setImageDrawable(null)
        for (s in slots) {
            if (!s.bitmap.isRecycled) {
                s.bitmap.recycle()
            }
        }
    }

    companion object {
        const val THUMB_WIDTH = 80
        const val THUMB_HEIGHT = 72

        fun decodeRgb565Bitmap(rawBytes: ByteArray): Bitmap {
            val bmp = Bitmap.createBitmap(THUMB_WIDTH, THUMB_HEIGHT, Bitmap.Config.RGB_565)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(rawBytes))
            return bmp
        }

        fun formatRelativeLabel(entryMs: Long, latestMs: Long): String {
            val deltaMs = max(0L, latestMs - entryMs)
            if (deltaMs < 100L) return "Now"
            return String.format(Locale.US, "-%.1fs", deltaMs / 1000.0)
        }
    }

    private class FilmstripCanvasView(context: Context) : View(context) {
        var onSelectedChanged: ((Int) -> Unit)? = null

        private var items: List<RewindSlot> = emptyList()
        private var latestMs: Long = 0L
        private var selected: Int = 0

        private var dragStartX = 0f
        private var dragStartSelected = 0
        private var isDragging = false

        private val bitmapPaint = Paint().apply {
            isFilterBitmap = false
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.argb(140, 200, 220, 205)
        }
        private val selectedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = Color.parseColor("#BDD36B")
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DCEEE0")
            textAlign = Paint.Align.CENTER
            textSize = 26f
        }
        private val srcRect = Rect(0, 0, THUMB_WIDTH, THUMB_HEIGHT)
        private val dstRect = RectF()

        fun setSlots(newItems: List<RewindSlot>, initialSelected: Int) {
            items = newItems
            latestMs = newItems.lastOrNull()?.timestampMs ?: 0L
            selected = initialSelected.coerceIn(0, max(0, newItems.lastIndex))
            invalidate()
        }

        fun setSelectedIndex(index: Int) {
            selected = index.coerceIn(0, max(0, items.lastIndex))
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (items.isEmpty() || width <= 0 || height <= 0) return

            val density = resources.displayMetrics.density
            val cardH = (height - 26f * density).coerceAtLeast(36f)
            val cardW = cardH * (THUMB_WIDTH.toFloat() / THUMB_HEIGHT.toFloat())
            val gap = 10f * density
            val stride = cardW + gap
            val centerX = width * 0.5f
            val topY = 4f * density

            labelPaint.textSize = 11f * density

            val visibleHalf = (width / stride).toInt() + 2
            val startIdx = max(0, selected - visibleHalf)
            val endIdx = min(items.lastIndex, selected + visibleHalf)

            for (i in startIdx..endIdx) {
                val offset = (i - selected) * stride
                val left = centerX + offset - cardW * 0.5f
                val right = left + cardW
                val bottom = topY + cardH
                dstRect.set(left, topY, right, bottom)

                val item = items[i]
                if (!item.bitmap.isRecycled) {
                    canvas.drawBitmap(item.bitmap, srcRect, dstRect, bitmapPaint)
                }
                canvas.drawRect(dstRect, if (i == selected) selectedBorderPaint else borderPaint)

                val label = formatRelativeLabel(item.timestampMs, latestMs)
                canvas.drawText(label, (left + right) * 0.5f, bottom + 16f * density, labelPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (items.isEmpty() || width <= 0 || height <= 0) return false
            val density = resources.displayMetrics.density
            val cardH = (height - 26f * density).coerceAtLeast(36f)
            val stride = cardH * (THUMB_WIDTH.toFloat() / THUMB_HEIGHT.toFloat()) + 10f * density

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.x
                    dragStartSelected = selected
                    isDragging = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - dragStartX
                    if (abs(dx) > 8f * density) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val deltaSlots = (-dx / stride).roundToInt()
                        val next = (dragStartSelected + deltaSlots).coerceIn(0, items.lastIndex)
                        if (next != selected) {
                            selected = next
                            onSelectedChanged?.invoke(selected)
                            invalidate()
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        val offsetFromCenter = event.x - width * 0.5f
                        val deltaSlots = (offsetFromCenter / stride).roundToInt()
                        val next = (selected + deltaSlots).coerceIn(0, items.lastIndex)
                        if (next != selected) {
                            selected = next
                            onSelectedChanged?.invoke(selected)
                            invalidate()
                        }
                    }
                    isDragging = false
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}

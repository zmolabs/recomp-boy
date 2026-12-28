package com.recompboy.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View
import com.recompboy.storage.ArtworkFitMode
import kotlin.math.min

/**
 * Lightweight non-focusable cartridge preview used in Compile ROM options
 * and in-game screenshot cover-art confirmation dialogs.
 */
class CartPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val renderer = CartShellRenderer()
    private var seedKey: String? = null
    private var title: String? = null
    private var isColor: Boolean = false
    private var artwork: Bitmap? = null
    private var artworkFitMode: ArtworkFitMode = ArtworkFitMode.CROP

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun updatePreview(
        seedKey: String,
        title: String,
        isColor: Boolean,
        artwork: Bitmap?,
        artworkFitMode: ArtworkFitMode
    ) {
        this.seedKey = seedKey
        this.title = title
        this.isColor = isColor
        this.artwork = artwork
        this.artworkFitMode = artworkFitMode
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val desired = (MAX_SIZE_DP * density).toInt()
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val heightMode = MeasureSpec.getMode(heightMeasureSpec)
        val heightSize = MeasureSpec.getSize(heightMeasureSpec)

        val w = when (widthMode) {
            MeasureSpec.EXACTLY -> widthSize
            MeasureSpec.AT_MOST -> min(desired, widthSize)
            else -> desired
        }
        val h = when (heightMode) {
            MeasureSpec.EXACTLY -> heightSize
            MeasureSpec.AT_MOST -> min(desired, heightSize)
            else -> desired
        }
        val side = min(w, h)
        setMeasuredDimension(
            if (widthMode == MeasureSpec.EXACTLY) widthSize else side,
            if (heightMode == MeasureSpec.EXACTLY) heightSize else side
        )
    }

    override fun onDraw(canvas: Canvas) {
        val side = min(width, height).toFloat()
        if (side <= 0f) return
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        // Leave a small margin so rounded corners and bottom lip never clip.
        val scale = (side * 0.92f) / 100f
        canvas.scale(scale, scale)
        renderer.drawCart(
            canvas = canvas,
            seedKey = seedKey,
            title = title,
            isColor = isColor,
            isEmpty = false,
            artwork = artwork,
            artworkFitMode = artworkFitMode
        )
        canvas.restore()
    }

    companion object {
        private const val MAX_SIZE_DP = 148f
    }
}

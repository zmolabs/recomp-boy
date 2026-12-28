package com.recompboy.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import com.recompboy.storage.ArtworkFitMode
import com.recompboy.storage.CartArtworkGeometry
import kotlin.math.abs
import kotlin.math.min

/**
 * Shared Canvas renderer for Recomp Boy's 100 x 100 unit cartridge shell
 * centered at (0, 0). Used by both [CartShelf] and [CartPreviewView].
 */
class CartShellRenderer {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect()
    private val dstRect = RectF()

    private val ink = 0xff222734.toInt()
    private val shell = 0xffb7b6b4.toInt()
    private val paper = 0xffedece1.toInt()
    private val accents = intArrayOf(
        0xff96244d.toInt(),
        0xff393880.toInt(),
        0xff286664.toInt(),
        0xffa34825.toInt()
    )

    fun drawCart(
        canvas: Canvas,
        seedKey: String?,
        title: String?,
        isColor: Boolean,
        isEmpty: Boolean = false,
        artwork: Bitmap? = null,
        artworkFitMode: ArtworkFitMode = ArtworkFitMode.CROP
    ) {
        val seed = seedKey?.hashCode() ?: 0
        val accent = accents[seed and 3]

        fun box(x: Float, y: Float, w: Float, h: Float, color: Int, r: Float = 0f) {
            paint.color = color
            canvas.drawRoundRect(x, y, x + w, y + h, r, r, paint)
        }

        fun label(text: String, baseline: Float, font: Float, color: Int) {
            paint.color = color
            paint.textSize = font
            canvas.drawText(text, 0f, baseline, paint)
        }

        // Cartridge shell body, top grip ridges, and recessed header pill
        box(-50f, -49f, 100f, 100f, 0xff777784.toInt(), 3f)
        box(-50f, -50f, 100f, 98f, shell, 3f)
        box(-49f, -49f, 98f, 1f, paper)
        repeat(5) { box(-50f, -43f + it * 3, 100f, 1f, 0xff909098.toInt()) }
        box(-38f, -46f, 76f, 19f, shell, 8f)
        box(-36f, -45f, 72f, 16f, 0xff95959c.toInt(), 8f)
        label("RECOMP  BOY", -34f, 7f, paper)

        // Outer label bevel and cream paper sticker border
        box(-39f, -25f, 78f, 62f, ink, 3f)
        box(-38f, -24f, 76f, 60f, paper, 2f)

        if (artwork != null && !artwork.isRecycled && artwork.width > 0 && artwork.height > 0) {
            canvas.save()
            canvas.clipRect(
                CartArtworkGeometry.LABEL_LEFT,
                CartArtworkGeometry.LABEL_TOP,
                CartArtworkGeometry.LABEL_RIGHT,
                CartArtworkGeometry.LABEL_BOTTOM
            )
            // Matte ink backdrop inside the 72 x 43 artwork window for FIT letterboxing
            // and transparent PNG contrast.
            paint.color = ink
            canvas.drawRect(
                CartArtworkGeometry.LABEL_LEFT,
                CartArtworkGeometry.LABEL_TOP,
                CartArtworkGeometry.LABEL_RIGHT,
                CartArtworkGeometry.LABEL_BOTTOM,
                paint
            )
            val placement = CartArtworkGeometry.computeLabelDrawRects(
                srcWidth = artwork.width,
                srcHeight = artwork.height,
                dstLeft = CartArtworkGeometry.LABEL_LEFT,
                dstTop = CartArtworkGeometry.LABEL_TOP,
                dstRight = CartArtworkGeometry.LABEL_RIGHT,
                dstBottom = CartArtworkGeometry.LABEL_BOTTOM,
                fitMode = artworkFitMode
            )
            srcRect.set(
                placement.srcRect.left,
                placement.srcRect.top,
                placement.srcRect.right,
                placement.srcRect.bottom
            )
            dstRect.set(
                placement.dstRect.left,
                placement.dstRect.top,
                placement.dstRect.right,
                placement.dstRect.bottom
            )
            canvas.drawBitmap(artwork, srcRect, dstRect, bitmapPaint)
            canvas.restore()
        } else {
            // Procedural mountain/sun sticker
            box(-36f, -22f, 72f, 43f, accent)
            paint.color = 0xffffcf72.toInt()
            canvas.drawCircle(14f, -7f, 10f, paint)
            for (i in 0..35) {
                val y = 14f - abs((i + (seed and 15)) % 18 - 9) * 2
                box(-36f + i * 2, y, 2f, 21f - y, ink)
            }
            val displayTitle = if (isEmpty) {
                "+"
            } else {
                title?.substringBefore(" (")?.trim()?.uppercase()?.ifEmpty { "+" } ?: "+"
            }
            val words = displayTitle.split(' ').filter { it.isNotEmpty() }.ifEmpty { listOf("+") }
            val split = if (words.size > 1) {
                (1 until words.size).minBy {
                    abs(words.take(it).joinToString(" ").length - displayTitle.length / 2)
                }
            } else {
                1
            }
            val lines = if (words.size > 1) {
                listOf(words.take(split).joinToString(" "), words.drop(split).joinToString(" "))
            } else {
                listOf(words[0])
            }
            val startBaseline = if (lines.size == 1) -3f else -7f
            for ((lineIdx, rawLine) in lines.withIndex()) {
                val font = min(10f, 110f / rawLine.length.coerceAtLeast(1)).coerceAtLeast(MIN_TITLE_FONT)
                paint.textSize = font
                val fitted = ellipsizeToWidth(rawLine, MAX_LABEL_LINE_WIDTH)
                val baseline = startBaseline + lineIdx * 11f
                label(fitted, baseline, font, ink)
                label(fitted, baseline - 1f, font, paper)
            }
        }

        val footer = when {
            isEmpty -> "EMPTY"
            isColor -> "COLOR  •  GBC"
            else -> "CLASSIC  •  DMG"
        }
        label(footer, 31f, 5.5f, ink)

        // Bottom alignment arrow
        repeat(4) { box(-5f + it, 40f + it, 10f - it * 2, 1f, 0xff85858e.toInt()) }
    }

    private fun ellipsizeToWidth(text: String, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsis = "…"
        val ellipsisWidth = paint.measureText(ellipsis)
        if (ellipsisWidth >= maxWidth) return ellipsis
        var end = text.length
        while (end > 0 && paint.measureText(text, 0, end) + ellipsisWidth > maxWidth) {
            end--
        }
        return if (end <= 0) ellipsis else text.substring(0, end).trimEnd() + ellipsis
    }

    companion object {
        private const val MIN_TITLE_FONT = 4.4f
        private const val MAX_LABEL_LINE_WIDTH = 68f
    }
}

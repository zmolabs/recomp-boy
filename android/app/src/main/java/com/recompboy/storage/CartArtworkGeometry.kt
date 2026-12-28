package com.recompboy.storage

import kotlin.math.roundToInt

enum class ArtworkFitMode(val key: String, val label: String) {
    CROP("crop", "Fill label (crop)"),
    FIT("fit", "Fit entire image");

    companion object {
        fun fromKey(raw: String?): ArtworkFitMode =
            entries.firstOrNull { it.key.equals(raw?.trim(), ignoreCase = true) } ?: CROP
    }
}

data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

data class FloatRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

data class ArtworkDrawPlacement(
    val srcRect: IntRect,
    val dstRect: FloatRect
)

/**
 * Pure-Kotlin geometry and downsampling math for cartridge artwork stickers.
 */
object CartArtworkGeometry {
    const val MAX_ARTWORK_DIM = 512
    const val MAX_INPUT_BYTES = 16 * 1024 * 1024

    // Cartridge inner artwork window bounds in CartShelf's 100 x 100 unit space.
    const val LABEL_LEFT = -36f
    const val LABEL_TOP = -22f
    const val LABEL_RIGHT = 36f
    const val LABEL_BOTTOM = 21f
    const val LABEL_CORNER_RADIUS = 0f

    fun computeSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        maxDim: Int = MAX_ARTWORK_DIM
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || maxDim <= 0) return 1
        val maxSide = maxOf(srcWidth, srcHeight)
        if (maxSide <= maxDim) return 1
        var sample = 1
        while ((maxSide / (sample * 2)) >= maxDim) {
            sample *= 2
        }
        return sample
    }

    fun computeScaledDimensions(
        srcWidth: Int,
        srcHeight: Int,
        maxDim: Int = MAX_ARTWORK_DIM
    ): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0 || maxDim <= 0) return 1 to 1
        if (srcWidth <= maxDim && srcHeight <= maxDim) return srcWidth to srcHeight
        val scale = maxDim.toDouble() / maxOf(srcWidth, srcHeight).toDouble()
        val dstW = (srcWidth * scale).roundToInt().coerceIn(1, maxDim)
        val dstH = (srcHeight * scale).roundToInt().coerceIn(1, maxDim)
        return dstW to dstH
    }

    fun computeLabelDrawRects(
        srcWidth: Int,
        srcHeight: Int,
        dstLeft: Float,
        dstTop: Float,
        dstRight: Float,
        dstBottom: Float,
        fitMode: ArtworkFitMode
    ): ArtworkDrawPlacement {
        val safeW = srcWidth.coerceAtLeast(1)
        val safeH = srcHeight.coerceAtLeast(1)
        val dstW = (dstRight - dstLeft).coerceAtLeast(0f)
        val dstH = (dstBottom - dstTop).coerceAtLeast(0f)
        val fullDst = FloatRect(dstLeft, dstTop, dstRight, dstBottom)
        val fullSrc = IntRect(0, 0, safeW, safeH)
        if (dstW <= 0f || dstH <= 0f) {
            return ArtworkDrawPlacement(fullSrc, fullDst)
        }

        val srcAspect = safeW.toFloat() / safeH.toFloat()
        val dstAspect = dstW / dstH

        return when (fitMode) {
            ArtworkFitMode.CROP -> {
                val srcRect = if (srcAspect > dstAspect) {
                    val cropW = (safeH * dstAspect).roundToInt().coerceIn(1, safeW)
                    val left = (safeW - cropW) / 2
                    IntRect(left, 0, left + cropW, safeH)
                } else {
                    val cropH = (safeW / dstAspect).roundToInt().coerceIn(1, safeH)
                    val top = (safeH - cropH) / 2
                    IntRect(0, top, safeW, top + cropH)
                }
                ArtworkDrawPlacement(srcRect, fullDst)
            }
            ArtworkFitMode.FIT -> {
                val dstRect = if (srcAspect > dstAspect) {
                    val fitH = (dstW / srcAspect).coerceIn(0f, dstH)
                    val top = dstTop + (dstH - fitH) / 2f
                    FloatRect(dstLeft, top, dstRight, top + fitH)
                } else {
                    val fitW = (dstH * srcAspect).coerceIn(0f, dstW)
                    val left = dstLeft + (dstW - fitW) / 2f
                    FloatRect(left, dstTop, left + fitW, dstBottom)
                }
                ArtworkDrawPlacement(fullSrc, dstRect)
            }
        }
    }
}

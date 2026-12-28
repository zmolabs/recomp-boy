package com.recompboy.storage

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

data class PreparedArtwork(
    val pngBytes: ByteArray,
    val width: Int,
    val height: Int,
    val previewBitmap: Bitmap
)

/**
 * Android framework image decoder, EXIF orienter, scaler, and PNG encoder for cartridge artwork.
 */
object CartArtworkProcessor {

    private const val STREAM_BUFFER_SIZE = 16 * 1024

    fun prepareArtwork(
        contentResolver: ContentResolver,
        uri: Uri,
        maxDim: Int = CartArtworkGeometry.MAX_ARTWORK_DIM
    ): Result<PreparedArtwork> = runCatching {
        val raw = contentResolver.openInputStream(uri)?.use { readBounded(it) }
            ?: error("Could not open selected image")
        require(raw.isNotEmpty()) { "Selected image file is empty" }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) {
            "Selected file is not a supported image"
        }

        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(raw)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = CartArtworkGeometry.computeSampleSize(
                bounds.outWidth,
                bounds.outHeight,
                maxDim
            )
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size, decodeOpts)
            ?: error("Could not decode selected image")

        try {
            val matrix = exifMatrix(orientation)
            if (matrix != null) {
                val oriented = Bitmap.createBitmap(
                    bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
                )
                if (oriented !== bitmap) {
                    bitmap.recycle()
                    bitmap = oriented
                }
            }

            if (bitmap.width > maxDim || bitmap.height > maxDim) {
                val (targetW, targetH) = CartArtworkGeometry.computeScaledDimensions(
                    bitmap.width, bitmap.height, maxDim
                )
                val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
                if (scaled !== bitmap) {
                    bitmap.recycle()
                    bitmap = scaled
                }
            }

            val pngBytes = encodePng(bitmap)
            require(pngBytes.isNotEmpty()) { "Failed to encode artwork PNG" }
            PreparedArtwork(
                pngBytes = pngBytes,
                width = bitmap.width,
                height = bitmap.height,
                previewBitmap = bitmap
            )
        } catch (t: Throwable) {
            bitmap.recycle()
            throw t
        }
    }

    fun decodeStoredArtwork(
        filePath: String,
        maxDim: Int = CartArtworkGeometry.MAX_ARTWORK_DIM
    ): Bitmap? {
        if (filePath.isBlank()) return null
        val file = File(filePath)
        if (!file.isFile) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(filePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = CartArtworkGeometry.computeSampleSize(
                    bounds.outWidth,
                    bounds.outHeight,
                    maxDim
                )
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            var bitmap = BitmapFactory.decodeFile(filePath, decodeOpts) ?: return null
            if (bitmap.width > maxDim || bitmap.height > maxDim) {
                val (targetW, targetH) = CartArtworkGeometry.computeScaledDimensions(
                    bitmap.width, bitmap.height, maxDim
                )
                val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
                if (scaled !== bitmap) {
                    bitmap.recycle()
                    bitmap = scaled
                }
            }
            bitmap
        }.getOrNull()
    }

    fun prepareFromRgbaFrame(
        rgbaBytes: ByteArray,
        width: Int = 160,
        height: Int = 144,
        pixelScale: Int = 3
    ): Result<PreparedArtwork> = runCatching {
        require(width > 0 && height > 0) { "Invalid frame dimensions" }
        require(pixelScale >= 1) { "Invalid pixel scale" }
        require(rgbaBytes.size == width * height * 4) {
            "Unexpected frame buffer size (${rgbaBytes.size})"
        }

        val maxSide = maxOf(width, height)
        val clampedScale = minOf(pixelScale, maxOf(1, CartArtworkGeometry.MAX_ARTWORK_DIM / maxSide))
        val outW = width * clampedScale
        val outH = height * clampedScale

        val src = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var result: Bitmap? = null
        try {
            src.copyPixelsFromBuffer(ByteBuffer.wrap(rgbaBytes))
            val scaled = if (outW != width || outH != height) {
                val s = Bitmap.createScaledBitmap(src, outW, outH, false)
                if (s !== src) src.recycle()
                s
            } else {
                src
            }
            result = scaled
            val pngBytes = encodePng(scaled)
            require(pngBytes.isNotEmpty()) { "Failed to encode screenshot PNG" }
            PreparedArtwork(
                pngBytes = pngBytes,
                width = scaled.width,
                height = scaled.height,
                previewBitmap = scaled
            )
        } catch (t: Throwable) {
            if (result != null && result !== src) result.recycle()
            if (!src.isRecycled) src.recycle()
            throw t
        }
    }

    private fun readBounded(input: java.io.InputStream): ByteArray {
        val maxBytes = CartArtworkGeometry.MAX_INPUT_BYTES
        val out = ByteArrayOutputStream()
        val buf = ByteArray(STREAM_BUFFER_SIZE)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException(
                    "Image exceeds ${maxBytes / (1024 * 1024)} MiB limit"
                )
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun exifMatrix(orientation: Int): Matrix? {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.setRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.setRotate(-90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
            else -> return null
        }
        return m
    }

    private fun encodePng(bitmap: Bitmap): ByteArray {
        val baos = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)) {
            "PNG compression failed"
        }
        return baos.toByteArray()
    }
}

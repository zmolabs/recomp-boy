package com.recompboy.ui

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * RAM-class-aware bounded bitmap cache for extracted SingleFile HTML guide images.
 *
 * Caps decoded pixel memory at 4 MiB on low-RAM / <= 3 GB handhelds (`isLowRamDevice`
 * or `memoryClass <= 256`) and 8 MiB on higher-RAM devices. Always performs a two-pass
 * `inJustDecodeBounds` + power-of-two `inSampleSize` decode so multi-megapixel images
 * never spike heap allocation.
 */
class GuideBitmapCache(context: Context) {

    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val isLowRamProfile: Boolean = run {
        val am = activityManager
        am == null || am.isLowRamDevice || am.memoryClass <= 256
    }

    val maxCacheBytes: Int = if (isLowRamProfile) {
        4 * 1024 * 1024
    } else {
        8 * 1024 * 1024
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decodeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "recomp-guide-img").apply { isDaemon = true }
    }
    private val generation = AtomicInteger(0)

    private val cache = object : LruCache<String, Bitmap>(maxCacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            if (value.isRecycled) 1 else value.allocationByteCount.coerceAtLeast(1)
    }

    fun getCached(key: String): Bitmap? {
        val bmp = cache.get(key)
        return if (bmp != null && !bmp.isRecycled) bmp else null
    }

    /**
     * Asynchronously decodes [imageFile] downsampled to fit within [reqWidth] × [reqHeight].
     * Invokes [onReady] on the main thread if [generation] has not advanced.
     */
    fun loadAsync(
        cacheKey: String,
        imageFile: File,
        reqWidth: Int,
        reqHeight: Int,
        onReady: (Bitmap?) -> Unit
    ) {
        getCached(cacheKey)?.let {
            onReady(it)
            return
        }
        val gen = generation.get()
        val maxW = reqWidth.coerceIn(120, if (isLowRamProfile) 720 else 1280)
        val maxH = reqHeight.coerceIn(120, if (isLowRamProfile) 960 else 1600)
        decodeExecutor.execute {
            if (gen != generation.get()) return@execute
            val bmp = decodeDownsampled(imageFile, maxW, maxH, preferRgb565 = isLowRamProfile || isJpegFile(imageFile))
            if (bmp != null && gen == generation.get()) {
                cache.put(cacheKey, bmp)
            } else if (bmp != null) {
                if (!bmp.isRecycled) bmp.recycle()
                return@execute
            }
            mainHandler.post {
                if (gen == generation.get()) {
                    onReady(bmp)
                }
            }
        }
    }

    /**
     * Synchronously decodes a standalone zoom image (caller owns lifecycle and MUST recycle
     * on dialog dismiss).
     */
    fun decodeForViewer(imageFile: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        val maxW = reqWidth.coerceIn(240, if (isLowRamProfile) 1080 else 1600)
        val maxH = reqHeight.coerceIn(240, if (isLowRamProfile) 1080 else 1600)
        return decodeDownsampled(imageFile, maxW, maxH, preferRgb565 = isJpegFile(imageFile))
    }

    /**
     * Cancels in-flight decodes, evicts all cached bitmaps, and recycles them.
     * Callers MUST detach/clear bound `ImageView`s before invoking this.
     */
    fun clearAndRecycle() {
        generation.incrementAndGet()
        val snapshot = cache.snapshot().values.toList()
        cache.evictAll()
        for (bmp in snapshot) {
            if (!bmp.isRecycled) {
                bmp.recycle()
            }
        }
    }

    /** Trims cache cleanly without recycling bitmaps that may still be drawn on-screen. */
    fun trimEvictOnly() {
        generation.incrementAndGet()
        cache.evictAll()
    }

    fun shutdown() {
        clearAndRecycle()
        decodeExecutor.shutdownNow()
    }

    private fun isJpegFile(file: File): Boolean {
        val name = file.name.lowercase()
        return name.endsWith(".jpg") || name.endsWith(".jpeg")
    }

    private fun decodeDownsampled(
        file: File,
        maxW: Int,
        maxH: Int,
        preferRgb565: Boolean
    ): Bitmap? {
        if (!file.isFile) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null

            var sample = 1
            while ((srcW / sample) > maxW || (srcH / sample) > maxH) {
                sample *= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = if (preferRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: OutOfMemoryError) {
            cache.evictAll()
            null
        } catch (_: Exception) {
            null
        }
    }
}

package com.recompboy.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.LruCache
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.withSave
import com.recompboy.R
import com.recompboy.storage.ArtworkFitMode
import com.recompboy.storage.CartArtworkProcessor
import com.recompboy.storage.CartEntry
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** Draw only the selected cartridge and its neighbours, with a bounded async artwork cache. */
class CartShelf(context: Context, attrs: AttributeSet) : View(context, attrs) {
    init {
        // The underline below the selected cartridge already shows D-pad focus.
        setDefaultFocusHighlightEnabled(false)
        clipToOutline = true
    }

    private val renderer = CartShellRenderer()
    private val artworkCache = LruCache<String, Bitmap>(MAX_CACHED_ARTWORKS)
    private val inFlightKeys = Collections.synchronizedSet(mutableSetOf<String>())
    private val failedKeys = Collections.synchronizedSet(mutableSetOf<String>())
    private var activeKeys: Set<String> = emptySet()
    private val artworkExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cart-shelf-artwork").apply { isDaemon = true }
    }
    private var carts: List<CartEntry> = emptyList()
    private var index = 0
    private var offset = 0f
    private val slide = ValueAnimator.ofFloat(1f, 0f).apply {
        duration = 180
        addUpdateListener {
            offset = it.animatedValue as Float
            invalidate()
        }
    }
    private var insertion: ValueAnimator? = null
    val inserting get() = insertion != null

    fun insert(onSeated: () -> Unit) = animateCart(0f, 1f, onSeated)

    fun eject() = animateCart(1f, 0f) {
        insertion = null
        invalidate()
    }

    private fun animateCart(from: Float, to: Float, onComplete: () -> Unit) {
        cancelPendingLongPress()
        longPressTriggered = false
        if (inserting || selected == null) return
        slide.end()
        val animator = ValueAnimator.ofFloat(from, to).apply {
            duration = 610
            interpolator = LinearInterpolator()
            addUpdateListener { invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animation === insertion) onComplete()
                }
            })
        }
        insertion = animator
        animator.start()
    }

    // Keep the seated frame visible during the transition to GameActivity.
    fun cancelPendingInsertion() {
        cancelPendingLongPress()
        longPressTriggered = false
        if (insertion?.isStarted == true) resetInsertion()
    }

    fun resetInsertion() {
        cancelPendingLongPress()
        longPressTriggered = false
        val animator = insertion ?: return
        insertion = null
        animator.cancel()
        invalidate()
    }

    private var startX = 0f
    private var startY = 0f
    private var longPressTriggered = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val longPressRunnable = Runnable {
        if (inserting) return@Runnable
        val cart = selected ?: return@Runnable
        longPressTriggered = true
        slide.end()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onCartSettingsRequested(cart)
    }

    private fun cancelPendingLongPress() {
        removeCallbacks(longPressRunnable)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("monospace", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val ink = 0xff222734.toInt()
    private val paper = 0xffedece1.toInt()
    private val focusColor = context.getColor(R.color.lcd)
    private val size get() = min(min(width * .64f, height * .84f), 350 * resources.displayMetrics.density)
    val count get() = carts.size
    val selected get() = carts.getOrNull(index)
    var onSelection: (CartEntry?, Int) -> Unit = { _, _ -> }
    var onCartSettingsRequested: (CartEntry) -> Unit = {}

    fun submit(entries: List<CartEntry>, id: String?) {
        carts = entries
        activeKeys = entries.mapNotNull(::artworkKey).toSet()
        // Prune stale artwork entries while never recycling bitmaps still referenced by Canvas.
        val cachedSnapshot = artworkCache.snapshot().keys.toList()
        for (key in cachedSnapshot) {
            if (key !in activeKeys) {
                artworkCache.remove(key)
            }
        }
        failedKeys.clear()
        index = entries.indexOfFirst { it.cartId == id }.coerceAtLeast(0)
        move(0)
    }

    fun move(delta: Int) {
        if (inserting) return
        if (delta != 0) {
            cancelPendingLongPress()
            longPressTriggered = false
        }
        if (delta != 0 && carts.size > 1) {
            slide.setFloatValues(delta.toFloat(), 0f)
            slide.start()
        }
        index = Math.floorMod(index + delta, carts.size.coerceAtLeast(1))
        contentDescription = selected?.title ?: "Add a game"
        prewarmVisibleArtworks()
        onSelection(selected, index)
        invalidate()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> move(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> move(1)
            KeyEvent.KEYCODE_BUTTON_A -> if (event.repeatCount == 0) performClick()
            KeyEvent.KEYCODE_BUTTON_SELECT -> {
                if (event.repeatCount == 0 && !inserting) {
                    selected?.let {
                        slide.end()
                        onCartSettingsRequested(it)
                    }
                }
            }
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    override fun performClick(): Boolean {
        slide.end()
        return super.performClick()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPendingLongPress()
                longPressTriggered = false
                requestFocus()
                startX = event.x
                startY = event.y
                val inCenterBand = event.x >= (width - size) / 2f && event.x <= (width + size) / 2f
                if (!inserting && selected != null && inCenterBand) {
                    postDelayed(longPressRunnable, longPressTimeout)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(event.x - startX, event.y - startY) > touchSlop) {
                    cancelPendingLongPress()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                cancelPendingLongPress()
                longPressTriggered = false
            }
            MotionEvent.ACTION_UP -> {
                cancelPendingLongPress()
                if (longPressTriggered) {
                    longPressTriggered = false
                    return true
                }
                val dx = event.x - startX
                when {
                    abs(dx) > size * .14f -> move(if (dx < 0) 1 else -1)
                    event.x < (width - size) / 2 -> move(-1)
                    event.x > (width + size) / 2 -> move(1)
                    else -> performClick()
                }
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (size <= 0f) return
        canvas.withSave {
            translate(this@CartShelf.width / 2f, this@CartShelf.height / 2f)
            scale(size / 100, size / 100)
            drawShelf(this)
        }
    }

    private fun drawShelf(canvas: Canvas) {
        insertion?.let {
            drawInsertion(canvas, it.animatedValue as Float)
            return
        }
        if (carts.size < 2) {
            drawCart(canvas, selected)
        } else {
            val extra = if (offset > 0) -2 else 2
            for (side in minOf(-1, extra)..maxOf(1, extra)) {
                val distance = side + offset
                if (abs(distance) >= 2) continue
                val depth = abs(distance).coerceAtMost(1f)
                val scale = 1f - .18f * depth
                canvas.save()
                canvas.translate(100f * distance, 6f * depth)
                canvas.scale(scale, scale)
                drawCart(canvas, carts[Math.floorMod(index + side, carts.size)])
                canvas.restore()
            }
        }
        if (isFocused) {
            paint.color = focusColor
            canvas.drawRoundRect(-16f, 53f, 16f, 55f, 1f, 1f, paint)
        }
    }

    private fun drawInsertion(c: Canvas, time: Float) {
        fun phase(start: Float, end: Float): Float {
            val t = ((time - start) / (end - start)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        val lift = phase(0f, .32f)
        val push = phase(.34f, .79f)
        val settle = phase(.79f, .9f)
        if (count > 1 && lift < 1f) {
            for (side in -1..1 step 2) {
                c.save()
                c.translate(side * (100f + lift * (width / size * 50f + 50f)), 6f)
                c.scale(.82f, .82f)
                drawCart(c, carts[Math.floorMod(index + side, count)])
                c.restore()
            }
        }

        // The back rim rises behind the cart. Clip at the front lip as it seats.
        val lip = 30f + (1f - lift) * (height / size * 50f + 12f)
        paint.color = 0xff85858e.toInt()
        c.drawRoundRect(-62f, lip - 9f, 62f, lip + 17f, 5f, 5f, paint)
        paint.color = ink
        c.drawRoundRect(-45f, lip - 6f, 45f, lip + 3f, 3f, 3f, paint)
        c.save()
        c.clipRect(-52f, -58f, 52f, lip)
        c.translate(0f, -14f * lift + 68f * push - 2f * settle)
        val scale = 1f - .24f * lift
        c.scale(scale, scale)
        drawCart(c, selected)
        c.restore()

        paint.color = 0xff545465.toInt()
        c.drawRoundRect(-62f, lip, 62f, lip + 19f, 4f, 4f, paint)
        paint.color = paper
        c.drawRect(-58f, lip, 58f, lip + 1f, paint)
        paint.color = if (time >= .79f) 0xffff5151.toInt() else ink
        c.drawCircle(-52f, lip + 9f, 2.3f, paint)
        paint.color = paper
        paint.textSize = 5f
        c.drawText("POWER", -39f, lip + 11f, paint)
        paint.color = ink
        repeat(6) { c.drawRoundRect(30f + it * 4, lip + 5f, 32f + it * 4, lip + 14f, 1f, 1f, paint) }
    }

    override fun onDetachedFromWindow() {
        cancelPendingLongPress()
        longPressTriggered = false
        resetInsertion()
        slide.end()
        artworkCache.evictAll()
        inFlightKeys.clear()
        super.onDetachedFromWindow()
    }

    private fun artworkKey(entry: CartEntry?): String? {
        if (entry == null || entry.artworkPath.isBlank()) return null
        return "${entry.artworkPath}#${entry.artworkVersion}"
    }

    private fun prewarmVisibleArtworks() {
        if (carts.isEmpty()) return
        val seen = mutableSetOf<Int>()
        seen.add(index)
        if (carts.size > 1) {
            seen.add(Math.floorMod(index - 1, carts.size))
            seen.add(Math.floorMod(index + 1, carts.size))
        }
        for (i in seen) {
            requestArtworkIfNeeded(carts.getOrNull(i))
        }
    }

    private fun requestArtworkIfNeeded(entry: CartEntry?): Bitmap? {
        val key = artworkKey(entry) ?: return null
        val cached = artworkCache.get(key)
        if (cached != null && !cached.isRecycled) return cached
        if (key in failedKeys || !inFlightKeys.add(key)) return null

        val path = entry!!.artworkPath
        artworkExecutor.execute {
            val decoded = try {
                CartArtworkProcessor.decodeStoredArtwork(path)
            } catch (_: Exception) {
                null
            }
            post {
                inFlightKeys.remove(key)
                if (!isAttachedToWindow || key !in activeKeys) return@post
                if (decoded != null) {
                    artworkCache.put(key, decoded)
                    invalidate()
                } else {
                    failedKeys.add(key)
                }
            }
        }
        return null
    }

    private fun drawCart(c: Canvas, entry: CartEntry?) {
        val artwork = requestArtworkIfNeeded(entry)
        renderer.drawCart(
            canvas = c,
            seedKey = entry?.cartId,
            title = entry?.title,
            isColor = entry != null && (entry.cgbFlag and 0x80) != 0,
            isEmpty = entry == null,
            artwork = artwork,
            artworkFitMode = entry?.artworkFitMode ?: ArtworkFitMode.CROP
        )
    }

    companion object {
        private const val MAX_CACHED_ARTWORKS = 6
    }
}

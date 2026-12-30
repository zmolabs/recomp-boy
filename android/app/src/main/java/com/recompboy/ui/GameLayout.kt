package com.recompboy.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.recompboy.R
import kotlin.math.roundToInt

/** Measure the unscaled controls, reserving the longest speed label even when inactive. */
internal fun measureTouchHud(context: Context): TouchHud {
    val row = FrameLayout(context)
    LayoutInflater.from(context).inflate(R.layout.touch_hud, row)
    fun measure(id: Int) = row.findViewById<View>(id).apply { measure(0, 0) }
    val menu = measure(R.id.btnHudMenu)
    val badge = measure(R.id.tvFastForwardBadge)
    return TouchHud(
        menu.measuredWidth, measure(R.id.btnHudFastForward).measuredWidth,
        measure(R.id.btnHudRewind).measuredWidth, menu.layoutParams.height,
        badge.measuredWidth, badge.measuredHeight
    )
}

class GameLayout(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private var safe = TouchInsets()
    private val surface by lazy { findViewById<View>(R.id.gameSurface) }
    private val controls by lazy { findViewById<TouchControlsView>(R.id.touchControls) }
    private val badge by lazy { findViewById<View>(R.id.tvFastForwardBadge) }
    private val menu by lazy { findViewById<Button>(R.id.btnHudMenu) }
    private val shortcuts by lazy {
        mapOf(
            TouchControl.FAST_FORWARD to findViewById<TouchShortcut>(R.id.btnHudFastForward),
            TouchControl.REWIND to findViewById<TouchShortcut>(R.id.btnHudRewind)
        )
    }
    private val hud by lazy { measureTouchHud(context) }
    private var layouts = TouchOrientation.entries.associateWith { TouchLayout() }
    private var resolved: ResolvedTouchLayout? = null

    init {
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val next = TouchInsets(cutout.left, cutout.top, cutout.right, cutout.bottom)
            if (safe != next) {
                safe = next
                requestLayout()
            }
            insets
        }
    }

    internal fun reload(store: TouchLayoutStore) {
        layouts = TouchOrientation.entries.associateWith(store::load)
        controls.feedback.enabled = store.hapticsEnabled
        resolved = null
        requestLayout()
    }

    fun cancelInput() {
        controls.cancelInput()
        shortcuts.values.forEach { it.isPressed = false }
    }

    fun showControls(show: Boolean) {
        if ((controls.visibility == VISIBLE) == show) return
        cancelInput()
        controls.visibility = if (show) VISIBLE else GONE
        shortcuts.values.forEach { it.visibility = GONE }
        resolved = null
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val density = resources.displayMetrics.density
        val visible = controls.visibility == VISIBLE
        val previous = resolved?.window
        if (previous == null || previous.width != width || previous.height != height ||
            previous.insets != safe || previous.density != density
        ) {
            cancelInput()
            val portrait = if (visible) portraitControls(width, height, safe.top, safe.bottom, density) else null
            val window = TouchWindow(width, height, density, safe, hud, portrait)
            val result = resolveTouchLayout(window, layouts.getValue(window.orientation))
            resolved = result
            controls.geometry = result.takeIf { visible }
            (surface.layoutParams as LayoutParams).apply {
                topMargin = if (portrait != null) safe.top else 0
                this.height = portrait?.gameHeight ?: LayoutParams.MATCH_PARENT
            }
            menu.place(result.menu)
            val menuScale = result.menu.height / hud.buttonHeight
            menu.textSize = 13f * menuScale
            val menuPadH = (12 * density * menuScale).roundToInt()
            menu.setPadding(menuPadH, 0, menuPadH, 0)
            badge.place(result.badge)
            for ((id, button) in shortcuts) {
                val bounds = result.controls[id]?.bounds
                button.visibility = if (visible && bounds != null) VISIBLE else GONE
                if (bounds != null) {
                    button.place(bounds)
                    button.textSize = 13f * bounds.height / hud.buttonHeight
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun View.place(rect: TouchRect) {
        (layoutParams as LayoutParams).apply {
            // The resolver uses physical display coordinates in every locale.
            @Suppress("RtlHardcoded")
            gravity = Gravity.TOP or Gravity.LEFT
            leftMargin = rect.left.roundToInt()
            topMargin = rect.top.roundToInt()
            width = rect.width.roundToInt()
            height = rect.height.roundToInt()
        }
    }
}

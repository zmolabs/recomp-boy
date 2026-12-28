package com.recompboy.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.recompboy.R
import kotlin.math.roundToInt

/** Keep the reader, rewind and touch overlay full-window while sizing the game surface. */
class GameLayout(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private var safe = Insets.NONE
    private val surface by lazy { findViewById<View>(R.id.gameSurface) }
    private val controls by lazy { findViewById<TouchControlsView>(R.id.touchControls) }
    private val badge by lazy { findViewById<View>(R.id.tvFastForwardBadge) }
    private val hud by lazy { findViewById<View>(R.id.hudButtons) }

    init {
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            if (safe != cutout) {
                safe = cutout
                requestLayout()
            }
            insets
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val density = resources.displayMetrics.density
        val portrait = if (controls.visibility == VISIBLE) {
            portraitControls(width, height, safe.top, safe.bottom, density)
        } else null
        (surface.layoutParams as LayoutParams).apply {
            topMargin = if (portrait != null) safe.top else 0
            this.height = portrait?.gameHeight ?: LayoutParams.MATCH_PARENT
        }
        val margin = (12 * density).roundToInt()
        (badge.layoutParams as LayoutParams).apply {
            topMargin = (portrait?.hudTop ?: safe.top) + margin
            marginStart = safe.left + margin
        }
        (hud.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or if (portrait != null) Gravity.CENTER_HORIZONTAL else Gravity.END
            topMargin = portrait?.hudTop ?: (safe.top + margin)
            marginEnd = if (portrait != null) margin else margin + safe.right
        }
        controls.portrait = portrait
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

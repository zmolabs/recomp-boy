package com.recompboy.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.WindowInsets
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.view.ViewCompat
import com.recompboy.R
import kotlin.math.roundToInt

/** Floating panels need the usable window width even when the shelf draws edge to edge. */
internal fun Activity.panelWidth(maxWidthPx: Int, fraction: Float = .94f): Int {
    val available = if (Build.VERSION.SDK_INT >= 30) {
        val metrics = windowManager.currentWindowMetrics
        val safe = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        metrics.bounds.width() - safe.left - safe.right
    } else {
        resources.displayMetrics.widthPixels
    }
    return minOf(maxWidthPx, (available * fraction).toInt())
}

/** Shared, single-column navigation for the shelf and the controller drawer. */
internal class PanelMenu(context: Context) : ScrollView(context) {
    private val column = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(10), dp(16), dp(12))
    }

    init {
        addView(column, MATCH_PARENT, WRAP_CONTENT)
        // Let the first action take controller focus instead of highlighting the viewport.
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        isFocusable = false
        setDefaultFocusHighlightEnabled(false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // AlertDialog can put focus on the footer before the first layout.
        post { if (isAttachedToWindow && !isInTouchMode) column.requestFocus() }
    }

    fun section(name: String) {
        val heading = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), if (column.childCount == 0) 0 else dp(10), dp(2), dp(2))
            addView(TextView(context).apply {
                text = name.uppercase()
                textSize = 12f
                letterSpacing = .08f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(context.getColor(R.color.berry))
                ViewCompat.setAccessibilityHeading(this, true)
            })
            addView(View(context).apply { setBackgroundColor(context.getColor(R.color.line)) },
                LinearLayout.LayoutParams(0, dp(1), 1f).apply { marginStart = dp(10) })
        }
        column.addView(heading)
    }

    fun header(view: View) = column.addView(view, MATCH_PARENT, WRAP_CONTENT)

    fun action(
        @DrawableRes icon: Int,
        label: String,
        value: String? = null,
        summary: String? = null,
        navigates: Boolean = true,
        onClick: () -> Unit
    ): MenuRow {
        return MenuRow(context, icon, label, value, summary, navigates, onClick).also {
            column.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(5)
            })
        }
    }
}

// Created only by the menu builders. Rows always require a label and an action.
@SuppressLint("ViewConstructor")
internal class MenuRow(
    context: Context,
    @DrawableRes icon: Int,
    label: String,
    value: String? = null,
    summary: String?,
    navigates: Boolean = true,
    onClick: () -> Unit
) : LinearLayout(context) {
    private val labelColors = context.getColorStateList(R.color.key_label)
    private val secondary = context.getColorStateList(R.color.row_secondary)
    val title = TextView(context)
    val detail = TextView(context)
    val status = value?.let { TextView(context) }

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setBackgroundResource(R.drawable.menu_row)
        setDefaultFocusHighlightEnabled(false)
        isFocusable = true
        setOnClickListener { onClick() }
        addView(symbol(icon, secondary), dp(22), dp(22))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            isDuplicateParentStateEnabled = true
            setPadding(dp(12), 0, dp(8), 0)
            addView(title.apply {
                text = label
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                isDuplicateParentStateEnabled = true
                setTextColor(labelColors)
            })
            if (summary != null) addView(detail.apply {
                text = summary
                textSize = 13f
                isDuplicateParentStateEnabled = true
                setTextColor(secondary)
            })
        }, LayoutParams(0, WRAP_CONTENT, 1f))
        if (status != null) addView(status.apply {
            text = value
            setPadding(0, 0, dp(6), 0)
            typeface = Typeface.MONOSPACE
            textSize = 13f
            isDuplicateParentStateEnabled = true
            setTextColor(secondary)
        })
        if (navigates) addView(symbol(R.drawable.ic_right, secondary), dp(16), dp(16))
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    private fun symbol(@DrawableRes icon: Int, colors: ColorStateList) = ImageView(context).apply {
        setImageResource(icon)
        imageTintList = colors
        isDuplicateParentStateEnabled = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
}

private fun View.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

package com.recompboy.ui

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.recompboy.R
import com.recompboy.map.MapSource
import com.recompboy.ui.GameMenuAction.*

@Suppress("DEPRECATION")
internal fun windowDisplayId(context: Context): Int =
    context.getSystemService(WindowManager::class.java).defaultDisplay.displayId

/** Only Android presentation displays are candidates. Never cover the game itself. */
internal fun Activity.companionDisplay(): Display? {
    val gameDisplay = windowDisplayId(this)
    return getSystemService(DisplayManager::class.java)
        .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        .firstOrNull { it.isValid && it.displayId != gameDisplay && it.state != Display.STATE_OFF }
}

/** The main activity remains the sole engine, input and storage owner. */
internal class GamePresentation(
    activity: Activity,
    display: Display,
    private val openMap: () -> Unit,
    private val inputTarget: () -> Window.Callback,
    private val onAction: (GameMenuAction) -> Unit
) : Presentation(activity, display, R.style.Theme_RecompBoy_Fullscreen) {
    val guide = GuideOverlayView(context, touchReader = true)
    private val content = FrameLayout(context)
    private var map: MapPanel? = null
    private val mapButton = Button(context).apply {
        text = "Map"
        textSize = 15f
        isAllCaps = false
        setTextColor(-1)
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_map, 0, 0, 0)
        compoundDrawablePadding = dp(8)
        backgroundTintList = ColorStateList.valueOf(0xff343952.toInt())
        setOnClickListener { openMap() }
    }
    private val tiles = mutableMapOf<GameMenuAction, MenuTile>()
    private val title = TextView(context)
    private val dialogs = mutableSetOf<AlertDialog>()

    // Touch can make this display the system's focused input target. Keep the
    // gamepad routed to the same engine or modal drawer on either display.
    override fun dispatchKeyEvent(event: KeyEvent) = inputTarget().dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        if (event.isFromSource(android.view.InputDevice.SOURCE_CLASS_JOYSTICK)) {
            inputTarget().dispatchGenericMotionEvent(event)
        } else super.dispatchGenericMotionEvent(event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setCancelable(false)
        window!!.apply {
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowCompat.getInsetsController(this, decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        val grid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(10))
            addView(LinearLayout(context).apply {
                setPadding(dp(8), 0, dp(4), 0)
                addView(title.apply {
                    setTextColor(0xffeae8dc.toInt())
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
                addView(mapButton, WRAP_CONTENT, MATCH_PARENT)
            }, MATCH_PARENT, dp(50))
        }
        for (section in GameMenuAction.sections) {
            val row = LinearLayout(context)
            for (action in section.actions) {
                val tile = MenuTile(action)
                tiles[action] = tile
                row.addView(tile, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                })
            }
            grid.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        }
        setContentView(content.apply {
            setBackgroundColor(0xff161822.toInt())
            addView(ScrollView(context).apply {
                isFillViewport = true
                addView(grid, MATCH_PARENT, WRAP_CONTENT)
            })
            guide.visibility = View.GONE
            addView(guide)
            ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                // Some handhelds draw a gesture handle even with zero reported insets.
                view.setPadding(safe.left, safe.top, safe.right, maxOf(safe.bottom, dp(16)))
                insets
            }
        })
    }

    fun updateMenu(cart: String, paused: Boolean, touchVisible: Boolean, fastForward: String, enabled: Boolean) {
        if (title.text != cart) title.text = cart
        tiles[PAUSE]?.label?.apply {
            val label = if (paused) "Resume" else "Pause"
            if (text != label) {
                text = label
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, if (paused) R.drawable.ic_resume else R.drawable.ic_pause, 0, 0)
            }
        }
        tiles[TOUCH]?.label?.apply {
            val label = if (touchVisible) "Hide controls" else "Show controls"
            if (text != label) text = label
        }
        tiles[FAST_FORWARD]?.label?.apply { if (text != fastForward) text = fastForward }
        mapButton.isEnabled = enabled
        if (tiles[PAUSE]?.isEnabled != enabled) {
            for (button in tiles.values) {
                button.isEnabled = enabled
                button.alpha = if (enabled) 1f else 0.5f
            }
        }
    }

    private inner class MenuTile(action: GameMenuAction) : FrameLayout(this@GamePresentation.context) {
        val label = TextView(context).apply {
            text = action.label
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xfffaf9f3.toInt())
            gravity = Gravity.CENTER
            minHeight = dp(76)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            compoundDrawablePadding = dp(6)
            val icon = if (action == PAUSE) R.drawable.ic_pause else action.icon
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0)
        }

        init {
            addView(label, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
            val shape = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(when (action) {
                    GUIDE -> 0xff95204b.toInt()
                    EXIT -> 0xff492c40.toInt()
                    else -> 0xff343952.toInt()
                })
            }
            background = RippleDrawable(ColorStateList.valueOf(0x44ffffff), shape, null)
            setOnClickListener { onAction(action) }
        }
    }

    /** Child dialogs need the presentation window's token, not the activity token. */
    fun prepareDialog(dialog: AlertDialog) {
        dialog.window?.apply {
            setType(WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG)
            attributes = attributes.apply { token = this@GamePresentation.window!!.decorView.windowToken }
        }
    }

    fun attachDialog(dialog: AlertDialog) {
        prepareDialog(dialog)
        dialogs.add(dialog)
    }

    val activeDialog: AlertDialog? get() = dialogs.lastOrNull { it.isShowing }

    fun forgetDialog(dialog: AlertDialog) {
        dialogs.remove(dialog)
    }

    fun showMap(cartId: String, importProfile: () -> Unit, loadSource: () -> MapSource) {
        if (map != null) return
        map = MapPanel(context, cartId, loadSource, importProfile, ::closeMap).also { content.addView(it) }
    }

    fun closeMap() {
        map?.let {
            it.close()
            content.removeView(it)
            map = null
        }
    }

    override fun onStop() {
        closeMap()
        dialogs.toList().forEach { it.dismiss() }
        guide.destroy()
        super.onStop()
    }

    private fun dp(size: Int) = (size * context.resources.displayMetrics.density).toInt()
}

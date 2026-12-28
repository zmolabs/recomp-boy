package com.recompboy.ui

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.recompboy.storage.SafStorage
import com.recompboy.storage.SaveConflictCause
import com.recompboy.storage.SaveConflictDetails
import com.recompboy.storage.SaveResolutionOutcome
import com.recompboy.storage.SaveTransferCodec
import com.recompboy.storage.SaveVersionInfo
import java.text.DateFormat
import java.util.Date

enum class ConflictDialogMode {
    PRE_LAUNCH,
    REVIEW
}

/**
 * Switch/Steam-style comparison dialog letting players inspect Local vs External battery saves
 * (timestamps, sizes, short SHA-256 fingerprints, causal/newer badges) and choose
 * "Keep Local Save" or "Use External Save" in one tap.
 */
class SaveConflictDialogController(
    private val activity: AppCompatActivity,
    private val storage: SafStorage,
    private val mode: ConflictDialogMode,
    private val onProceedToLaunch: (usedExternal: Boolean) -> Unit = {},
    private val onResolved: (message: String) -> Unit = {},
    private val onCancelled: () -> Unit = {}
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val colorBg = Color.rgb(248, 247, 242)
    private val colorCard = Color.WHITE
    private val colorCardBorder = Color.rgb(212, 210, 200)
    private val colorInk = Color.rgb(49, 49, 67)
    private val colorMuted = Color.rgb(98, 100, 118)
    private val colorBerry = Color.rgb(149, 32, 75)
    private val colorFocus = Color.rgb(40, 87, 117)
    private val colorNewerBg = Color.rgb(31, 111, 74)
    private val colorError = Color.rgb(176, 36, 46)

    private var dialog: Dialog? = null
    private var busy = false
    private var currentDetails: SaveConflictDetails? = null
    private var completed = false

    fun show(details: SaveConflictDetails) {
        dismissInternal(notifyCancel = false)
        currentDetails = details
        completed = false
        busy = false

        val panel = Dialog(activity)
        dialog = panel
        panel.requestWindowFeature(Window.FEATURE_NO_TITLE)
        panel.setCancelable(true)
        panel.setOnKeyListener { _, keyCode, event ->
            if (busy) return@setOnKeyListener true
            if (keyCode == KeyEvent.KEYCODE_BUTTON_B || keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    panel.cancel()
                }
                true
            } else {
                false
            }
        }
        panel.setOnCancelListener {
            if (!completed) {
                completed = true
                onCancelled()
            }
        }
        panel.setOnDismissListener {
            if (dialog === panel) {
                dialog = null
                currentDetails = null
            }
        }

        render(panel, details, statusText = null)
        panel.show()
        val width = activity.panelWidth(dp(620))
        panel.window?.setLayout(width, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    fun dismiss() = dismissInternal(notifyCancel = false)

    private fun dismissInternal(notifyCancel: Boolean) {
        val d = dialog
        dialog = null
        currentDetails = null
        if (!notifyCancel) completed = true
        if (d?.isShowing == true) d.dismiss()
    }

    private fun render(panel: Dialog, details: SaveConflictDetails, statusText: String?) {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorBg)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val titleText = when (details.cause) {
            SaveConflictCause.EXTERNAL_ONLY -> "External Save Found"
            SaveConflictCause.EXTERNAL_UPDATED -> "Newer Save Available"
            SaveConflictCause.BOTH_CHANGED, SaveConflictCause.FIRST_SYNC_CONFLICT -> "Save Data Conflict"
        }

        root.addView(TextView(activity).apply {
            text = titleText
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorInk)
        })

        root.addView(TextView(activity).apply {
            text = "${details.cartTitle}  •  ${details.fileName}"
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(colorBerry)
            setPadding(0, dp(2), 0, dp(6))
        })

        root.addView(TextView(activity).apply {
            text = causeDescription(details.cause)
            textSize = 13.5f
            setTextColor(colorMuted)
            setPadding(0, 0, 0, dp(10))
        })

        if (statusText != null) {
            root.addView(TextView(activity).apply {
                text = statusText
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorFocus)
                setPadding(0, 0, 0, dp(10))
            })
        }

        val localCard = buildVersionCard(
            heading = "This Device (Local)",
            badge = when {
                details.local == null -> "No local save"
                details.localIsNewer -> "Newer"
                else -> null
            },
            badgeColor = if (details.local == null) colorMuted else colorNewerBg,
            info = details.local,
            emptyMessage = "No local battery save exists on this device yet.",
            actionLabel = "Keep Local Save",
            actionHint = "Copies this save out to your Save copies folder.",
            actionEnabled = !busy && details.local != null,
            primaryAccent = details.localIsNewer && details.cause != SaveConflictCause.EXTERNAL_UPDATED,
            onAction = { handleKeepLocal(panel, details) }
        )
        root.addView(localCard.first)

        val externalBadge = when {
            !details.external.isValid -> "Invalid save"
            details.externalIsNewer -> "Newer"
            details.cause == SaveConflictCause.EXTERNAL_UPDATED -> "Updated externally"
            details.cause == SaveConflictCause.EXTERNAL_ONLY -> "Ready to import"
            else -> null
        }
        val externalBadgeColor = when {
            !details.external.isValid -> colorError
            details.externalIsNewer || details.cause == SaveConflictCause.EXTERNAL_UPDATED -> colorNewerBg
            else -> colorFocus
        }
        val externalCard = buildVersionCard(
            heading = "Save Copies Folder (External)",
            badge = externalBadge,
            badgeColor = externalBadgeColor,
            info = details.external,
            emptyMessage = "",
            actionLabel = "Use External Save",
            actionHint = if (details.external.trimmedRtcTrailerBytes > 0) {
                "Imports into this device (trims ${details.external.trimmedRtcTrailerBytes} B RTC trailer) and clears old auto resume."
            } else {
                "Imports into this device and clears old auto resume."
            },
            actionEnabled = !busy && details.external.isValid,
            primaryAccent = details.external.isValid &&
                (details.externalIsNewer ||
                    details.cause == SaveConflictCause.EXTERNAL_UPDATED ||
                    details.cause == SaveConflictCause.EXTERNAL_ONLY),
            onAction = { handleUseExternal(panel, details) }
        )
        root.addView(externalCard.first)

        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }

        if (mode == ConflictDialogMode.PRE_LAUNCH) {
            val skipLabel = if (details.local != null) "Play local only" else "Start without importing"
            footer.addView(makeActionButton(skipLabel, accent = false, enabled = !busy) {
                completed = true
                panel.dismiss()
                onProceedToLaunch(false)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginEnd = dp(8) }
            })
            footer.addView(makeActionButton("Cancel", accent = false, enabled = !busy) {
                panel.cancel()
            })
        } else {
            footer.addView(makeActionButton("Decide later", accent = false, enabled = !busy) {
                panel.cancel()
            })
        }

        root.addView(footer)

        val scroll = ScrollView(activity).apply {
            addView(root)
        }
        panel.setContentView(scroll)

        // Default D-pad focus on the most natural safe choice.
        val defaultButton = when {
            details.external.isValid &&
                (details.cause == SaveConflictCause.EXTERNAL_ONLY ||
                    details.cause == SaveConflictCause.EXTERNAL_UPDATED ||
                    details.externalIsNewer) -> externalCard.second
            details.local != null -> localCard.second
            else -> null
        }
        defaultButton?.takeIf { it.isEnabled }?.requestFocus()
    }

    private fun buildVersionCard(
        heading: String,
        badge: String?,
        badgeColor: Int,
        info: SaveVersionInfo?,
        emptyMessage: String,
        actionLabel: String,
        actionHint: String,
        actionEnabled: Boolean,
        primaryAccent: Boolean,
        onAction: () -> Unit
    ): Pair<LinearLayout, Button> {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(colorCard)
                setStroke(dp(1), colorCardBorder)
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(activity).apply {
            text = heading
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorInk)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (badge != null) {
            headerRow.addView(TextView(activity).apply {
                text = badge
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(6).toFloat()
                    setColor(badgeColor)
                }
                setPadding(dp(8), dp(2), dp(8), dp(2))
            })
        }
        card.addView(headerRow)

        if (info == null) {
            card.addView(TextView(activity).apply {
                text = emptyMessage
                textSize = 13f
                setTextColor(colorMuted)
                setPadding(0, dp(4), 0, dp(6))
            })
        } else {
            val sizeText = SaveTransferCodec.formatByteSize(info.sizeBytes)
            val timeText = formatTimestamp(info.lastModifiedMs)
            card.addView(TextView(activity).apply {
                text = "Modified: $timeText\nSize: $sizeText  •  SHA-256: ${info.shortFingerprint}"
                textSize = 12.5f
                typeface = Typeface.MONOSPACE
                setTextColor(colorInk)
                setPadding(0, dp(4), 0, dp(4))
            })
            if (info.validationError != null) {
                card.addView(TextView(activity).apply {
                    text = info.validationError
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(colorError)
                    setPadding(0, dp(2), 0, dp(6))
                })
            } else {
                card.addView(TextView(activity).apply {
                    text = actionHint
                    textSize = 12f
                    setTextColor(colorMuted)
                    setPadding(0, 0, 0, dp(6))
                })
            }
        }

        val btn = makeActionButton(actionLabel, accent = primaryAccent, enabled = actionEnabled, onClick = onAction)
        if (info == null) {
            btn.visibility = View.GONE
        }
        card.addView(btn)
        return card to btn
    }

    private fun makeActionButton(
        label: String,
        accent: Boolean,
        enabled: Boolean,
        onClick: () -> Unit
    ): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        isEnabled = enabled
        setTextColor(if (enabled) Color.WHITE else Color.rgb(190, 190, 200))
        val baseColor = when {
            !enabled -> Color.rgb(120, 122, 134)
            accent -> colorBerry
            else -> Color.rgb(66, 68, 92)
        }
        backgroundTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
            intArrayOf(colorFocus, colorFocus, baseColor)
        )
        setOnClickListener { if (!busy) onClick() }
    }

    private fun handleKeepLocal(panel: Dialog, details: SaveConflictDetails) {
        busy = true
        render(panel, details, "Copying local save to Save copies folder…")
        storage.resolveSaveConflictKeepLocal(details).thenAccept { outcome ->
            activity.runOnUiThread {
                handleOutcome(panel, details, outcome)
            }
        }
    }

    private fun handleUseExternal(panel: Dialog, details: SaveConflictDetails) {
        busy = true
        render(panel, details, "Validating and importing external save…")
        storage.resolveSaveConflictUseExternal(details).thenAccept { outcome ->
            activity.runOnUiThread {
                handleOutcome(panel, details, outcome)
            }
        }
    }

    private fun handleOutcome(panel: Dialog, previous: SaveConflictDetails, outcome: SaveResolutionOutcome) {
        if (activity.isFinishing || activity.isDestroyed || dialog !== panel) return
        busy = false
        when (outcome) {
            is SaveResolutionOutcome.Resolved -> {
                completed = true
                panel.dismiss()
                if (mode == ConflictDialogMode.PRE_LAUNCH) {
                    Toast.makeText(activity, outcome.message, Toast.LENGTH_SHORT).show()
                    onProceedToLaunch(outcome.usedExternal)
                } else {
                    Toast.makeText(activity, outcome.message, Toast.LENGTH_LONG).show()
                    onResolved(outcome.message)
                }
            }
            is SaveResolutionOutcome.RefreshedConflict -> {
                currentDetails = outcome.details
                Toast.makeText(activity, outcome.message, Toast.LENGTH_LONG).show()
                render(panel, outcome.details, outcome.message)
            }
            is SaveResolutionOutcome.Failed -> {
                Toast.makeText(activity, outcome.message, Toast.LENGTH_LONG).show()
                render(panel, previous, outcome.message)
            }
        }
    }

    private fun causeDescription(cause: SaveConflictCause): String = when (cause) {
        SaveConflictCause.EXTERNAL_ONLY ->
            "A save exists in your Save copies folder, but this device has no local save yet."
        SaveConflictCause.EXTERNAL_UPDATED ->
            "The Save copies folder was updated since your last sync (for example, from another device)."
        SaveConflictCause.BOTH_CHANGED ->
            "Both this device and your Save copies folder have changed since the last sync. Choose which save to keep."
        SaveConflictCause.FIRST_SYNC_CONFLICT ->
            "Both this device and your Save copies folder already have different saves. Choose which save to keep."
    }

    private fun formatTimestamp(ms: Long?): String {
        if (ms == null || ms <= 0L) return "Unknown time"
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))
    }
}

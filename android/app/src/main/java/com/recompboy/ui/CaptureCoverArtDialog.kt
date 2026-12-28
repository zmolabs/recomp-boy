package com.recompboy.ui

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.recompboy.R
import com.recompboy.storage.ArtworkFitMode
import com.recompboy.storage.PreparedArtwork

/**
 * Confirmation & framing preview dialog for setting a cartridge's cover art
 * from an in-game Game Boy framebuffer screenshot.
 */
class CaptureCoverArtDialog(
    private val context: Context,
    private val seedKey: String,
    private val cartTitle: String,
    private val isColor: Boolean,
    private val capturedArtwork: PreparedArtwork,
    private val initialFitMode: ArtworkFitMode = ArtworkFitMode.FIT,
    private val showDialog: (AlertDialog.Builder) -> AlertDialog,
    private val onSave: (ArtworkFitMode) -> Unit
) {
    fun open(): AlertDialog {
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val minTouchHeight = (44 * density).toInt()
        var selectedFitMode = initialFitMode

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val preview = CartPreviewView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (8 * density).toInt()
            }
        }
        preview.updatePreview(
            seedKey = seedKey,
            title = cartTitle,
            isColor = isColor,
            artwork = capturedArtwork.previewBitmap,
            artworkFitMode = selectedFitMode
        )
        container.addView(preview)

        container.addView(TextView(context).apply {
            text = context.getString(R.string.capture_cover_art_fit_section)
            textSize = 15f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(COLOR_SLATE)
            setPadding(0, pad / 2, 0, pad / 4)
        })

        val fitGroup = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL
            for (mode in ArtworkFitMode.entries) {
                addView(RadioButton(context).apply {
                    id = View.generateViewId()
                    text = if (mode == ArtworkFitMode.CROP) {
                        context.getString(R.string.compile_options_fit_crop)
                    } else {
                        context.getString(R.string.compile_options_fit_entire)
                    }
                    minHeight = minTouchHeight
                })
            }
            val initialIdx = ArtworkFitMode.entries.indexOf(initialFitMode).coerceAtLeast(0)
            (getChildAt(initialIdx) as? RadioButton)?.isChecked = true
            setOnCheckedChangeListener { group, checkedId ->
                val idx = group.indexOfChild(group.findViewById<View>(checkedId))
                val chosen = ArtworkFitMode.entries.getOrNull(idx) ?: return@setOnCheckedChangeListener
                selectedFitMode = chosen
                preview.updatePreview(
                    seedKey = seedKey,
                    title = cartTitle,
                    isColor = isColor,
                    artwork = capturedArtwork.previewBitmap,
                    artworkFitMode = selectedFitMode
                )
            }
        }
        container.addView(fitGroup)

        return showDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.capture_cover_art_title)
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.capture_cover_art_save) { _, _ ->
                    onSave(selectedFitMode)
                }
                .setNegativeButton(R.string.compile_options_cancel, null)
        )
    }

    companion object {
        private const val COLOR_SLATE = 0xFF393950.toInt()
    }
}

package com.recompboy.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.recompboy.R
import com.recompboy.storage.ArtworkChange
import com.recompboy.storage.ArtworkFitMode
import com.recompboy.storage.CartArtworkProcessor
import com.recompboy.storage.CartEntry
import com.recompboy.storage.InspectedRomInfo
import com.recompboy.storage.PreparedArtwork
import com.recompboy.storage.RomHeaderInspector
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class CompileRomOptions(
    val customTitle: String,
    val artworkChange: ArtworkChange
)

/**
 * Scrollable, D-pad-friendly dialog controller for naming a cartridge and
 * optionally importing/framing custom sticker artwork before compilation.
 */
class CompileRomOptionsController(
    private val context: Context,
    private val romInfo: InspectedRomInfo,
    private val existingCart: CartEntry?,
    private val showDialog: (AlertDialog.Builder) -> AlertDialog,
    private val onPickArtworkRequested: () -> Unit,
    private val onConfirm: (CompileRomOptions) -> Unit,
    private val onDismissed: () -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestToken = AtomicInteger(0)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "compile-artwork-loader").apply { isDaemon = true }
    }

    private var activeDialog: AlertDialog? = null
    private var previewView: CartPreviewView? = null
    private var titleInput: EditText? = null
    private var statusText: TextView? = null
    private var clearButton: Button? = null
    private var fitGroup: RadioGroup? = null

    private val hadExistingArtwork: Boolean =
        !existingCart?.artworkPath.isNullOrBlank()
    private val initialFitMode: ArtworkFitMode =
        existingCart?.artworkFitMode ?: ArtworkFitMode.CROP

    private var existingArtworkBitmap: Bitmap? = null
    private var pendingPrepared: PreparedArtwork? = null
    private var artworkCleared: Boolean = false
    private var selectedFitMode: ArtworkFitMode = initialFitMode
    private var loadingArtwork: Boolean = false
    private var updatingUi: Boolean = false
    private var dismissed: Boolean = false

    fun open(): AlertDialog {
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val minTouchHeight = (44 * density).toInt()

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
        previewView = preview
        container.addView(preview)

        val systemLabel = if (romInfo.isColor) "GBC" else "DMG"
        container.addView(TextView(context).apply {
            text = context.getString(
                R.string.compile_options_rom_summary,
                romInfo.sourceDisplayName,
                systemLabel,
                romInfo.romTitle
            )
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_HINT)
            setPadding(0, 0, 0, (6 * density).toInt())
        })

        if (existingCart != null) {
            container.addView(TextView(context).apply {
                text = context.getString(R.string.compile_options_recompile_notice)
                textSize = 12.5f
                setTextColor(COLOR_NOTICE_TEXT)
                setBackgroundColor(COLOR_NOTICE_BG)
                setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (6 * density).toInt()
                }
            })
        }

        // Cartridge name section
        container.addView(sectionHeader(context.getString(R.string.compile_options_section_name), pad))
        val initialTitle = existingCart?.title?.takeIf { it.isNotBlank() } ?: romInfo.suggestedTitle
        val nameEdit = EditText(context).apply {
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            hint = romInfo.suggestedTitle
            filters = arrayOf(InputFilter.LengthFilter(RomHeaderInspector.MAX_TITLE_LENGTH))
            setText(initialTitle)
            setSelection(text.length)
            minHeight = minTouchHeight
        }
        nameEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!updatingUi) refreshPreview()
            }
        })
        titleInput = nameEdit
        container.addView(nameEdit)

        val resetBtn = Button(context).apply {
            text = context.getString(R.string.compile_options_reset_name)
            isAllCaps = false
            textSize = 13f
            minHeight = minTouchHeight
            setOnClickListener {
                nameEdit.setText(romInfo.suggestedTitle)
                nameEdit.setSelection(nameEdit.text.length)
                refreshPreview()
            }
        }
        container.addView(
            resetBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (2 * density).toInt()
            }
        )

        // Cartridge artwork section
        container.addView(sectionHeader(context.getString(R.string.compile_options_section_artwork), pad))
        val status = TextView(context).apply {
            textSize = 12.5f
            setTextColor(COLOR_HINT)
            setPadding(0, 0, 0, (6 * density).toInt())
        }
        statusText = status
        container.addView(status)

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val chooseBtn = Button(context).apply {
            text = context.getString(R.string.compile_options_choose_artwork)
            isAllCaps = false
            textSize = 13.5f
            minHeight = minTouchHeight
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_focused),
                    intArrayOf(android.R.attr.state_pressed),
                    intArrayOf()
                ),
                intArrayOf(COLOR_ACCENT_FOCUSED, COLOR_ACCENT_FOCUSED, COLOR_SLATE)
            )
            setOnClickListener { onPickArtworkRequested() }
        }
        val clearBtn = Button(context).apply {
            text = context.getString(R.string.compile_options_clear_artwork)
            isAllCaps = false
            textSize = 13.5f
            minHeight = minTouchHeight
            setOnClickListener {
                requestToken.incrementAndGet()
                loadingArtwork = false
                pendingPrepared = null
                artworkCleared = true
                refreshUi()
            }
        }
        clearButton = clearBtn
        buttonRow.addView(
            chooseBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (6 * density).toInt()
            }
        )
        buttonRow.addView(
            clearBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        container.addView(buttonRow)

        val fitRadioGroup = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, (8 * density).toInt(), 0, 0)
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
            setOnCheckedChangeListener { group, checkedId ->
                if (updatingUi) return@setOnCheckedChangeListener
                val idx = group.indexOfChild(group.findViewById<View>(checkedId))
                val chosen = ArtworkFitMode.entries.getOrNull(idx) ?: return@setOnCheckedChangeListener
                selectedFitMode = chosen
                refreshPreview()
            }
        }
        fitGroup = fitRadioGroup
        container.addView(fitRadioGroup)

        if (hadExistingArtwork) {
            val path = existingCart!!.artworkPath
            executor.execute {
                val bmp = CartArtworkProcessor.decodeStoredArtwork(path)
                mainHandler.post {
                    if (dismissed) return@post
                    existingArtworkBitmap = bmp
                    refreshPreview()
                }
            }
        }

        refreshUi()

        val dialog = showDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.compile_options_title)
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.compile_options_confirm) { _, _ ->
                    val raw = titleInput?.text?.toString()
                    val normalizedTitle = RomHeaderInspector.normalizeCustomTitle(
                        raw,
                        romInfo.suggestedTitle
                    )
                    val artworkChange = computeArtworkChange()
                    onConfirm(CompileRomOptions(normalizedTitle, artworkChange))
                }
                .setNegativeButton(R.string.compile_options_cancel, null)
                .setOnDismissListener {
                    cleanup()
                    onDismissed()
                }
        )
        activeDialog = dialog
        return dialog
    }

    fun onArtworkUriPicked(uri: Uri) {
        if (dismissed) return
        val token = requestToken.incrementAndGet()
        loadingArtwork = true
        refreshUi()

        val resolver = context.contentResolver
        executor.execute {
            val result = CartArtworkProcessor.prepareArtwork(resolver, uri)
            mainHandler.post {
                if (dismissed || token != requestToken.get()) {
                    result.getOrNull()?.previewBitmap?.takeIf { !it.isRecycled }?.recycle()
                    return@post
                }
                loadingArtwork = false
                result.onSuccess { prepared ->
                    pendingPrepared = prepared
                    artworkCleared = false
                    refreshUi()
                }.onFailure { err ->
                    refreshUi()
                    val message = err.message?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.compile_options_artwork_error_generic)
                    Toast.makeText(
                        context,
                        context.getString(R.string.compile_options_artwork_error, message),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    fun dismiss() {
        activeDialog?.dismiss()
    }

    private fun computeArtworkChange(): ArtworkChange {
        val prepared = pendingPrepared
        return when {
            prepared != null -> ArtworkChange.Replace(prepared.pngBytes, selectedFitMode)
            artworkCleared -> ArtworkChange.Clear
            hadExistingArtwork && selectedFitMode != initialFitMode ->
                ArtworkChange.UpdateFitOnly(selectedFitMode)
            else -> ArtworkChange.Keep
        }
    }

    private fun hasActiveArtwork(): Boolean =
        pendingPrepared != null || (hadExistingArtwork && !artworkCleared)

    private fun refreshUi() {
        updatingUi = true
        val activeArtwork = hasActiveArtwork()
        statusText?.text = when {
            loadingArtwork -> context.getString(R.string.compile_options_artwork_loading)
            pendingPrepared != null -> context.getString(
                R.string.compile_options_artwork_custom,
                pendingPrepared!!.width,
                pendingPrepared!!.height
            )
            hadExistingArtwork && !artworkCleared ->
                context.getString(R.string.compile_options_artwork_kept)
            else -> context.getString(R.string.compile_options_artwork_default)
        }
        clearButton?.isEnabled = activeArtwork && !loadingArtwork
        activeDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !loadingArtwork
        fitGroup?.let { group ->
            val fitIdx = ArtworkFitMode.entries.indexOf(selectedFitMode).coerceAtLeast(0)
            (group.getChildAt(fitIdx) as? RadioButton)?.isChecked = true
            group.visibility = if (activeArtwork) View.VISIBLE else View.GONE
            for (i in 0 until group.childCount) {
                group.getChildAt(i)?.isEnabled = activeArtwork && !loadingArtwork
            }
        }
        updatingUi = false
        refreshPreview()
    }

    private fun refreshPreview() {
        val currentTitle = RomHeaderInspector.normalizeCustomTitle(
            titleInput?.text?.toString(),
            romInfo.suggestedTitle
        )
        val previewBitmap = when {
            pendingPrepared != null -> pendingPrepared!!.previewBitmap
            hadExistingArtwork && !artworkCleared -> existingArtworkBitmap
            else -> null
        }
        previewView?.updatePreview(
            seedKey = existingCart?.cartId ?: romInfo.romSha256,
            title = currentTitle,
            isColor = romInfo.isColor,
            artwork = previewBitmap,
            artworkFitMode = selectedFitMode
        )
    }

    private fun cleanup() {
        if (dismissed) return
        dismissed = true
        requestToken.incrementAndGet()
        executor.shutdownNow()
        activeDialog = null
        previewView = null
        titleInput = null
        statusText = null
        clearButton = null
        fitGroup = null
        pendingPrepared = null
        existingArtworkBitmap = null
    }

    private fun sectionHeader(title: String, pad: Int): TextView = TextView(context).apply {
        text = title
        textSize = 15f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(COLOR_SLATE)
        setPadding(0, pad, 0, pad / 4)
    }

    companion object {
        private const val COLOR_SLATE = 0xFF393950.toInt()
        private const val COLOR_ACCENT_FOCUSED = 0xFFBA2C60.toInt()
        private const val COLOR_HINT = 0xFF4B4E5C.toInt()
        private const val COLOR_NOTICE_BG = 0xFFEDE8D5.toInt()
        private const val COLOR_NOTICE_TEXT = 0xFF5A4010.toInt()
    }
}

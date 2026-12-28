package com.recompboy.ui

import android.content.Context
import android.content.DialogInterface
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
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.recompboy.R
import com.recompboy.storage.ArtworkChange
import com.recompboy.storage.ArtworkFitMode
import com.recompboy.storage.AttachedGuide
import com.recompboy.storage.CartArtworkProcessor
import com.recompboy.storage.CartEntry
import com.recompboy.storage.CartGuideLibrary
import com.recompboy.storage.CartSaveSpec
import com.recompboy.storage.CheatFileValidator
import com.recompboy.storage.CatalogEntry
import com.recompboy.storage.CheatCatalog
import com.recompboy.storage.GameDisplayOverride
import com.recompboy.storage.GameDisplaySettings
import com.recompboy.storage.GuideLibraryStore
import com.recompboy.storage.PreparedArtwork
import com.recompboy.storage.PreparedSaveImport
import com.recompboy.storage.RomHeaderInspector
import com.recompboy.storage.SafStorage
import com.recompboy.storage.SaveConflictDetails
import com.recompboy.storage.SaveReadResult
import com.recompboy.storage.SaveSyncState
import com.recompboy.storage.SaveTransferCodec
import com.recompboy.storage.ShaderPresetEntry
import com.recompboy.storage.ValidatedCheatFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class GlobalDisplayDefaults(
    val scalingMode: Int,
    val cropAnchor: Int,
    val shaderPresetKey: String
)

/** Per-game settings hub and its focused sub-dialogs. */
class GameSettingsController(
    private val context: Context,
    initialCart: CartEntry,
    private val storage: SafStorage,
    private val readGlobalDisplayDefaults: () -> GlobalDisplayDefaults,
    private val isLibrashaderLoaded: () -> Boolean,
    private val getLibrashaderStatus: () -> String,
    private val showDialog: (AlertDialog.Builder) -> AlertDialog,
    private val onPickArtworkRequested: () -> Unit,
    private val onPickCheatFileRequested: () -> Unit,
    private val onPickSaveImportRequested: () -> Unit,
    private val onCreateSaveExportRequested: (suggestedFileName: String) -> Unit,
    private val onStartFresh: (CartEntry) -> Unit,
    private val onCartUpdated: (CartEntry) -> Unit,
    private val onResolveSaveConflict: ((SaveConflictDetails, onDone: () -> Unit) -> Unit)? = null,
    private val onPickGuideFileRequested: () -> Unit = {},
    private val onPickMapProfile: ((Array<String>) -> Unit)? = null,
    private val onDismissed: () -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "game-settings-io").apply { isDaemon = true }
    }
    private val hubPreviewToken = AtomicInteger(0)
    private val hubStatusToken = AtomicInteger(0)
    private val artworkOpenToken = AtomicInteger(0)
    private val artworkLoadToken = AtomicInteger(0)
    private val cheatToken = AtomicInteger(0)
    private val saveToken = AtomicInteger(0)
    private val guideToken = AtomicInteger(0)

    private var cart: CartEntry = initialCart
    private var dismissed: Boolean = false
    private var hubDialog: AlertDialog? = null
    private var activeSubDialog: AlertDialog? = null
    private val childDialogs = mutableSetOf<AlertDialog>()

    // Hub view references
    private var hubPreviewView: CartPreviewView? = null
    private var hubMetaText: TextView? = null
    private var hubDisplaySummary: TextView? = null
    private var hubArtworkSummary: TextView? = null
    private var hubCheatsSummary: TextView? = null
    private var hubSavesSummary: TextView? = null
    private var hubGuidesSummary: TextView? = null
    private var cachedCheats: ValidatedCheatFile? = null
    private var cachedSaveSpec: CartSaveSpec? = null
    private var cachedSaveRead: SaveReadResult? = null
    private var cachedSaveConflict: SaveConflictDetails? = null
    private var cachedGuides: CartGuideLibrary = CartGuideLibrary()

    // Artwork sub-dialog state
    private var artworkDialog: AlertDialog? = null
    private var artworkPreviewView: CartPreviewView? = null
    private var artworkTitleInput: EditText? = null
    private var artworkStatusText: TextView? = null
    private var artworkClearButton: Button? = null
    private var artworkFitGroup: RadioGroup? = null
    private var artworkExistingBitmap: Bitmap? = null
    private var artworkPendingPrepared: PreparedArtwork? = null
    private var artworkHadExisting: Boolean = false
    private var artworkInitialFitMode: ArtworkFitMode = ArtworkFitMode.CROP
    private var artworkCleared: Boolean = false
    private var artworkSelectedFitMode: ArtworkFitMode = ArtworkFitMode.CROP
    private var artworkLoading: Boolean = false
    private var artworkUpdatingUi: Boolean = false

    // Cheats sub-dialog view references
    private var cheatsDialog: AlertDialog? = null
    private var cheatsSummaryText: TextView? = null
    private var cheatsPreviewText: TextView? = null
    private var cheatsRemoveButton: Button? = null

    // Saves sub-dialog view references
    private var savesDialog: AlertDialog? = null
    private var savesSpecText: TextView? = null
    private var savesStatusText: TextView? = null
    private var savesConflictText: TextView? = null
    private var savesResolveConflictButton: Button? = null
    private var savesExportButton: Button? = null
    private var savesImportButton: Button? = null

    // Guides sub-dialog view references
    private var guidesDialog: AlertDialog? = null
    private var guidesSummaryText: TextView? = null
    private var guidesListContainer: LinearLayout? = null

    private val isColor: Boolean get() = (cart.cgbFlag and 0x80) != 0

    fun open(): AlertDialog {
        val menu = PanelMenu(context)
        val size = (72 * context.resources.displayMetrics.density).toInt()
        menu.header(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            hubPreviewView = CartPreviewView(context).also { addView(it, size, size) }
            hubMetaText = TextView(context).apply {
                textSize = 13f
                typeface = Typeface.MONOSPACE
                setTextColor(COLOR_HINT)
                setPadding(size / 6, 0, 0, 0)
            }.also { addView(it) }
        })

        fun row(icon: Int, label: Int, open: () -> Unit) = menu.action(
            icon, context.getString(label), summary = context.getString(R.string.game_settings_loading), onClick = open
        ).detail

        hubDisplaySummary = row(R.drawable.ic_display, R.string.game_settings_row_display, ::openDisplayDialog)
        hubArtworkSummary = row(R.drawable.ic_cover, R.string.game_settings_row_artwork, ::openArtworkDialog)
        hubCheatsSummary = row(R.drawable.ic_cheats, R.string.game_settings_row_cheats, ::openCheatsDialog)
        hubSavesSummary = row(R.drawable.ic_save, R.string.game_settings_row_saves, ::openSavesDialog)
        hubGuidesSummary = row(R.drawable.ic_guide, R.string.game_settings_row_guides, ::openGuidesDialog)
        onPickMapProfile?.let { pick ->
            menu.action(R.drawable.ic_map, "Map profile", summary = "Automatic for supported ROMs. Import custom JSON.") {
                attachBackBListener(showChildDialog(mapProfilePrompt(context, pick)))
            }
        }
        if (storage.autoResumeEnabled) {
            menu.action(R.drawable.ic_refresh, "Start fresh",
                summary = "Skip auto resume once and keep your battery save.") {
                dismiss()
                onStartFresh(cart)
            }
        }

        refreshHubSyncSummaries()
        refreshHubPreview()
        refreshHubAsyncSummaries()

        val dialog = showDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_title)
                .setView(menu)
                .setPositiveButton(R.string.game_settings_done, null)
                .setOnDismissListener {
                    cleanup()
                    onDismissed()
                }
        )
        attachBackBListener(dialog)
        hubDialog = dialog
        return dialog
    }

    fun onArtworkUriPicked(uri: Uri) {
        if (dismissed || artworkDialog?.isShowing != true) return
        val token = artworkLoadToken.incrementAndGet()
        artworkLoading = true
        refreshArtworkUi()

        val resolver = context.contentResolver
        executor.execute {
            val result = CartArtworkProcessor.prepareArtwork(resolver, uri)
            mainHandler.post {
                if (dismissed || token != artworkLoadToken.get() || artworkDialog?.isShowing != true) {
                    result.getOrNull()?.previewBitmap?.takeIf { !it.isRecycled }?.recycle()
                    return@post
                }
                artworkLoading = false
                result.onSuccess { prepared ->
                    artworkPendingPrepared = prepared
                    artworkCleared = false
                    refreshArtworkUi()
                }.onFailure { err ->
                    refreshArtworkUi()
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.compile_options_artwork_error_generic)
                    toast(context.getString(R.string.compile_options_artwork_error, msg), long = true)
                }
            }
        }
    }

    fun onCheatUriPicked(uri: Uri, displayName: String?) {
        if (dismissed) return
        val name = displayName?.takeIf { it.isNotBlank() } ?: "cheats.cht"
        val token = cheatToken.incrementAndGet()
        val cartId = cart.cartId
        executor.execute {
            val previewResult = storage.previewCheatFile(uri, name)
            val existingCheats = if (previewResult.isSuccess) storage.inspectCartCheats(cartId) else null
            mainHandler.post {
                if (dismissed || token != cheatToken.get()) return@post
                previewResult.onFailure { err ->
                    toast(err.message ?: "Invalid cheat file.", long = true)
                }.onSuccess { validated ->
                    if (existingCheats != null && existingCheats.totalCount > 0) {
                        val confirm = showChildDialog(
                            AlertDialog.Builder(context)
                                .setTitle(R.string.game_settings_cheats_replace_title)
                                .setMessage(
                                    context.getString(
                                        R.string.game_settings_cheats_replace_message,
                                        validated.totalCount,
                                        name
                                    )
                                )
                                .setPositiveButton(R.string.game_settings_cheats_replace_confirm) { _, _ ->
                                    commitCheatWrite(validated)
                                }
                                .setNegativeButton(R.string.game_settings_cancel, null)
                        )
                        attachBackBListener(confirm)
                    } else {
                        commitCheatWrite(validated)
                    }
                }
            }
        }
    }

    fun onSaveImportUriPicked(uri: Uri, displayName: String?) {
        if (dismissed) return
        val name = displayName?.takeIf { it.isNotBlank() } ?: "save.srm"
        val token = saveToken.incrementAndGet()
        val entry = cart
        executor.execute {
            val preparedResult = storage.prepareCartSaveImport(entry, uri, name)
            val existingRead = if (preparedResult.isSuccess) storage.readCartSaveForExport(entry) else null
            mainHandler.post {
                if (dismissed || token != saveToken.get()) return@post
                preparedResult.onFailure { err ->
                    toast(err.message ?: "Invalid save file.", long = true)
                }.onSuccess { prepared ->
                    val sizeLabel = SaveTransferCodec.formatByteSize(prepared.sramBytes.size)
                    if (existingRead is SaveReadResult.Loaded) {
                        val message = if (prepared.trimmedRtcTrailerBytes > 0) {
                            context.getString(
                                R.string.game_settings_saves_replace_message_rtc,
                                entry.title,
                                sizeLabel,
                                prepared.trimmedRtcTrailerBytes
                            )
                        } else {
                            context.getString(
                                R.string.game_settings_saves_replace_message,
                                entry.title,
                                sizeLabel
                            )
                        }
                        val confirm = showChildDialog(
                            AlertDialog.Builder(context)
                                .setTitle(R.string.game_settings_saves_replace_title)
                                .setMessage(message)
                                .setPositiveButton(R.string.game_settings_saves_replace_confirm) { _, _ ->
                                    commitSaveImport(entry, prepared)
                                }
                                .setNegativeButton(R.string.game_settings_cancel, null)
                        )
                        attachBackBListener(confirm)
                    } else {
                        commitSaveImport(entry, prepared)
                    }
                }
            }
        }
    }

    fun onSaveExportUriPicked(uri: Uri, displayName: String?) {
        if (dismissed) return
        val entry = cart
        executor.execute {
            val result = storage.exportCartSaveToUri(entry, uri)
            mainHandler.post {
                if (dismissed) return@post
                result.onSuccess { byteCount ->
                    toast(
                        context.getString(
                            R.string.game_settings_saves_exported_toast,
                            SaveTransferCodec.formatByteSize(byteCount)
                        )
                    )
                }.onFailure { err ->
                    toast(err.message ?: "Could not export save.", long = true)
                }
            }
        }
    }

    fun onMapProfilePicked(uri: Uri) {
        if (dismissed || onPickMapProfile == null) return
        val progress = showChildDialog(
            AlertDialog.Builder(context).setMessage("Importing map profile…").setCancelable(false)
        )
        importMapProfile(storage, cart.romSha256, uri, executor, progress)
    }

    fun onGuideUriPicked(uri: Uri, displayName: String?) {
        if (dismissed) return
        val name = displayName?.takeIf { it.isNotBlank() } ?: "guide.txt"
        val token = guideToken.incrementAndGet()
        val cartId = cart.cartId
        val progress = showChildDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_guides_importing_title)
                .setMessage(context.getString(R.string.game_settings_guides_importing_message, name))
                .setCancelable(false)
        )
        executor.execute {
            val result = storage.attachGuideFromUri(cartId, uri, name)
            val refreshed = if (result.isSuccess) storage.loadCartGuideLibrary(cartId) else null
            mainHandler.post {
                if (progress.isShowing) progress.dismiss()
                if (dismissed || token != guideToken.get()) return@post
                result.onSuccess { attached ->
                    if (refreshed != null) {
                        cachedGuides = refreshed
                        hubGuidesSummary?.text = GuideLibraryStore.formatHubSummary(refreshed)
                        refreshGuidesSubDialogViews()
                    }
                    toast(context.getString(R.string.game_settings_guides_attached_toast, attached.title))
                }.onFailure { err ->
                    toast(err.message ?: context.getString(R.string.game_settings_guides_import_failed), long = true)
                }
            }
        }
    }

    fun dismiss() {
        childDialogs.toList().forEach { it.dismiss() }
        childDialogs.clear()
        activeSubDialog?.dismiss()
        hubDialog?.dismiss()
    }

    // ---- Hub helpers ----

    private fun refreshHubSyncSummaries() {
        val systemLabel = if (isColor) "GBC" else "DMG"
        hubMetaText?.text = context.getString(
            R.string.game_settings_meta_format,
            systemLabel,
            cart.romTitle.ifBlank { cart.title }
        )

        val globals = readGlobalDisplayDefaults()
        val presets = storage.listShaderPresets()
        hubDisplaySummary?.text = GameDisplaySettings.formatSummary(
            cartOverride = cart.displayOverride,
            globalScalingMode = globals.scalingMode,
            globalCropAnchor = globals.cropAnchor,
            globalShaderKeyOrPath = globals.shaderPresetKey,
            isColor = isColor,
            availablePresets = presets,
            librashaderLoaded = isLibrashaderLoaded()
        )

        hubArtworkSummary?.text = when {
            cart.artworkPath.isBlank() -> context.getString(R.string.game_settings_artwork_summary_default)
            cart.artworkFitMode == ArtworkFitMode.FIT -> context.getString(R.string.game_settings_artwork_summary_fit)
            else -> context.getString(R.string.game_settings_artwork_summary_crop)
        }
    }

    private fun refreshHubPreview() {
        val token = hubPreviewToken.incrementAndGet()
        val snapshot = cart
        if (snapshot.artworkPath.isBlank()) {
            hubPreviewView?.updatePreview(
                seedKey = snapshot.cartId,
                title = snapshot.title,
                isColor = isColor,
                artwork = null,
                artworkFitMode = snapshot.artworkFitMode
            )
            return
        }
        executor.execute {
            val bmp = CartArtworkProcessor.decodeStoredArtwork(snapshot.artworkPath)
            mainHandler.post {
                if (dismissed || token != hubPreviewToken.get()) return@post
                hubPreviewView?.updatePreview(
                    seedKey = snapshot.cartId,
                    title = snapshot.title,
                    isColor = isColor,
                    artwork = bmp,
                    artworkFitMode = snapshot.artworkFitMode
                )
            }
        }
    }

    private fun refreshHubAsyncSummaries() {
        val token = hubStatusToken.incrementAndGet()
        val snapshot = cart
        hubCheatsSummary?.text = context.getString(R.string.game_settings_loading)
        hubSavesSummary?.text = context.getString(R.string.game_settings_loading)
        hubGuidesSummary?.text = context.getString(R.string.game_settings_loading)
        executor.execute {
            val cheats = storage.inspectCartCheats(snapshot.cartId)
            val spec = storage.inspectCartSaveSpec(snapshot)
            val saveRead = if (spec.supportsBatterySave) storage.readCartSaveForExport(snapshot) else null
            val saveConflict = if (spec.supportsBatterySave && storage.copyTarget != null) {
                (storage.inspectSaveSync(snapshot.cartId) as? SaveSyncState.Conflict)?.details
            } else {
                null
            }
            val guides = storage.loadCartGuideLibrary(snapshot.cartId)
            mainHandler.post {
                if (dismissed || token != hubStatusToken.get()) return@post
                cachedCheats = cheats
                cachedSaveSpec = spec
                cachedSaveRead = saveRead
                cachedSaveConflict = saveConflict
                cachedGuides = guides
                hubCheatsSummary?.text = CheatFileValidator.formatSummary(cheats)
                hubSavesSummary?.text = formatHubSaveSummary(spec, saveRead, saveConflict)
                hubGuidesSummary?.text = GuideLibraryStore.formatHubSummary(guides)
                refreshCheatsSubDialogViews()
                refreshSavesSubDialogViews()
                refreshGuidesSubDialogViews()
            }
        }
    }

    private fun formatHubSaveSummary(
        spec: CartSaveSpec,
        read: SaveReadResult?,
        conflict: SaveConflictDetails? = null
    ): String {
        if (!spec.supportsBatterySave) return context.getString(R.string.game_settings_saves_summary_none)
        val base = when (read) {
            is SaveReadResult.Loaded -> context.getString(
                R.string.game_settings_saves_summary_present,
                SaveTransferCodec.formatByteSize(read.bytes.size)
            )
            is SaveReadResult.Failed -> context.getString(R.string.game_settings_saves_summary_unavailable)
            is SaveReadResult.Missing, null -> {
                val expected = spec.expectedSramBytes
                if (expected != null && expected > 0) {
                    context.getString(
                        R.string.game_settings_saves_summary_missing,
                        SaveTransferCodec.formatByteSize(expected)
                    )
                } else {
                    context.getString(R.string.game_settings_saves_summary_missing_unknown)
                }
            }
        }
        return if (conflict != null) "$base • Conflict" else base
    }

    // ---- Sub-dialog 1: Display ----

    private fun openDisplayDialog() {
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val presets: List<ShaderPresetEntry> = storage.listShaderPresets()
        val globals = readGlobalDisplayDefaults()
        val loaded = isLibrashaderLoaded()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val globalSummaryText = TextView(context).apply {
            val summary = GameDisplaySettings.formatSummary(
                cartOverride = null,
                globalScalingMode = globals.scalingMode,
                globalCropAnchor = globals.cropAnchor,
                globalShaderKeyOrPath = globals.shaderPresetKey,
                isColor = isColor,
                availablePresets = presets,
                librashaderLoaded = loaded
            ).removePrefix("Global • ")
            text = context.getString(R.string.game_settings_display_global_summary, summary)
            textSize = 13f
            setTextColor(COLOR_HINT)
            setBackgroundColor(COLOR_NOTICE_BG)
            setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
        }

        val customContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun persistOverride(mode: Int, anchor: Int, shaderPath: String) {
            val key = presets.firstOrNull { it.path == shaderPath }?.key ?: ""
            val updated = runCatching {
                storage.updateCartDisplayOverride(
                    cart.cartId,
                    GameDisplayOverride(
                        scalingMode = GameDisplaySettings.sanitizeScalingMode(mode),
                        cropAnchor = GameDisplaySettings.sanitizeCropAnchor(anchor),
                        shaderPresetKey = key
                    )
                )
            }.onFailure { err ->
                toast(err.message ?: "Failed to save display settings.", long = true)
            }.getOrNull()
            if (updated != null) {
                cart = updated
                refreshHubSyncSummaries()
                onCartUpdated(updated)
            }
        }

        val seeded = GameDisplaySettings.resolveEffective(
            cartOverride = cart.displayOverride,
            globalScalingMode = globals.scalingMode,
            globalCropAnchor = globals.cropAnchor,
            globalShaderKeyOrPath = globals.shaderPresetKey,
            isColor = isColor,
            availablePresets = presets,
            librashaderLoaded = loaded
        )

        val builder = DisplaySettingsViewBuilder(
            context = context,
            isColor = isColor,
            availablePresets = presets,
            librashaderLoaded = loaded,
            librashaderStatus = getLibrashaderStatus(),
            initialScalingMode = seeded.scalingMode,
            initialCropAnchor = seeded.cropAnchor,
            initialShaderPresetPath = seeded.shaderPresetPath,
            onChanged = { mode, anchor, shaderPath ->
                persistOverride(mode, anchor, shaderPath)
            }
        )
        customContainer.addView(builder.buildView())

        val isCustom = cart.displayOverride != null
        globalSummaryText.visibility = if (isCustom) View.GONE else View.VISIBLE
        customContainer.visibility = if (isCustom) View.VISIBLE else View.GONE

        val modeGroup = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL
            val globalBtn = RadioButton(context).apply {
                id = View.generateViewId()
                text = context.getString(R.string.game_settings_display_use_global)
                minHeight = (48 * density).toInt()
                isChecked = !isCustom
            }
            val customBtn = RadioButton(context).apply {
                id = View.generateViewId()
                text = context.getString(R.string.game_settings_display_use_custom)
                minHeight = (48 * density).toInt()
                isChecked = isCustom
            }
            addView(globalBtn)
            addView(customBtn)
            setOnCheckedChangeListener { _, checkedId ->
                if (checkedId == globalBtn.id) {
                    globalSummaryText.visibility = View.VISIBLE
                    customContainer.visibility = View.GONE
                    val updated = runCatching {
                        storage.updateCartDisplayOverride(cart.cartId, null)
                    }.onFailure { err ->
                        toast(err.message ?: "Failed to clear display override.", long = true)
                    }.getOrNull()
                    if (updated != null) {
                        cart = updated
                        refreshHubSyncSummaries()
                        onCartUpdated(updated)
                    }
                } else {
                    globalSummaryText.visibility = View.GONE
                    customContainer.visibility = View.VISIBLE
                    val current = GameDisplaySettings.resolveEffective(
                        cartOverride = cart.displayOverride,
                        globalScalingMode = globals.scalingMode,
                        globalCropAnchor = globals.cropAnchor,
                        globalShaderKeyOrPath = globals.shaderPresetKey,
                        isColor = isColor,
                        availablePresets = presets,
                        librashaderLoaded = loaded
                    )
                    builder.updateSelection(current.scalingMode, current.cropAnchor, current.shaderPresetPath)
                    persistOverride(current.scalingMode, current.cropAnchor, current.shaderPresetPath)
                }
            }
        }

        container.addView(modeGroup)
        container.addView(globalSummaryText)
        container.addView(customContainer)

        val dialog = showChildDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_display_title)
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.game_settings_done, null)
        ) {
            if (activeSubDialog === it) activeSubDialog = null
        }
        attachBackBListener(dialog)
        activeSubDialog = dialog
    }

    // ---- Sub-dialog 2: Artwork & name ----

    private fun openArtworkDialog() {
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val minTouchHeight = (48 * density).toInt()

        artworkHadExisting = cart.artworkPath.isNotBlank()
        artworkInitialFitMode = cart.artworkFitMode
        artworkSelectedFitMode = artworkInitialFitMode
        artworkPendingPrepared = null
        artworkExistingBitmap = null
        artworkCleared = false
        artworkLoading = false
        artworkUpdatingUi = false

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
        artworkPreviewView = preview
        container.addView(preview)

        container.addView(sectionHeader(context.getString(R.string.compile_options_section_name), pad))
        val nameEdit = EditText(context).apply {
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            hint = cart.romTitle
            filters = arrayOf(InputFilter.LengthFilter(RomHeaderInspector.MAX_TITLE_LENGTH))
            setText(cart.title)
            setSelection(text.length)
            minHeight = minTouchHeight
        }
        nameEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!artworkUpdatingUi) refreshArtworkPreview()
            }
        })
        artworkTitleInput = nameEdit
        container.addView(nameEdit)

        val resetBtn = Button(context).apply {
            text = context.getString(R.string.compile_options_reset_name)
            isAllCaps = false
            textSize = 13f
            minHeight = minTouchHeight
            setOnClickListener {
                nameEdit.setText(cart.romTitle)
                nameEdit.setSelection(nameEdit.text.length)
                refreshArtworkPreview()
            }
        }
        container.addView(
            resetBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (2 * density).toInt() }
        )

        container.addView(sectionHeader(context.getString(R.string.compile_options_section_artwork), pad))
        val status = TextView(context).apply {
            textSize = 12.5f
            setTextColor(COLOR_HINT)
            setPadding(0, 0, 0, (6 * density).toInt())
        }
        artworkStatusText = status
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
            backgroundTintList = rowTintList()
            setOnClickListener { onPickArtworkRequested() }
        }
        val clearBtn = Button(context).apply {
            text = context.getString(R.string.compile_options_clear_artwork)
            isAllCaps = false
            textSize = 13.5f
            minHeight = minTouchHeight
            setOnClickListener {
                artworkLoadToken.incrementAndGet()
                artworkLoading = false
                artworkPendingPrepared = null
                artworkCleared = true
                refreshArtworkUi()
            }
        }
        artworkClearButton = clearBtn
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
                if (artworkUpdatingUi) return@setOnCheckedChangeListener
                val idx = group.indexOfChild(group.findViewById<View>(checkedId))
                val chosen = ArtworkFitMode.entries.getOrNull(idx) ?: return@setOnCheckedChangeListener
                artworkSelectedFitMode = chosen
                refreshArtworkPreview()
            }
        }
        artworkFitGroup = fitRadioGroup
        container.addView(fitRadioGroup)

        val openToken = artworkOpenToken.incrementAndGet()
        if (artworkHadExisting) {
            val path = cart.artworkPath
            executor.execute {
                val bmp = CartArtworkProcessor.decodeStoredArtwork(path)
                mainHandler.post {
                    if (dismissed || openToken != artworkOpenToken.get() || artworkDialog?.isShowing != true) return@post
                    artworkExistingBitmap = bmp
                    refreshArtworkPreview()
                }
            }
        }

        val dialog = showChildDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_row_artwork)
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.game_settings_save) { _, _ ->
                    val normalizedTitle = RomHeaderInspector.normalizeCustomTitle(
                        artworkTitleInput?.text?.toString(),
                        cart.romTitle
                    )
                    val change = computeArtworkChange()
                    val updated = runCatching {
                        storage.updateCartCustomization(cart.cartId, normalizedTitle, change)
                    }.onFailure { err ->
                        toast(err.message ?: "Failed to save artwork settings.", long = true)
                    }.getOrNull()
                    if (updated != null) {
                        cart = updated
                        refreshHubSyncSummaries()
                        refreshHubPreview()
                        onCartUpdated(updated)
                    }
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        ) {
            artworkOpenToken.incrementAndGet()
            artworkLoadToken.incrementAndGet()
            artworkDialog = null
            artworkPreviewView = null
            artworkTitleInput = null
            artworkStatusText = null
            artworkClearButton = null
            artworkFitGroup = null
            artworkPendingPrepared = null
            artworkExistingBitmap = null
            if (activeSubDialog === it) activeSubDialog = null
        }
        attachBackBListener(dialog)
        artworkDialog = dialog
        activeSubDialog = dialog
        refreshArtworkUi()
    }

    private fun computeArtworkChange(): ArtworkChange {
        val prepared = artworkPendingPrepared
        return when {
            prepared != null -> ArtworkChange.Replace(prepared.pngBytes, artworkSelectedFitMode)
            artworkCleared -> ArtworkChange.Clear
            artworkHadExisting && artworkSelectedFitMode != artworkInitialFitMode ->
                ArtworkChange.UpdateFitOnly(artworkSelectedFitMode)
            else -> ArtworkChange.Keep
        }
    }

    private fun refreshArtworkUi() {
        artworkUpdatingUi = true
        val activeArtwork = artworkPendingPrepared != null || (artworkHadExisting && !artworkCleared)
        artworkStatusText?.text = when {
            artworkLoading -> context.getString(R.string.compile_options_artwork_loading)
            artworkPendingPrepared != null -> context.getString(
                R.string.compile_options_artwork_custom,
                artworkPendingPrepared!!.width,
                artworkPendingPrepared!!.height
            )
            artworkHadExisting && !artworkCleared -> context.getString(R.string.compile_options_artwork_kept)
            else -> context.getString(R.string.compile_options_artwork_default)
        }
        setButtonEnabled(artworkClearButton, activeArtwork && !artworkLoading)
        artworkDialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !artworkLoading
        artworkFitGroup?.let { group ->
            val fitIdx = ArtworkFitMode.entries.indexOf(artworkSelectedFitMode).coerceAtLeast(0)
            (group.getChildAt(fitIdx) as? RadioButton)?.isChecked = true
            group.visibility = if (activeArtwork) View.VISIBLE else View.GONE
            for (i in 0 until group.childCount) {
                group.getChildAt(i)?.isEnabled = activeArtwork && !artworkLoading
            }
        }
        artworkUpdatingUi = false
        refreshArtworkPreview()
    }

    private fun refreshArtworkPreview() {
        val currentTitle = RomHeaderInspector.normalizeCustomTitle(
            artworkTitleInput?.text?.toString(),
            cart.romTitle
        )
        val previewBitmap = when {
            artworkPendingPrepared != null -> artworkPendingPrepared!!.previewBitmap
            artworkHadExisting && !artworkCleared -> artworkExistingBitmap
            else -> null
        }
        artworkPreviewView?.updatePreview(
            seedKey = cart.cartId,
            title = currentTitle,
            isColor = isColor,
            artwork = previewBitmap,
            artworkFitMode = artworkSelectedFitMode
        )
    }

    // ---- Sub-dialog 3: Cheats (.cht) ----

    private fun openCheatsDialog() {
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val minTouchHeight = (48 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val summary = TextView(context).apply {
            textSize = 14f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(COLOR_SLATE)
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        cheatsSummaryText = summary
        container.addView(summary)

        val preview = TextView(context).apply {
            textSize = 12.5f
            setTextColor(COLOR_HINT)
            setBackgroundColor(COLOR_PANEL_BG)
            setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (10 * density).toInt()
            }
        }
        cheatsPreviewText = preview
        container.addView(preview)

        val importBtn = Button(context).apply {
            text = context.getString(R.string.game_settings_cheats_import)
            isAllCaps = false
            minHeight = minTouchHeight
            setTextColor(Color.WHITE)
            backgroundTintList = rowTintList()
            setOnClickListener { startCheatImportFlow() }
        }
        val removeBtn = Button(context).apply {
            text = context.getString(R.string.game_settings_cheats_remove)
            isAllCaps = false
            minHeight = minTouchHeight
            setOnClickListener { confirmRemoveCheats() }
        }
        cheatsRemoveButton = removeBtn
        container.addView(Button(context).apply {
            text = "Find cheats"
            isAllCaps = false
            minHeight = minTouchHeight
            setOnClickListener { findCheats() }
        })
        container.addView(importBtn)
        container.addView(
            removeBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * density).toInt() }
        )

        val dialog = showChildDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_cheats_title)
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.game_settings_done, null)
        ) {
            cheatsDialog = null
            cheatsSummaryText = null
            cheatsPreviewText = null
            cheatsRemoveButton = null
            if (activeSubDialog === it) activeSubDialog = null
        }
        attachBackBListener(dialog)
        cheatsDialog = dialog
        activeSubDialog = dialog
        refreshCheatsSubDialogViews()
        refreshHubAsyncSummaries()
    }

    private fun refreshCheatsSubDialogViews() {
        val cheats = cachedCheats
        val source = if (cheats != null) storage.cheatSource(cart.cartId) ?: "Local .cht file" else null
        cheatsSummaryText?.text = listOfNotNull(CheatFileValidator.formatSummary(cheats), source).joinToString("\n")
        if (cheats == null || cheats.totalCount == 0) {
            cheatsPreviewText?.text = context.getString(R.string.game_settings_cheats_empty_preview)
            setButtonEnabled(cheatsRemoveButton, false)
        } else {
            val tag = context.getString(R.string.game_settings_cheats_rom_patch_tag)
            cheatsPreviewText?.text = cheats.entries.joinToString("\n") { entry ->
                val prefix = if (entry.hasGameGenie) "$tag " else ""
                "• $prefix${entry.description}"
            }
            setButtonEnabled(cheatsRemoveButton, true)
        }
    }

    fun findCheats() {
        val snapshot = cart
        val token = cheatToken.incrementAndGet()
        executor.execute {
            val result = runCatching {
                val catalog = storage.cheatCatalog
                val ranked = catalog.match(snapshot.originalRomName, snapshot.catalogFlag).suggestions
                (ranked + catalog.available).distinctBy { it.path }
            }
            mainHandler.post {
                if (dismissed || token != cheatToken.get()) return@post
                result.onSuccess {
                    if (it.isEmpty()) {
                        toast("Add a collection in Library → Cheat database, or import a .cht file here.", long = true)
                    } else showCatalog(it)
                }.onFailure {
                    toast("Offline cheat catalog unavailable. You can still import a .cht file.", long = true)
                }
            }
        }
    }

    private fun showCatalog(entries: List<CatalogEntry>) {
        val search = EditText(context).apply {
            hint = "Search game, region or code type"
            isSingleLine = true
        }
        val adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_list_item_1) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = super.getView(position, convertView, parent) as TextView
                row.isSingleLine = false
                row.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                val pad = (10 * context.resources.displayMetrics.density).toInt()
                row.setPadding(pad, pad, pad, pad)
                return row
            }
        }
        val list = ListView(context).apply { this.adapter = adapter }
        val empty = TextView(context).apply {
            text = "No matching cheats. Try fewer words."
            gravity = Gravity.CENTER
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(search)
            addView(empty)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                (320 * resources.displayMetrics.density).toInt()))
        }
        list.emptyView = empty
        var visible = entries
        fun filter(query: String) {
            val words = CheatCatalog.words(query)
            visible = if (words.isEmpty()) entries else entries.filter { it.matches(words) }
            adapter.setNotifyOnChange(false)
            adapter.clear()
            adapter.addAll(visible.map { it.label })
            adapter.notifyDataSetChanged()
            list.setSelection(0)
        }
        filter("")
        search.doAfterTextChanged { filter(it.toString()) }
        val picker = showChildDialog(AlertDialog.Builder(context)
            .setTitle("Find cheats")
            .setView(box)
            .setNegativeButton("Cancel", null))
        attachBackBListener(picker)
        list.requestFocus()
        list.setOnItemClickListener { _, _, position, _ ->
            val source = visible[position]
            picker.dismiss()
            val token = cheatToken.incrementAndGet()
            executor.execute {
                val result = runCatching { storage.cheatCatalog.load(source) }
                mainHandler.post {
                    if (dismissed || token != cheatToken.get()) return@post
                    result.onFailure { toast("Could not validate this file.", long = true) }
                        .onSuccess { cheats ->
                            val confirm = showChildDialog(AlertDialog.Builder(context)
                                .setTitle(source.label)
                                .setMessage(CheatFileValidator.formatSummary(cheats) +
                                    "\n\nAll codes start off. Enable them from the pause menu.")
                                .setPositiveButton("Assign") { _, _ -> commitCheatWrite(cheats, source) }
                                .setNegativeButton("Cancel", null))
                            attachBackBListener(confirm)
                        }
                }
            }
        }
    }

    private fun startCheatImportFlow() {
        val token = cheatToken.incrementAndGet()
        executor.execute {
            val safFiles = storage.listSafCheatFiles()
            mainHandler.post {
                if (dismissed || token != cheatToken.get()) return@post
                if (safFiles.isEmpty()) {
                    onPickCheatFileRequested()
                    return@post
                }
                val labels = Array(safFiles.size + 1) { idx ->
                    if (idx < safFiles.size) safFiles[idx].name
                    else context.getString(R.string.game_settings_cheats_browse_device)
                }
                val picker = showChildDialog(
                    AlertDialog.Builder(context)
                        .setTitle(R.string.game_settings_cheats_pick_title)
                        .setItems(labels) { _, which ->
                            if (which < safFiles.size) {
                                val chosen = safFiles[which]
                                onCheatUriPicked(chosen.uri, chosen.name)
                            } else {
                                onPickCheatFileRequested()
                            }
                        }
                        .setNegativeButton(R.string.game_settings_cancel, null)
                )
                attachBackBListener(picker)
            }
        }
    }

    private fun commitCheatWrite(validated: ValidatedCheatFile, source: CatalogEntry? = null) {
        val cartId = cart.cartId
        executor.execute {
            val result = runCatching { storage.writeValidatedCheatsForCart(cartId, validated, source).getOrThrow() }
            mainHandler.post {
                if (dismissed) return@post
                result.onSuccess {
                    cachedCheats = validated
                    hubCheatsSummary?.text = CheatFileValidator.formatSummary(validated)
                    refreshCheatsSubDialogViews()
                    toast(context.getString(R.string.game_settings_cheats_imported_toast, validated.totalCount))
                }.onFailure { err ->
                    toast(err.message ?: "Failed to save cheats.", long = true)
                }
            }
        }
    }

    private fun confirmRemoveCheats() {
        val confirm = showChildDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_cheats_remove_title)
                .setMessage(context.getString(R.string.game_settings_cheats_remove_message, cart.title))
                .setPositiveButton(R.string.game_settings_cheats_remove_confirm) { _, _ ->
                    val cartId = cart.cartId
                    executor.execute {
                        val result = storage.removeCheatsForCart(cartId)
                        mainHandler.post {
                            if (dismissed) return@post
                            result.onSuccess {
                                cachedCheats = null
                                hubCheatsSummary?.text = CheatFileValidator.formatSummary(null)
                                refreshCheatsSubDialogViews()
                                toast(context.getString(R.string.game_settings_cheats_removed_toast))
                            }.onFailure { err ->
                                toast(err.message ?: "Failed to remove cheats.", long = true)
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        )
        attachBackBListener(confirm)
    }

    // ---- Sub-dialog 4: Save data (.srm / .sav) ----

    private fun openSavesDialog() {
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val minTouchHeight = (48 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val specText = TextView(context).apply {
            textSize = 13.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(COLOR_SLATE)
            setPadding(0, 0, 0, (6 * density).toInt())
        }
        savesSpecText = specText
        container.addView(specText)

        val statusText = TextView(context).apply {
            textSize = 12.5f
            setTextColor(COLOR_HINT)
            setBackgroundColor(COLOR_PANEL_BG)
            setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (10 * density).toInt()
            }
        }
        savesStatusText = statusText
        container.addView(statusText)

        val conflictText = TextView(context).apply {
            text = context.getString(R.string.game_settings_saves_conflict_status)
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(COLOR_ACCENT_FOCUSED)
            setPadding(0, 0, 0, (6 * density).toInt())
            visibility = View.GONE
        }
        val resolveConflictBtn = Button(context).apply {
            text = context.getString(R.string.game_settings_saves_resolve_conflict)
            isAllCaps = false
            minHeight = minTouchHeight
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(COLOR_ACCENT_FOCUSED)
            visibility = View.GONE
            setOnClickListener {
                val details = cachedSaveConflict ?: return@setOnClickListener
                onResolveSaveConflict?.invoke(details) {
                    refreshHubAsyncSummaries()
                }
            }
        }
        savesConflictText = conflictText
        savesResolveConflictButton = resolveConflictBtn
        container.addView(conflictText)
        container.addView(
            resolveConflictBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * density).toInt() }
        )

        val exportBtn = Button(context).apply {
            text = context.getString(R.string.game_settings_saves_export)
            isAllCaps = false
            minHeight = minTouchHeight
            setTextColor(Color.WHITE)
            backgroundTintList = rowTintList()
            setOnClickListener {
                onCreateSaveExportRequested(
                    SaveTransferCodec.suggestedExportFileName(cart.title, cart.cartId)
                )
            }
        }
        val importBtn = Button(context).apply {
            text = context.getString(R.string.game_settings_saves_import)
            isAllCaps = false
            minHeight = minTouchHeight
            setOnClickListener { onPickSaveImportRequested() }
        }
        savesExportButton = exportBtn
        savesImportButton = importBtn
        container.addView(exportBtn)
        container.addView(
            importBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * density).toInt() }
        )

        val dialog = showChildDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_saves_title)
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.game_settings_done, null)
        ) {
            savesDialog = null
            savesSpecText = null
            savesStatusText = null
            savesConflictText = null
            savesResolveConflictButton = null
            savesExportButton = null
            savesImportButton = null
            if (activeSubDialog === it) activeSubDialog = null
        }
        attachBackBListener(dialog)
        savesDialog = dialog
        activeSubDialog = dialog
        refreshSavesSubDialogViews()
        refreshHubAsyncSummaries()
    }

    private fun refreshSavesSubDialogViews() {
        val spec = cachedSaveSpec
        val read = cachedSaveRead
        if (spec == null) {
            savesSpecText?.text = context.getString(R.string.game_settings_loading)
            savesStatusText?.text = context.getString(R.string.game_settings_loading)
            setButtonEnabled(savesExportButton, false)
            setButtonEnabled(savesImportButton, false)
            return
        }

        if (!spec.supportsBatterySave) {
            savesSpecText?.text = context.getString(R.string.game_settings_saves_none_supported)
            savesStatusText?.text = context.getString(R.string.game_settings_saves_summary_none)
            setButtonEnabled(savesExportButton, false)
            setButtonEnabled(savesImportButton, false)
            return
        }

        val expected = spec.expectedSramBytes
        savesSpecText?.text = when {
            expected != null && expected > 0 && spec.hasRtc -> context.getString(
                R.string.game_settings_saves_spec_sram_rtc,
                SaveTransferCodec.formatByteSize(expected)
            )
            expected != null && expected > 0 -> context.getString(
                R.string.game_settings_saves_spec_sram,
                SaveTransferCodec.formatByteSize(expected)
            )
            spec.hasRtc -> context.getString(R.string.game_settings_saves_spec_unknown_rtc)
            else -> context.getString(R.string.game_settings_saves_spec_unknown)
        }

        savesStatusText?.text = when (read) {
            is SaveReadResult.Loaded -> context.getString(
                R.string.game_settings_saves_status_present,
                SaveTransferCodec.formatByteSize(read.bytes.size)
            )
            is SaveReadResult.Failed -> read.reason
            is SaveReadResult.Missing, null -> context.getString(R.string.game_settings_saves_status_missing)
        }

        setButtonEnabled(savesExportButton, read is SaveReadResult.Loaded)
        setButtonEnabled(savesImportButton, true)
        val showConflict = cachedSaveConflict != null && onResolveSaveConflict != null
        savesConflictText?.visibility = if (showConflict) View.VISIBLE else View.GONE
        savesResolveConflictButton?.visibility = if (showConflict) View.VISIBLE else View.GONE
    }

    private fun commitSaveImport(entry: CartEntry, prepared: PreparedSaveImport) {
        executor.execute {
            val result = storage.commitCartSaveImport(entry, prepared)
            mainHandler.post {
                if (dismissed) return@post
                result.onSuccess {
                    val sizeLabel = SaveTransferCodec.formatByteSize(prepared.sramBytes.size)
                    val msg = if (prepared.trimmedRtcTrailerBytes > 0) {
                        context.getString(
                            R.string.game_settings_saves_imported_rtc_toast,
                            sizeLabel,
                            prepared.trimmedRtcTrailerBytes
                        )
                    } else {
                        context.getString(R.string.game_settings_saves_imported_toast, sizeLabel)
                    }
                    toast(msg, long = prepared.trimmedRtcTrailerBytes > 0)
                    refreshHubAsyncSummaries()
                }.onFailure { err ->
                    toast(err.message ?: "Failed to import save.", long = true)
                }
            }
        }
    }

    // ---- Sub-dialog 5: Guides (.txt / .html) ----

    private fun openGuidesDialog() {
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val gap = (8 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val summary = TextView(context).apply {
            textSize = 13f
            setTextColor(COLOR_HINT)
            setPadding(0, 0, 0, gap)
        }
        guidesSummaryText = summary
        container.addView(summary)

        val attachButton = Button(context).apply {
            text = context.getString(R.string.game_settings_guides_attach)
            isAllCaps = false
            textSize = 14.5f
            setTextColor(Color.WHITE)
            backgroundTintList = rowTintList()
            minimumHeight = (48 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (10 * density).toInt()
            }
            setOnClickListener { openGuideSourcePicker() }
        }
        container.addView(attachButton)

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        guidesListContainer = listContainer
        container.addView(listContainer)

        refreshGuidesSubDialogViews()

        val dialog = showDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_guides_title)
                .setView(ScrollView(context).apply { addView(container) })
                .setPositiveButton(R.string.game_settings_done, null)
                .setOnDismissListener {
                    guidesDialog = null
                    guidesSummaryText = null
                    guidesListContainer = null
                    if (activeSubDialog === guidesDialog) {
                        activeSubDialog = null
                    }
                }
        )
        attachBackBListener(dialog)
        guidesDialog = dialog
        activeSubDialog = dialog
    }

    private fun refreshGuidesSubDialogViews() {
        val summary = guidesSummaryText ?: return
        val listBox = guidesListContainer ?: return
        val density = context.resources.displayMetrics.density
        val gap = (6 * density).toInt()
        val guides = cachedGuides.guides

        summary.text = if (guides.isEmpty()) {
            context.getString(R.string.game_settings_guides_empty)
        } else {
            context.getString(R.string.game_settings_guides_count_hint, guides.size)
        }

        listBox.removeAllViews()
        guides.forEachIndexed { idx, guide ->
            val sizeLabel = GuideLibraryStore.formatByteSize(guide.sizeBytes)
            val pct = guide.position.percentRounded
            val row = MenuRow(context, R.drawable.ic_guide, "${idx + 1}. ${guide.title}",
                summary = "${guide.format.badge}  •  $sizeLabel  •  ${pct}% read"
            ) { openGuideActionsDialog(guide, idx, guides.size) }
            listBox.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap })
        }
    }

    private fun openGuideSourcePicker() {
        val token = guideToken.incrementAndGet()
        executor.execute {
            val safFiles = storage.listSafGuideFiles()
            mainHandler.post {
                if (dismissed || token != guideToken.get()) return@post
                if (safFiles.isEmpty()) {
                    onPickGuideFileRequested()
                    return@post
                }
                val labels = Array(safFiles.size + 1) { i ->
                    if (i < safFiles.size) "guides/${safFiles[i].name}"
                    else context.getString(R.string.game_settings_cheats_browse_device)
                }
                val picker = showChildDialog(
                    AlertDialog.Builder(context)
                        .setTitle(R.string.game_settings_guides_pick_title)
                        .setItems(labels) { _, which ->
                            if (which < safFiles.size) {
                                val chosen = safFiles[which]
                                onGuideUriPicked(chosen.uri, chosen.name)
                            } else {
                                onPickGuideFileRequested()
                            }
                        }
                        .setNegativeButton(R.string.game_settings_cancel, null)
                )
                attachBackBListener(picker)
            }
        }
    }

    private fun openGuideActionsDialog(guide: AttachedGuide, index: Int, total: Int) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions.add(context.getString(R.string.game_settings_guides_action_preview) to { openGuidePreviewDialog(guide) })
        actions.add(context.getString(R.string.game_settings_guides_action_rename) to { openRenameGuideDialog(guide) })
        if (index > 0) {
            actions.add(context.getString(R.string.game_settings_guides_action_move_up) to { reorderGuide(guide.id, -1) })
        }
        if (index < total - 1) {
            actions.add(context.getString(R.string.game_settings_guides_action_move_down) to { reorderGuide(guide.id, 1) })
        }
        if (guide.position.blockIndex > 0 || guide.position.offsetPx != 0) {
            actions.add(context.getString(R.string.game_settings_guides_action_reset_pos) to { resetGuidePosition(guide.id) })
        }
        actions.add(context.getString(R.string.game_settings_guides_action_remove) to { confirmRemoveGuide(guide) })

        val dialog = showChildDialog(
            AlertDialog.Builder(context)
                .setTitle(guide.title)
                .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                    actions[which].second.invoke()
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        )
        attachBackBListener(dialog)
    }

    private fun openGuidePreviewDialog(guide: AttachedGuide) {
        val cartId = cart.cartId
        val readerView = GuideOverlayView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.78f).toInt()
            )
        }
        lateinit var previewDialog: AlertDialog
        readerView.onOpenGuide = { target -> storage.openGuideReader(cartId, target) }
        readerView.onSavePosition = { guideId, pos ->
            executor.execute {
                storage.saveGuidePosition(cartId, guideId, pos)
                val updated = storage.loadCartGuideLibrary(cartId)
                mainHandler.post {
                    if (!dismissed) {
                        cachedGuides = updated
                        hubGuidesSummary?.text = GuideLibraryStore.formatHubSummary(updated)
                        refreshGuidesSubDialogViews()
                    }
                }
            }
        }
        readerView.onPrefsChanged = { updatedPrefs -> storage.guideReaderPrefs = updatedPrefs }
        readerView.onRequestDismiss = { previewDialog.dismiss() }

        previewDialog = showChildDialog(
            AlertDialog.Builder(context)
                .setView(readerView),
            onDismiss = { readerView.destroy() }
        )
        previewDialog.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                val nav = when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> com.recompboy.input.GuideNavAction.SCROLL_UP
                    KeyEvent.KEYCODE_DPAD_DOWN -> com.recompboy.input.GuideNavAction.SCROLL_DOWN
                    KeyEvent.KEYCODE_DPAD_LEFT -> com.recompboy.input.GuideNavAction.PAN_LEFT
                    KeyEvent.KEYCODE_DPAD_RIGHT -> com.recompboy.input.GuideNavAction.PAN_RIGHT
                    KeyEvent.KEYCODE_BUTTON_L1 -> com.recompboy.input.GuideNavAction.PAGE_UP
                    KeyEvent.KEYCODE_BUTTON_R1 -> com.recompboy.input.GuideNavAction.PAGE_DOWN
                    KeyEvent.KEYCODE_BUTTON_L2 -> com.recompboy.input.GuideNavAction.PREV_GUIDE
                    KeyEvent.KEYCODE_BUTTON_R2 -> com.recompboy.input.GuideNavAction.NEXT_GUIDE
                    KeyEvent.KEYCODE_BUTTON_Y -> com.recompboy.input.GuideNavAction.OPEN_TOC
                    KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_START -> com.recompboy.input.GuideNavAction.OPEN_TOOLS
                    KeyEvent.KEYCODE_BUTTON_A -> com.recompboy.input.GuideNavAction.ACTIVATE
                    KeyEvent.KEYCODE_BUTTON_B -> com.recompboy.input.GuideNavAction.DISMISS
                    else -> null
                }
                if (nav != null) {
                    readerView.handleNavAction(nav)
                    return@setOnKeyListener true
                }
            }
            false
        }
        readerView.openWithLibrary(cachedGuides, storage.guideReaderPrefs, explicitGuideId = guide.id)
    }

    private fun openRenameGuideDialog(guide: AttachedGuide) {
        val density = context.resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val edit = EditText(context).apply {
            setText(guide.title)
            setSelection(text.length)
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(GuideLibraryStore.MAX_TITLE_LENGTH))
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * density).toInt(), pad, 0)
            addView(edit)
        }
        val dialog = showChildDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_guides_rename_title)
                .setView(box)
                .setPositiveButton(R.string.game_settings_save) { _, _ ->
                    val nextTitle = edit.text.toString().trim()
                    if (nextTitle.isNotEmpty()) {
                        val cartId = cart.cartId
                        executor.execute {
                            val res = storage.renameCartGuide(cartId, guide.id, nextTitle)
                            mainHandler.post {
                                if (dismissed) return@post
                                res.onSuccess { updated ->
                                    cachedGuides = updated
                                    hubGuidesSummary?.text = GuideLibraryStore.formatHubSummary(updated)
                                    refreshGuidesSubDialogViews()
                                }.onFailure { err ->
                                    toast(err.message ?: "Could not rename guide.", long = true)
                                }
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        )
        attachBackBListener(dialog)
    }

    private fun reorderGuide(guideId: String, delta: Int) {
        val cartId = cart.cartId
        executor.execute {
            val res = storage.reorderCartGuide(cartId, guideId, delta)
            mainHandler.post {
                if (dismissed) return@post
                res.onSuccess { updated ->
                    cachedGuides = updated
                    hubGuidesSummary?.text = GuideLibraryStore.formatHubSummary(updated)
                    refreshGuidesSubDialogViews()
                }.onFailure { err ->
                    toast(err.message ?: "Could not reorder guides.", long = true)
                }
            }
        }
    }

    private fun resetGuidePosition(guideId: String) {
        val cartId = cart.cartId
        executor.execute {
            val res = storage.resetCartGuidePosition(cartId, guideId)
            mainHandler.post {
                if (dismissed) return@post
                res.onSuccess { updated ->
                    cachedGuides = updated
                    hubGuidesSummary?.text = GuideLibraryStore.formatHubSummary(updated)
                    refreshGuidesSubDialogViews()
                    toast(context.getString(R.string.game_settings_guides_pos_reset_toast))
                }.onFailure { err ->
                    toast(err.message ?: "Could not reset reading position.", long = true)
                }
            }
        }
    }

    private fun confirmRemoveGuide(guide: AttachedGuide) {
        val confirm = showChildDialog(
            AlertDialog.Builder(context)
                .setTitle(R.string.game_settings_guides_remove_title)
                .setMessage(context.getString(R.string.game_settings_guides_remove_message, guide.title))
                .setPositiveButton(R.string.game_settings_cheats_remove_confirm) { _, _ ->
                    val cartId = cart.cartId
                    executor.execute {
                        val res = storage.removeCartGuide(cartId, guide.id)
                        mainHandler.post {
                            if (dismissed) return@post
                            res.onSuccess { updated ->
                                cachedGuides = updated
                                hubGuidesSummary?.text = GuideLibraryStore.formatHubSummary(updated)
                                refreshGuidesSubDialogViews()
                                toast(context.getString(R.string.game_settings_guides_removed_toast))
                            }.onFailure { err ->
                                toast(err.message ?: "Could not remove guide.", long = true)
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.game_settings_cancel, null)
        )
        attachBackBListener(confirm)
    }

    // ---- Shared utilities ----

    private fun showChildDialog(
        builder: AlertDialog.Builder,
        onDismiss: ((DialogInterface) -> Unit)? = null
    ): AlertDialog {
        lateinit var dialog: AlertDialog
        builder.setOnDismissListener { d ->
            childDialogs.remove(dialog)
            onDismiss?.invoke(d)
        }
        dialog = showDialog(builder)
        childDialogs.add(dialog)
        return dialog
    }

    private fun attachBackBListener(dialog: AlertDialog) {
        dialog.setOnKeyListener(DialogInterface.OnKeyListener { d, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BUTTON_B && event.action == KeyEvent.ACTION_UP) {
                d.cancel()
                return@OnKeyListener true
            }
            false
        })
    }

    private fun sectionHeader(title: String, pad: Int): TextView = TextView(context).apply {
        text = title
        textSize = 15f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(COLOR_SLATE)
        setPadding(0, pad, 0, pad / 4)
    }

    private fun rowTintList(): ColorStateList = ColorStateList(
        arrayOf(
            intArrayOf(android.R.attr.state_focused),
            intArrayOf(android.R.attr.state_pressed),
            intArrayOf()
        ),
        intArrayOf(COLOR_ACCENT_FOCUSED, COLOR_ACCENT_FOCUSED, COLOR_SLATE)
    )

    private fun setButtonEnabled(button: Button?, enabled: Boolean) {
        button ?: return
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.45f
    }

    private fun toast(message: String, long: Boolean = false) {
        Toast.makeText(
            context,
            message,
            if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        ).show()
    }

    private fun cleanup() {
        if (dismissed) return
        dismissed = true
        hubPreviewToken.incrementAndGet()
        hubStatusToken.incrementAndGet()
        artworkOpenToken.incrementAndGet()
        artworkLoadToken.incrementAndGet()
        cheatToken.incrementAndGet()
        saveToken.incrementAndGet()
        guideToken.incrementAndGet()
        executor.shutdownNow()
        childDialogs.toList().forEach { it.dismiss() }
        childDialogs.clear()
        activeSubDialog?.dismiss()
        activeSubDialog = null
        hubDialog = null
        artworkDialog = null
        cheatsDialog = null
        savesDialog = null
        guidesDialog = null
        hubPreviewView = null
        hubMetaText = null
        hubDisplaySummary = null
        hubArtworkSummary = null
        hubCheatsSummary = null
        hubSavesSummary = null
        hubGuidesSummary = null
        guidesSummaryText = null
        guidesListContainer = null
        artworkPreviewView = null
        artworkTitleInput = null
        artworkStatusText = null
        artworkClearButton = null
        artworkFitGroup = null
        artworkPendingPrepared = null
        artworkExistingBitmap = null
        cheatsSummaryText = null
        cheatsPreviewText = null
        cheatsRemoveButton = null
        savesSpecText = null
        savesStatusText = null
        savesConflictText = null
        savesResolveConflictButton = null
        savesExportButton = null
        savesImportButton = null
    }

    companion object {
        private const val COLOR_SLATE = 0xFF393950.toInt()
        private const val COLOR_ACCENT_FOCUSED = 0xFFBA2C60.toInt()
        private const val COLOR_HINT = 0xFF4B4E5C.toInt()
        private const val COLOR_NOTICE_BG = 0xFFEDE8D5.toInt()
        private const val COLOR_PANEL_BG = 0xFFF1F0EA.toInt()
    }
}

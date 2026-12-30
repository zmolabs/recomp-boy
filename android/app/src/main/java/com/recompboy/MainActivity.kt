package com.recompboy

import android.content.Intent
import com.google.android.material.button.MaterialButton
import com.recompboy.ui.CartShelf
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.recompboy.input.InputProfileStore
import com.recompboy.nativebridge.NativeEngine
import com.recompboy.storage.CartEntry
import com.recompboy.storage.CatalogResult
import com.recompboy.storage.Folder
import com.recompboy.storage.FolderSetupGate
import com.recompboy.storage.FolderSetupPolicy
import com.recompboy.storage.SafStorage
import com.recompboy.storage.SaveSyncState
import com.recompboy.storage.SaveTarget
import com.recompboy.ui.showProjectAbout
import com.recompboy.ui.CheatDatabaseController
import com.recompboy.ui.CompileRomOptions
import com.recompboy.ui.CompileRomOptionsController
import com.recompboy.ui.ConflictDialogMode
import com.recompboy.ui.TouchEditorDialog
import com.recompboy.ui.TouchLayoutStore
import com.recompboy.ui.ControlsSettingsController
import com.recompboy.ui.FastForwardSettingsController
import com.recompboy.ui.FolderSetupWizardController
import com.recompboy.ui.FoldersController
import com.recompboy.ui.MenuRow
import com.recompboy.ui.PanelMenu
import com.recompboy.ui.RomBrowserController
import com.recompboy.ui.companionDisplay
import com.recompboy.ui.GameSettingsController
import com.recompboy.ui.GlobalDisplayDefaults
import com.recompboy.ui.SaveConflictDialogController
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private lateinit var storage: SafStorage
    private lateinit var shelf: CartShelf

    private var restoredShelfCartId: String? = null
    private var restoredRomBrowser: Bundle? = null
    private var ejectOnResume = false
    private var migrationPromptDismissed = false
    private var pendingConflictCartId: String? = null
    private var activeCompileOptionsController: CompileRomOptionsController? = null
    private var activeGameSettingsController: GameSettingsController? = null
    private var activeConflictController: SaveConflictDialogController? = null
    private var romInspectDialog: AlertDialog? = null
    private var launchSyncDialog: AlertDialog? = null
    private val romInspectToken = AtomicInteger(0)
    private val launchSyncToken = AtomicInteger(0)
    private val syncExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "recomp-launch-sync").apply { isDaemon = true }
    }

    private val playGame = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        ejectOnResume = result.resultCode == RESULT_OK
        val conflictId = result.data?.getStringExtra(GameActivity.EXTRA_SAVE_CONFLICT_CART_ID)
        if (!conflictId.isNullOrBlank()) {
            pendingConflictCartId = conflictId
        }
    }

    private lateinit var cheatDatabase: CheatDatabaseController
    private lateinit var romBrowser: RomBrowserController
    private lateinit var folders: FoldersController
    private lateinit var setupWizard: FolderSetupWizardController

    private val importCartPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val name = queryDisplayName(uri) ?: "cart.rcb"
            val progress = AlertDialog.Builder(this)
                .setMessage("Importing $name…").setCancelable(false).show()
            Thread({
                val result = runCatching { storage.importBundleOrSo(uri, name) }
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    progress.dismiss()
                    result.onSuccess { entry ->
                        showInstalled(entry, "Imported ${entry.title}")
                    }.onFailure { err ->
                        Toast.makeText(this, "Import failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }, "recomp-bundle-import").start()
        }
    }

    private val pickRomToCompile = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val name = queryDisplayName(uri) ?: "rom.gb"
            openCompileRomOptions(uri, name)
        }
    }

    private val pickCartArtwork = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            activeGameSettingsController?.onArtworkUriPicked(uri)
                ?: activeCompileOptionsController?.onArtworkUriPicked(uri)
        }
    }

    private val pickCheatFile = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            activeGameSettingsController?.onCheatUriPicked(uri, queryDisplayName(uri))
        }
    }

    private val pickSaveToImport = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            activeGameSettingsController?.onSaveImportUriPicked(uri, queryDisplayName(uri))
        }
    }

    private val createSaveExport = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        if (uri != null) {
            activeGameSettingsController?.onSaveExportUriPicked(uri, queryDisplayName(uri))
        }
    }

    private val pickGuideFile = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            activeGameSettingsController?.onGuideUriPicked(uri, queryDisplayName(uri))
        }
    }

    private val pickMapProfile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) activeGameSettingsController?.onMapProfilePicked(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Some launchers push another MAIN over the paused game. Leave the
        // existing task intact, including its sole native engine and save bridge.
        if (!isTaskRoot && intent.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish()
            return
        }
        setContentView(R.layout.activity_main)

        val rootView = findViewById<View>(R.id.mainRoot)
        val basePadL = rootView.paddingLeft
        val basePadT = rootView.paddingTop
        val basePadR = rootView.paddingRight
        val basePadB = rootView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                basePadL + bars.left,
                basePadT + bars.top,
                basePadR + bars.right,
                basePadB + bars.bottom
            )
            insets
        }

        storage = SafStorage(this)
        cheatDatabase = CheatDatabaseController(this, storage, syncExecutor)
        folders = FoldersController(this, storage, { romBrowser.sourcesChanged() }) { refreshUi() }
        setupWizard = FolderSetupWizardController(
            activity = this,
            storage = storage,
            folders = folders,
            onSetupReady = {
                refreshUi()
                shelf.requestFocus()
            },
            onExitApp = { finish() },
            onMigrationDismissed = { migrationPromptDismissed = true }
        )
        folders.onRunMigration = { showNoOp, onDone ->
            setupWizard.runMigrationIfNeeded(showNoOpToast = showNoOp, onComplete = onDone)
        }
        folders.onOpenSetupWizard = {
            setupWizard.showFirstRunWizard(mandatory = false)
        }
        romBrowser = RomBrowserController(this, storage.folders, folders, ::openCompileRomPicker, ::openCompileRomOptions)
        storage.extractBundledShaders()
        storage.extractBundledCompilerHeaders()
        storage.bootstrapFolders()
        NativeEngine.nativeInit(filesDir.absolutePath, storage.bridge)

        restoredShelfCartId = savedInstanceState?.getString("shelfCartId")
        restoredRomBrowser = savedInstanceState?.getBundle("romBrowser")
        shelf = findViewById(R.id.shelf)
        val play = findViewById<MaterialButton>(R.id.play)
        val prev = findViewById<Button>(R.id.prev)
        val next = findViewById<Button>(R.id.next)
        val settings = findViewById<Button>(R.id.gameSettings)
        settings.setOnClickListener { shelf.selected?.let { openGameSettings(it) } }
        shelf.onSelection = { cart, index ->
            val count = shelf.count
            findViewById<TextView>(R.id.title).text = cart?.title ?: getString(R.string.empty)
            val status = when {
                cart == null -> getString(R.string.empty_hint)
                cart.embeddedRom -> "Self-contained"
                cart.romPath.isNotEmpty() -> "ROM linked"
                else -> "ROM missing"
            }
            findViewById<TextView>(R.id.meta).text =
                if (cart == null) status else getString(R.string.cart_status, index + 1, count, status)
            settings.visibility = if (cart == null) View.GONE else View.VISIBLE
            prev.visibility = if (count > 1) View.VISIBLE else View.GONE
            next.visibility = prev.visibility
            play.setIconResource(if (cart == null) R.drawable.ic_cart else R.drawable.ic_resume)
            play.setText(if (cart == null) R.string.add_game else R.string.play)
        }
        shelf.onCartSettingsRequested = { cart -> openGameSettings(cart) }
        prev.setOnClickListener { shelf.move(-1) }
        next.setOnClickListener { shelf.move(1) }
        shelf.setOnClickListener { shelf.selected?.let { launchCart(it) } ?: manageLibrary() }
        play.setOnClickListener { shelf.performClick() }
        findViewById<Button>(R.id.manage).setOnClickListener { manageLibrary() }
        shelf.requestFocus()
        savedInstanceState?.getBundle("touchDraft")?.let { openTouchEditor(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        touchEditor?.takeIf { it.isShowing }?.let { outState.putBundle("touchDraft", it.draft()) }
        if (::shelf.isInitialized) outState.putString("shelfCartId", shelf.selected?.cartId)
        if (::romBrowser.isInitialized) romBrowser.saveState()?.let { outState.putBundle("romBrowser", it) }
    }

    override fun onPause() {
        if (::shelf.isInitialized) shelf.cancelPendingInsertion()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (!::shelf.isInitialized) return
        romBrowser.onResume()
        shelf.resetInsertion()
        refreshUi(restoredShelfCartId)
        restoredShelfCartId = null
        if (ejectOnResume) {
            ejectOnResume = false
            shelf.eject()
        }
        val gateReady = checkStartupFolderGate()
        val browserState = restoredRomBrowser
        restoredRomBrowser = null
        if (gateReady && !setupWizard.isShowing) {
            val conflictId = pendingConflictCartId
            if (conflictId != null) {
                pendingConflictCartId = null
                openPostExitSaveConflict(conflictId)
            } else if (browserState != null) {
                romBrowser.show(browserState)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BUTTON_SELECT &&
            event.repeatCount == 0 &&
            !shelf.inserting &&
            !setupWizard.isShowing &&
            activeConflictController == null &&
            launchSyncDialog == null &&
            activeGameSettingsController == null &&
            activeCompileOptionsController == null &&
            romInspectDialog == null
        ) {
            val cart = shelf.selected
            if (cart != null) {
                openGameSettings(cart)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        touchEditor?.dismiss()
        controlsDialogs.toList().forEach { it.dismiss() }
        romInspectToken.incrementAndGet()
        launchSyncToken.incrementAndGet()
        romInspectDialog?.dismiss()
        romInspectDialog = null
        launchSyncDialog?.dismiss()
        launchSyncDialog = null
        activeConflictController?.dismiss()
        activeConflictController = null
        activeCompileOptionsController?.dismiss()
        activeCompileOptionsController = null
        activeGameSettingsController?.dismiss()
        activeGameSettingsController = null
        if (::setupWizard.isInitialized) setupWizard.destroy()
        if (::romBrowser.isInitialized) romBrowser.destroy()
        if (::folders.isInitialized) folders.destroy()
        if (::cheatDatabase.isInitialized) cheatDatabase.destroy()
        syncExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun checkStartupFolderGate(): Boolean {
        if (setupWizard.isShowing) return false
        val dataUriConfigured = storage.folders.selected(Folder.DATA) != null
        val saveTarget = storage.resolveSaveTarget()
        val dataAccessible = storage.getSafRootUri() != null && saveTarget is SaveTarget.Saf
        val reason = (saveTarget as? SaveTarget.Unavailable)?.reason
        val inventory = storage.inspectInternalFallbackData()
        return when (
            val gate = FolderSetupPolicy.evaluate(
                dataUriConfigured = dataUriConfigured,
                dataAccessible = dataAccessible,
                dataUnavailableReason = reason,
                internalInventory = inventory,
                migrationPromptDismissedThisSession = migrationPromptDismissed
            )
        ) {
            is FolderSetupGate.RequireFirstRunWizard -> {
                setupWizard.showFirstRunWizard(mandatory = true)
                false
            }
            is FolderSetupGate.RequireReconnectData -> {
                setupWizard.showReconnectDataGate(gate.reason)
                false
            }
            is FolderSetupGate.OfferPendingMigration -> {
                setupWizard.showPendingMigrationPrompt(gate.internalInventory)
                true
            }
            FolderSetupGate.Ready -> true
        }
    }

    private fun openPostExitSaveConflict(cartId: String) {
        if (storage.copyTarget == null || activeConflictController != null) return
        val token = launchSyncToken.incrementAndGet()
        syncExecutor.execute {
            val state = storage.inspectSaveSync(cartId)
            runOnUiThread {
                if (isFinishing || isDestroyed || token != launchSyncToken.get()) return@runOnUiThread
                if (state is SaveSyncState.Conflict) {
                    val controller = SaveConflictDialogController(
                        activity = this,
                        storage = storage,
                        mode = ConflictDialogMode.REVIEW,
                        onResolved = {
                            activeConflictController = null
                            shelf.requestFocus()
                        },
                        onCancelled = {
                            activeConflictController = null
                            shelf.requestFocus()
                        }
                    )
                    activeConflictController = controller
                    controller.show(state.details)
                }
            }
        }
    }

    private fun refreshUi(selectCartId: String? = null) {
        val entries = storage.listInstalledCarts()
        val targetId = selectCartId
            ?: shelf.selected?.cartId
            ?: getPreferences(MODE_PRIVATE).getString("lastCart", null)
        shelf.submit(entries, targetId)
    }

    private fun manageLibrary() {
        if (shelf.inserting || setupWizard.isShowing || activeConflictController != null || launchSyncDialog != null) return
        val enabled = storage.autoResumeEnabled
        val prefs = getSharedPreferences(GameActivity.PREFS, MODE_PRIVATE)
        val dualScreen = prefs.getBoolean(GameActivity.KEY_DUAL_SCREEN, false)
        val menu = PanelMenu(this)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Cartridge library")
            .setView(menu)
            .setNegativeButton("Close", null)
            .create()

        fun option(icon: Int, label: String, current: Boolean, message: (Boolean) -> String, change: (Boolean) -> Unit) {
            var active = current
            fun state() = if (active) "On" else "Off"
            lateinit var row: MenuRow
            row = menu.action(icon, label, state()) {
                AlertDialog.Builder(this)
                    .setTitle(label)
                    .setMessage(message(active))
                    .setPositiveButton(if (active) "Turn off" else "Turn on") { _, _ ->
                        active = !active
                        change(active)
                        row.status?.text = state()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        menu.section("Add games")
        menu.action(R.drawable.ic_cart, "Compile ROM", ".gb / .gbc") {
            dialog.dismiss()
            romBrowser.show()
        }
        menu.action(R.drawable.ic_bundle, "Import bundle", ".rcb / .so") {
            dialog.dismiss()
            importCartPicker.launch(arrayOf("*/*"))
        }
        menu.section("Play settings")
        menu.action(R.drawable.ic_touch, "Edit touch layout") {
            dialog.dismiss()
            openTouchEditor()
        }
        menu.action(R.drawable.ic_controls, "Controls") { openControlsSettings() }
        menu.action(R.drawable.ic_fast_forward, "Fast forward") { openFastForwardSettings() }
        option(R.drawable.ic_resume, "Auto resume", enabled, { active ->
            if (active) "Turning this off discards automatic resume points for all games. Battery saves and manual slots are kept."
            else "Save your place every 30 seconds during play, when switching apps and when quitting. " +
                "Resume automatically the next time you play."
        }) { storage.autoResumeEnabled = it }
        if (dualScreen || companionDisplay() != null) {
            option(R.drawable.ic_dual, "Dual screen", dualScreen, {
                "Show the touch menu, guides and map on the second screen while you play. " +
                    "When it’s unavailable, the pause menu and guides stay on the game screen."
            }) { prefs.edit().putBoolean(GameActivity.KEY_DUAL_SCREEN, it).apply() }
        }
        menu.section("Manage library")
        menu.action(R.drawable.ic_folder, "Folders") { folders.show() }
        menu.action(R.drawable.ic_refresh, "Refresh shelf", navigates = false) {
            dialog.dismiss()
            refreshUi()
        }
        menu.action(R.drawable.ic_cheats, "Cheat database") { cheatDatabase.show() }
        menu.action(R.drawable.ic_info, "About") { showProjectAbout(syncExecutor) }
        dialog.show()
    }

    private fun showInstalled(entry: CartEntry, message: String) {
        refreshUi(selectCartId = entry.cartId)
        val note = when (entry.catalogResult) {
            CatalogResult.ATTACHED -> "\nCheats added. Enable them in the pause menu."
            CatalogResult.UNAVAILABLE -> "\nCould not add cheats. Try Find cheats in game settings."
            else -> ""
        }
        Toast.makeText(this, message + note, Toast.LENGTH_LONG).show()
        if (entry.catalogResult == CatalogResult.CHOOSE) {
            AlertDialog.Builder(this).setTitle("Choose cheats for ${entry.title}?")
                .setMessage("Check the game version and region before assigning a file. All codes start off.")
                .setPositiveButton("Find cheats") { _, _ -> openGameSettings(entry, findCheats = true) }
                .setNegativeButton("Skip", null).show()
        }
    }

    private fun openGameSettings(cart: CartEntry, findCheats: Boolean = false) {
        if (isFinishing || isDestroyed ||
            shelf.inserting ||
            activeGameSettingsController != null ||
            activeCompileOptionsController != null ||
            romInspectDialog != null
        ) {
            return
        }
        val latestCart = storage.getCartById(cart.cartId) ?: cart
        val prefs = getSharedPreferences(GameActivity.PREFS, MODE_PRIVATE)
        val dualScreen = prefs.getBoolean(GameActivity.KEY_DUAL_SCREEN, false)
        lateinit var controller: GameSettingsController
        controller = GameSettingsController(
            context = this,
            initialCart = latestCart,
            storage = storage,
            readGlobalDisplayDefaults = {
                GlobalDisplayDefaults(
                    scalingMode = prefs.getInt(GameActivity.KEY_SCALING_MODE, NativeEngine.SCALE_ASPECT),
                    cropAnchor = prefs.getInt(GameActivity.KEY_CROP_ANCHOR, NativeEngine.CROP_CENTER),
                    shaderPresetKey = prefs.getString(
                        GameActivity.KEY_SHADER_PRESET,
                        GameActivity.DEFAULT_SHADER_PRESET
                    ).orEmpty()
                )
            },
            isLibrashaderLoaded = { NativeEngine.nativeIsLibrashaderLoaded() },
            getLibrashaderStatus = { NativeEngine.nativeGetLibrashaderStatus() },
            showDialog = { builder -> builder.show() },
            onPickArtworkRequested = { pickCartArtwork.launch(arrayOf("image/*")) },
            onPickCheatFileRequested = { pickCheatFile.launch(arrayOf("*/*")) },
            onPickSaveImportRequested = { pickSaveToImport.launch(arrayOf("*/*")) },
            onCreateSaveExportRequested = { suggestedFileName ->
                createSaveExport.launch(suggestedFileName)
            },
            onPickGuideFileRequested = {
                pickGuideFile.launch(arrayOf("text/plain", "text/html", "application/xhtml+xml", "*/*"))
            },
            onPickMapProfile = if (dualScreen) pickMapProfile::launch else null,
            onStartFresh = { launchCart(it, fresh = true) },
            onCartUpdated = { updated ->
                refreshUi(selectCartId = updated.cartId)
            },
            onResolveSaveConflict = { details, onDone ->
                val conflictCtrl = SaveConflictDialogController(
                    activity = this,
                    storage = storage,
                    mode = ConflictDialogMode.REVIEW,
                    onResolved = {
                        activeConflictController = null
                        onDone()
                    },
                    onCancelled = {
                        activeConflictController = null
                        onDone()
                    }
                )
                activeConflictController = conflictCtrl
                conflictCtrl.show(details)
            },
            onDismissed = {
                if (activeGameSettingsController === controller) {
                    activeGameSettingsController = null
                }
                if (!isFinishing && !isDestroyed) {
                    shelf.requestFocus()
                }
            }
        )
        activeGameSettingsController = controller
        controller.open()
        if (findCheats) controller.findCheats()
    }

    private val controlsDialogs = mutableSetOf<AlertDialog>()
    private val touchStore by lazy { TouchLayoutStore(getSharedPreferences(GameActivity.PREFS, MODE_PRIVATE)) }
    private var touchEditor: TouchEditorDialog? = null

    private fun openTouchEditor(restored: Bundle? = null) {
        touchEditor = TouchEditorDialog(this, touchStore, restored).apply {
            setOnDismissListener { touchEditor = null }
            show()
        }
    }

    private fun openControlsSettings() {
        val store = InputProfileStore(getSharedPreferences(GameActivity.PREFS, MODE_PRIVATE))
        ControlsSettingsController(
            context = this,
            store = store,
            touchStore = touchStore,
            editTouchLayout = { openTouchEditor() },
            showDialog = { builder ->
                builder.show().also { dialog ->
                    controlsDialogs.add(dialog)
                    dialog.setOnDismissListener { controlsDialogs.remove(dialog) }
                }
            },
            onProfileChanged = { }
        ).open()
    }

    private fun openFastForwardSettings() {
        val store = InputProfileStore(getSharedPreferences(GameActivity.PREFS, MODE_PRIVATE))
        FastForwardSettingsController(
            context = this,
            store = store,
            showDialog = { builder -> builder.show() },
            onProfileChanged = { }
        ).open()
    }

    private fun openCompileRomPicker() {
        val safRoms = storage.listSafRoms()
        if (safRoms.isEmpty()) {
            pickRomToCompile.launch(arrayOf("*/*"))
            return
        }
        val items = Array(safRoms.size + 1) { idx ->
            if (idx < safRoms.size) safRoms[idx].name else "Browse device storage..."
        }
        AlertDialog.Builder(this)
            .setTitle("Compile ROM")
            .setItems(items) { _, which ->
                if (which < safRoms.size) {
                    openCompileRomOptions(safRoms[which].uri, safRoms[which].name)
                } else {
                    pickRomToCompile.launch(arrayOf("*/*"))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openCompileRomOptions(uri: Uri, displayName: String) {
        val token = romInspectToken.incrementAndGet()
        romInspectDialog?.dismiss()
        activeCompileOptionsController?.dismiss()
        activeCompileOptionsController = null
        activeGameSettingsController?.dismiss()
        activeGameSettingsController = null

        val pad = (20 * resources.displayMetrics.density).toInt()
        val statusView = TextView(this).apply {
            text = "Reading ROM..."
            textSize = 14f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(ProgressBar(this@MainActivity))
            addView(statusView)
        }
        val loadingDialog = AlertDialog.Builder(this)
            .setTitle("Reading ROM")
            .setView(box)
            .setCancelable(true)
            .setOnCancelListener {
                romInspectToken.incrementAndGet()
                if (romInspectDialog != null) {
                    romInspectDialog = null
                }
            }
            .show()
        romInspectDialog = loadingDialog

        Thread({
            val result = runCatching {
                val romInfo = storage.inspectRomUri(uri, displayName)
                val existingCart = storage.findInstalledCartBySha256(romInfo.romSha256)
                Pair(romInfo, existingCart)
            }
            runOnUiThread {
                if (romInspectDialog === loadingDialog) {
                    romInspectDialog = null
                }
                if (loadingDialog.isShowing) {
                    loadingDialog.dismiss()
                }
                if (isFinishing || isDestroyed || token != romInspectToken.get()) return@runOnUiThread

                result.onSuccess { (romInfo, existingCart) ->
                    lateinit var controller: CompileRomOptionsController
                    controller = CompileRomOptionsController(
                        context = this,
                        romInfo = romInfo,
                        existingCart = existingCart,
                        showDialog = { builder -> builder.show() },
                        onPickArtworkRequested = { pickCartArtwork.launch(arrayOf("image/*")) },
                        onConfirm = { options ->
                            romBrowser.dismiss()
                            compileRomFromUri(uri, displayName, romInfo.romEntryName, existingCart, options)
                        },
                        onDismissed = {
                            if (activeCompileOptionsController === controller) {
                                activeCompileOptionsController = null
                            }
                        }
                    )
                    activeCompileOptionsController = controller
                    controller.open()
                }.onFailure { err ->
                    Toast.makeText(
                        this,
                        "Could not read ROM. Rescan if it moved. ${err.message ?: "Invalid or unreadable ROM"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }, "recomp-rom-inspect").start()
    }

    private fun compileRomFromUri(
        uri: Uri,
        displayName: String,
        originalRomName: String,
        existingCart: CartEntry?,
        options: CompileRomOptions
    ) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val statusView = TextView(this).apply {
            text = "Preparing ${options.customTitle}..."
            textSize = 14f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(ProgressBar(this@MainActivity))
            addView(statusView)
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Compiling ROM (On-Device)")
            .setView(box)
            .setCancelable(false)
            .show()

        Thread(null, {
            val result = runCatching {
                val headersDir = storage.extractBundledCompilerHeaders()
                val romFile = storage.stageRomUriToCache(uri, displayName)
                val workDir = File(cacheDir, "compiler_work").apply { mkdirs() }
                val tmpSo = File(workDir, "out_${System.currentTimeMillis()}.so")
                val tmpRom = File(workDir, "out_${System.currentTimeMillis()}.gb")

                val listener = object : NativeEngine.CompileProgressListener {
                    override fun onProgress(stage: Int, completed: Int, total: Int, message: String) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            val suffix = if (total > 1) " ($completed/$total)" else ""
                            statusView.text = "$message$suffix"
                        }
                    }
                }

                val jsonStr = NativeEngine.nativeCompileRom(
                    romPath = romFile.absolutePath,
                    outputSoPath = tmpSo.absolutePath,
                    outputRomPath = tmpRom.absolutePath,
                    cartId = existingCart?.cartId ?: "",
                    headerRootDir = headersDir.absolutePath,
                    nativeLibDir = applicationInfo.nativeLibraryDir,
                    workDir = workDir.absolutePath,
                    backend = NativeEngine.COMPILER_BACKEND_AUTO,
                    bakeActiveGameGenie = false,
                    progressListener = listener
                )
                romFile.delete()

                val meta = JSONObject(jsonStr)
                if (!meta.optBoolean("ok", false)) {
                    tmpSo.delete()
                    tmpRom.delete()
                    error(meta.optString("error", "Unknown compilation error"))
                }
                val entry = storage.installCompiledCart(
                    metadata = meta,
                    tempSo = tmpSo,
                    tempRom = tmpRom,
                    customTitle = options.customTitle,
                    artworkChange = options.artworkChange,
                    originalRomName = originalRomName
                )
                Pair(entry, meta)
            }

            runOnUiThread {
                if (progressDialog.isShowing) {
                    progressDialog.dismiss()
                }
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { (entry, meta) ->
                    val ms = meta.optLong("elapsed_ms", 0L)
                    val funcs = meta.optInt("functions", 0)
                    val backend = meta.optString("backend", "libtcc")
                    showInstalled(entry, "Compiled ${entry.title} in ${ms}ms ($funcs funcs, $backend)")
                }.onFailure { err ->
                    Toast.makeText(this, "Compile failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }, "recomp-compiler", 8L * 1024L * 1024L).start()
    }

    private fun launchCart(entry: CartEntry, fresh: Boolean = false) {
        if (setupWizard.isShowing || activeConflictController != null || launchSyncDialog != null) return
        if (!checkStartupFolderGate()) return
        if (!entry.embeddedRom && entry.romPath.isEmpty()) {
            Toast.makeText(
                this,
                "ROM-less cart requires matching ROM in SAF roms/ folder (SHA ${entry.romSha256.take(8)})",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (storage.copyTarget == null || !entry.hasBattery) {
            startCartActivity(entry, fresh)
            return
        }

        val token = launchSyncToken.incrementAndGet()
        launchSyncDialog?.dismiss()
        val checking = AlertDialog.Builder(this)
            .setMessage("Checking save sync…")
            .setCancelable(true)
            .setOnCancelListener {
                launchSyncToken.incrementAndGet()
                launchSyncDialog = null
            }
            .create()
        launchSyncDialog = checking
        val showProgress = Runnable {
            if (!isFinishing && !isDestroyed && token == launchSyncToken.get() && launchSyncDialog === checking) {
                checking.show()
            }
        }
        shelf.postDelayed(showProgress, 150L)

        syncExecutor.execute {
            val state = storage.inspectSaveSync(entry.cartId)
            runOnUiThread {
                shelf.removeCallbacks(showProgress)
                if (launchSyncDialog === checking) {
                    launchSyncDialog = null
                }
                if (checking.isShowing) {
                    checking.dismiss()
                }
                if (isFinishing || isDestroyed || token != launchSyncToken.get()) return@runOnUiThread
                when (state) {
                    is SaveSyncState.Conflict -> {
                        val controller = SaveConflictDialogController(
                            activity = this,
                            storage = storage,
                            mode = ConflictDialogMode.PRE_LAUNCH,
                            onProceedToLaunch = { usedExternal ->
                                activeConflictController = null
                                startCartActivity(entry, fresh = fresh || usedExternal)
                            },
                            onCancelled = {
                                activeConflictController = null
                                shelf.requestFocus()
                            }
                        )
                        activeConflictController = controller
                        controller.show(state.details)
                    }
                    is SaveSyncState.Unavailable -> {
                        Toast.makeText(
                            this,
                            "Save copies folder unavailable — playing with local save.",
                            Toast.LENGTH_SHORT
                        ).show()
                        startCartActivity(entry, fresh)
                    }
                    SaveSyncState.Disabled,
                    SaveSyncState.UnsupportedCart,
                    SaveSyncState.InSync,
                    SaveSyncState.LocalAhead -> startCartActivity(entry, fresh)
                }
            }
        }
    }

    private fun startCartActivity(entry: CartEntry, fresh: Boolean) {
        val intent = Intent(this, GameActivity::class.java).apply {
            putExtra(GameActivity.EXTRA_START_FRESH, fresh)
            putExtra(GameActivity.EXTRA_CART_ID, entry.cartId)
            putExtra(GameActivity.EXTRA_CART_TITLE, entry.title)
            putExtra(GameActivity.EXTRA_SO_PATH, entry.soPath)
            putExtra(GameActivity.EXTRA_ROM_PATH, entry.romPath)
            putExtra(GameActivity.EXTRA_CGB_FLAG, entry.cgbFlag)
        }
        shelf.insert {
            getPreferences(MODE_PRIVATE).edit().putString("lastCart", entry.cartId).apply()
            playGame.launch(intent)
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        var cursor: Cursor? = null
        return try {
            cursor = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null && cursor.moveToFirst()) cursor.getString(0) else null
        } finally {
            cursor?.close()
        }
    }

}

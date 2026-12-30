package com.recompboy

import android.content.Context
import android.content.res.ColorStateList
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.InputDevice
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import com.recompboy.input.DisplayCycle
import com.recompboy.input.HotkeyAction
import com.recompboy.input.InputProfile
import com.recompboy.input.InputProfileStore
import com.recompboy.input.InputRouter
import com.recompboy.nativebridge.NativeEngine
import com.recompboy.storage.AutoResumeSession
import com.recompboy.storage.ArtworkChange
import com.recompboy.storage.ArtworkFitMode
import com.recompboy.storage.CartArtworkProcessor
import com.recompboy.storage.GameDisplayOverride
import com.recompboy.storage.GameDisplaySettings
import com.recompboy.storage.SafStorage
import com.recompboy.storage.ShaderPresetEntry
import com.recompboy.ui.CaptureCoverArtDialog
import com.recompboy.ui.ControlsSettingsController
import com.recompboy.ui.DisplaySettingsViewBuilder
import com.recompboy.ui.FastForwardSettingsController
import com.recompboy.ui.GameMenuAction
import com.recompboy.ui.PanelMenu
import com.recompboy.ui.GamePresentation
import com.recompboy.ui.companionDisplay
import com.recompboy.ui.importMapProfile
import com.recompboy.ui.mapProfilePrompt
import com.recompboy.ui.windowDisplayId
import com.recompboy.ui.GuideOverlayView
import com.recompboy.ui.RewindOverlayView
import com.recompboy.ui.GameLayout
import com.recompboy.ui.TouchEditorDialog
import com.recompboy.ui.TouchLayoutStore
import com.recompboy.ui.TouchShortcut
import com.recompboy.ui.TouchControlsView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GameActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_START_FRESH = "start_fresh"
        const val EXTRA_CART_ID = "cart_id"
        const val EXTRA_CART_TITLE = "cart_title"
        const val EXTRA_SO_PATH = "so_path"
        const val EXTRA_ROM_PATH = "rom_path"
        const val EXTRA_CGB_FLAG = "cgb_flag"
        const val EXTRA_SAVE_CONFLICT_CART_ID = "save_conflict_cart_id"

        internal const val PREFS = "recomp_boy_prefs"
        internal const val KEY_DUAL_SCREEN = "dual_screen"
        internal const val KEY_SCALING_MODE = "scaling_mode"
        internal const val KEY_CROP_ANCHOR = "crop_anchor"
        internal const val KEY_SHADER_PRESET = "shader_preset"
        internal const val DEFAULT_SHADER_PRESET = "sharp-shimmerless.slangp"
        private const val KEY_REWIND_CADENCE = "rewind_cadence"
        private const val QUICK_SAVE_SLOT = 0
        private const val CHECKPOINT_INTERVAL_MS = 30_000L
        private const val SELECT_TAP_PULSE_FRAMES = 4
    }

    private lateinit var storage: SafStorage
    private lateinit var surfaceView: SurfaceView
    private lateinit var touchControls: TouchControlsView
    private lateinit var rewindOverlay: RewindOverlayView
    private lateinit var guideOverlay: GuideOverlayView
    private lateinit var gameLayout: GameLayout
    private lateinit var touchStore: TouchLayoutStore
    private var touchEditor: TouchEditorDialog? = null
    private var openingReader = false
    private val modalOpen get() = drawers.isNotEmpty() || touchEditor != null || openingReader
    private lateinit var btnHudFastForward: TouchShortcut
    private lateinit var tvFastForwardBadge: TextView

    private lateinit var inputProfileStore: InputProfileStore
    private lateinit var inputRouter: InputRouter
    private val activeControllerDeviceIds = mutableSetOf<Int>()
    private lateinit var inputManager: InputManager
    private var activityResumed = false
    private var lastPushedInputMask = -1
    private var lastPushedTurboMask = -1
    private var lastPushedFastForwardActive: Boolean? = null
    private var fastForwardMenuLabel: TextView? = null
    private val quickSaveExecutor = Executors.newSingleThreadExecutor()
    private val quickSaveInFlight = AtomicBoolean(false)
    private val guideExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "recomp-game-guide").apply { isDaemon = true }
    }
    private val guideOpenToken = AtomicInteger(0)
    private var statusToast: Toast? = null
    private val rewindActive: Boolean
        get() = inputRouter.overlayActive
    private val guideActive: Boolean
        get() = inputRouter.guideOverlayActive
    private var rewindCadenceFrames = 30

    private val pickInGameGuideFile = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            attachInGameGuideUri(uri, queryDisplayName(uri) ?: "guide.txt")
        }
    }

    private var reopenMap = false
    private val pickMapProfile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            restoreMapAfterPicker()
        } else if (cartLoaded && !exiting) {
            pauseForMenu()
            val progress = AlertDialog.Builder(this).setMessage("Importing map profile…").slideIn(allowBack = false)
            importMapProfile(storage, activeRomSha256, uri, guideExecutor, progress, ::restoreMapAfterPicker)
        }
    }

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = Unit
        override fun onInputDeviceChanged(deviceId: Int) = Unit
        override fun onInputDeviceRemoved(deviceId: Int) {
            if (activeControllerDeviceIds.remove(deviceId)) {
                clearControllerInput()
            }
        }
    }

    private var scalingMode = NativeEngine.SCALE_ASPECT
    private var cropAnchor = NativeEngine.CROP_CENTER
    private var shaderPresetPath = ""
    private var usingPerGameDisplayOverride = false
    private var shaderPresets: List<ShaderPresetEntry> = emptyList()
    private var cartLoaded = false
    private var exiting = false
    private val exitLock = Any()
    private lateinit var resumeSession: AutoResumeSession
    private val checkpointHandler = Handler(Looper.getMainLooper())
    private val checkpointPending = AtomicBoolean()
    @Volatile private var checkpointGeneration = 0
    private val periodicCheckpoint = object : Runnable {
        override fun run() {
            if (!activityResumed || !cartLoaded || exiting) return
            checkpointHandler.postDelayed(this, CHECKPOINT_INTERVAL_MS)
            if (!resumeSession.enabled || rewindActive || guideActive || modalOpen ||
                !checkpointPending.compareAndSet(false, true)) return
            val session = resumeSession
            val generation = checkpointGeneration
            quickSaveExecutor.execute {
                try {
                    val warning = synchronized(exitLock) {
                        if (generation != checkpointGeneration) return@execute
                        session.checkpoint(NativeEngine::nativePeriodicCheckpoint)
                    }
                    if (warning != null) runOnUiThread {
                        if (generation == checkpointGeneration) showStatusToast(warning, Toast.LENGTH_LONG)
                    }
                } finally {
                    checkpointPending.set(false)
                }
            }
        }
    }
    private var activeCartId: String = "cart"
    private var activeRomSha256 = ""
    private var activeCartTitle: String = "cart"
    private var activeCgbFlag: Int = 0
    private val drawers = mutableSetOf<AlertDialog>()
    private var pausePanel: AlertDialog? = null
    private var dualScreenEnabled = false
    private var lowerScreen: GamePresentation? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = syncCompanion()
        override fun onDisplayChanged(displayId: Int) = syncCompanion()
        override fun onDisplayRemoved(displayId: Int) = syncCompanion()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_game)
        enterImmersiveFullscreen()

        storage = SafStorage(this)
        storage.extractBundledShaders()
        inputManager = getSystemService(InputManager::class.java)
        inputManager.registerInputDeviceListener(inputDeviceListener, null)
        NativeEngine.nativeInit(filesDir.absolutePath, storage.bridge)
        shaderPresets = storage.listShaderPresets()

        val cartId = intent.getStringExtra(EXTRA_CART_ID) ?: "cart"
        activeCartId = cartId
        activeCartTitle = intent.getStringExtra(EXTRA_CART_TITLE)?.takeIf { it.isNotBlank() } ?: cartId
        activeCgbFlag = intent.getIntExtra(EXTRA_CGB_FLAG, 0)

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        dualScreenEnabled = prefs.getBoolean(KEY_DUAL_SCREEN, false)
        inputProfileStore = InputProfileStore(prefs)
        val inputProfile = inputProfileStore.load()
        inputRouter = InputRouter(inputProfile)
        val cartEntry = storage.getCartById(cartId)
        activeRomSha256 = cartEntry?.romSha256.orEmpty()
        val globalScalingMode = prefs.getInt(KEY_SCALING_MODE, NativeEngine.SCALE_ASPECT)
        val globalCropAnchor = prefs.getInt(KEY_CROP_ANCHOR, NativeEngine.CROP_CENTER)
        val globalSavedShader = prefs.getString(KEY_SHADER_PRESET, DEFAULT_SHADER_PRESET).orEmpty()
        val effectiveDisplay = GameDisplaySettings.resolveEffective(
            cartOverride = cartEntry?.displayOverride,
            globalScalingMode = globalScalingMode,
            globalCropAnchor = globalCropAnchor,
            globalShaderKeyOrPath = globalSavedShader,
            isColor = (activeCgbFlag and 0x80) != 0,
            availablePresets = shaderPresets,
            librashaderLoaded = NativeEngine.nativeIsLibrashaderLoaded()
        )
        scalingMode = effectiveDisplay.scalingMode
        cropAnchor = effectiveDisplay.cropAnchor
        shaderPresetPath = effectiveDisplay.shaderPresetPath
        usingPerGameDisplayOverride = effectiveDisplay.isPerGameOverride
        rewindCadenceFrames = prefs.getInt(KEY_REWIND_CADENCE, 30)

        surfaceView = findViewById(R.id.gameSurface)
        touchControls = findViewById(R.id.touchControls)
        rewindOverlay = findViewById(R.id.rewindOverlay)
        guideOverlay = findViewById(R.id.guideOverlay)
        surfaceView.holder.addCallback(this)
        // Configuration callbacks can run before the decor has its rotated width.
        surfaceView.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (modalOpen && right - left != oldRight - oldLeft) {
                val gameDisplay = windowDisplayId(this)
                drawers.filter { windowDisplayId(it.context) == gameDisplay }.forEach(::sizeDrawer)
            }
        }

        configureReader(guideOverlay)
        guideOverlay.onRequestDismiss = { exitGuideOverlay() }
        for (overlay in listOf(guideOverlay, rewindOverlay)) {
            ViewCompat.setOnApplyWindowInsetsListener(overlay) { v, insets ->
                val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        }

        rewindOverlay.onConfirmSlot = { slotIndex ->
            val err = NativeEngine.nativeRewindCommit(slotIndex)
            if (err != null) {
                Toast.makeText(this, "Rewind failed: $err", Toast.LENGTH_LONG).show()
            }
            exitRewindOverlay()
        }
        rewindOverlay.onCancel = {
            exitRewindOverlay()
        }

        gameLayout = touchControls.parent as GameLayout
        touchStore = TouchLayoutStore(prefs)
        gameLayout.reload(touchStore)
        btnHudFastForward = findViewById<TouchShortcut>(R.id.btnHudFastForward)
        tvFastForwardBadge = findViewById(R.id.tvFastForwardBadge)
        tvFastForwardBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f
            setColor(0xCC1C1E26.toInt())
        }
        gameLayout.showControls(!hasGamepadConnected())
        touchControls.canPlay = ::canPlayTouch
        val rewind = findViewById<TouchShortcut>(R.id.btnHudRewind)
        for (button in listOf(btnHudFastForward, rewind)) {
            button.canPlay = ::canPlayTouch
            button.onTouchClick = { touchControls.feedback.shortcut(fromTouch = true) }
        }
        rewind.setOnClickListener {
            if (canPlayTouch() && it.isShown) openRewindOverlay()
        }

        touchControls.onInputMaskChanged = { mask ->
            inputRouter.onTouchMask(mask)
            pushCombinedInput()
        }

        btnHudFastForward.setOnClickListener {
            if (!canPlayTouch() || !it.isShown) return@setOnClickListener
            val active = inputRouter.toggleFastForward()
            syncFastForwardState(force = true)
            showFastForwardStatusToast(active)
        }

        findViewById<Button>(R.id.btnHudMenu).setOnClickListener {
            openQuickSettingsDialog()
        }

        val soPath = intent.getStringExtra(EXTRA_SO_PATH) ?: ""
        val romPath = intent.getStringExtra(EXTRA_ROM_PATH) ?: ""

        NativeEngine.nativeSetScalingMode(scalingMode)
        NativeEngine.nativeSetCropAnchor(cropAnchor)
        NativeEngine.nativeSetShaderPreset(shaderPresetPath)
        NativeEngine.nativeSetRewindCadence(rewindCadenceFrames)
        NativeEngine.nativeSetTurboHalfPeriodFrames(inputProfile.turboSpeed.halfPeriodFrames)
        NativeEngine.nativeSetFastForwardConfig(
            inputProfile.fastForwardSpeed.speedPercent,
            inputProfile.fastForwardAudio.nativeMode
        )
        NativeEngine.nativeSetFastForward(false)
        lastPushedFastForwardActive = false
        updateFastForwardUi(active = false)

        val loadErr = NativeEngine.nativeLoadCart(soPath, romPath, cartId)
        if (loadErr != null) {
            Toast.makeText(this, "Failed to load cart: $loadErr", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        cartLoaded = true

        val persistenceWarning = NativeEngine.nativeGetPersistenceWarning()
        persistenceWarning?.let { warning ->
            showPersistenceWarning(
                title = "Save Load Failed",
                message = "$warning\n\nAutomatic saving is disabled for this session so your existing save is protected."
            )
        }

        val chtText = storage.readCheatsForCart(cartId)
        NativeEngine.nativeLoadCheats(chtText)

        resumeSession = storage.resumeSession(cartId, cartEntry?.romSha256.orEmpty(), persistenceWarning == null)
        // A temporarily inaccessible Data folder must not erase a good checkpoint.
        if (persistenceWarning == null) {
            val fresh = savedInstanceState == null && intent.getBooleanExtra(EXTRA_START_FRESH, false)
            resumeSession.start(fresh, NativeEngine::nativeRestoreState)
                ?.let { showStatusToast(it, Toast.LENGTH_LONG) }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (guideActive) {
                    exitGuideOverlay()
                    return
                }
                if (rewindActive) {
                    exitRewindOverlay()
                    return
                }
                if (!cartLoaded) {
                    finish()
                    return
                }
                openQuickSettingsDialog()
            }
        })
    }

    private fun configureReader(reader: GuideOverlayView) {
        reader.onOpenGuide = { guide -> storage.openGuideReader(activeCartId, guide) }
        reader.onSavePosition = { guideId, pos ->
            val cartId = activeCartId
            try {
                guideExecutor.execute { storage.saveGuidePosition(cartId, guideId, pos) }
            } catch (_: Exception) {
                // Executor shut down during destroy
            }
        }
        reader.onPrefsChanged = { updated -> storage.guideReaderPrefs = updated }
        reader.onAttachGuideRequested = { openInGameGuideAttachPicker() }
    }

    private fun openLowerMap() {
        val screen = lowerScreen ?: return
        pausePanel?.dismiss()
        val hash = activeRomSha256
        screen.showMap(activeCartId, importProfile = {
            if (canUseCompanionMenu) {
                pauseForMenu()
                mapProfilePrompt(screen.context) { types ->
                    screen.closeMap()
                    pickMapProfile.launch(types)
                }.slideIn()
            }
        }) { storage.loadMapSource(hash, NativeEngine::nativeReadStageRom) }
    }

    // The system picker pauses this activity and tears down its presentation.
    private fun restoreMapAfterPicker() {
        reopenMap = !activityResumed
        if (activityResumed) openLowerMap()
    }

    private fun syncCompanion() {
        val target = if (activityResumed && dualScreenEnabled && cartLoaded && !exiting) companionDisplay() else null
        val current = lowerScreen
        if (current != null && current.isShowing && current.display.displayId == target?.displayId) return
        current?.dismiss()
        lowerScreen = null
        if (target == null) return

        try {
            val screen = GamePresentation(
                this, target,
                openMap = { if (canUseCompanionMenu) openLowerMap() },
                inputTarget = { touchEditor ?: drawers.lastOrNull { it.isShowing } ?: this },
                onAction = ::onCompanionAction
            )
            configureReader(screen.guide)
            screen.guide.onRequestDismiss = { screen.guide.closeOverlay() }
            screen.guide.onPrepareDialog = { dialog ->
                // A dialog (especially the search keyboard) can consume key-up.
                clearAllInput()
                screen.prepareDialog(dialog)
            }
            screen.setOnDismissListener {
                if (lowerScreen === screen) lowerScreen = null
            }
            screen.show()
            lowerScreen = screen
            updateCompanionMenu()
        } catch (_: WindowManager.InvalidDisplayException) {
            // The panel disconnected between enumeration and show().
        } catch (_: SecurityException) {
            // An OEM may restrict windows on the advertised secondary display.
        } catch (_: WindowManager.BadTokenException) {
            // The system refused this presentation. Keep using the primary window.
        }
    }

    private val canUseCompanionMenu: Boolean
        get() = cartLoaded && activityResumed && !exiting && !rewindActive && !guideActive &&
            touchEditor == null && !openingReader && drawers.all { it === pausePanel }

    private fun updateCompanionMenu() {
        lowerScreen?.updateMenu(
            cart = activeCartTitle,
            paused = pausePanel != null,
            touchVisible = touchControls.isShown,
            fastForward = formatFastForwardMenuLabel(),
            enabled = canUseCompanionMenu
        )
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (cartLoaded && resumeSession.enabled && !exiting) {
            checkpointHandler.postDelayed(periodicCheckpoint, CHECKPOINT_INTERVAL_MS)
        }
        if (dualScreenEnabled) {
            getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)
            syncCompanion()
            if (reopenMap) restoreMapAfterPicker()
        }
        enterImmersiveFullscreen()
        resumeIfAllowed()
    }

    override fun onPause() {
        activityResumed = false
        cancelPeriodicCheckpoint()
        if (dualScreenEnabled) {
            getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
            syncCompanion()
        }
        clearAllInput()
        if (guideActive && ::guideOverlay.isInitialized) {
            guideOverlay.saveCurrentPositionNow()
        }
        super.onPause()
        if (cartLoaded && !exiting) {
            lastPushedFastForwardActive = false
            NativeEngine.nativeSetFastForward(false)
            NativeEngine.nativeSetPaused(true)
            flushSavesAndNotify()
        }
    }

    private fun cancelPeriodicCheckpoint() {
        checkpointGeneration++
        checkpointHandler.removeCallbacks(periodicCheckpoint)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        lowerScreen?.guide?.onTrimMemory()
        if (::guideOverlay.isInitialized) {
            guideOverlay.onTrimMemory()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            clearAllInput()
        }
    }

    override fun onDestroy() {
        if (::inputManager.isInitialized) {
            inputManager.unregisterInputDeviceListener(inputDeviceListener)
        }
        if (::guideOverlay.isInitialized) {
            guideOverlay.destroy()
        }
        guideExecutor.shutdown()
        statusToast?.cancel()
        quickSaveExecutor.shutdown()
        touchEditor?.dismiss()
        drawers.toList().forEach { it.dismiss() }
        super.onDestroy()
        if (cartLoaded) {
            synchronized(exitLock) {
                cartLoaded = false
                NativeEngine.nativeUnloadCart()
            }
            NativeEngine.nativeGetLastSaveError()?.let { detail ->
                Toast.makeText(applicationContext, "Save failed on exit: $detail", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val frame = holder.surfaceFrame
        NativeEngine.nativeOnSurfaceChanged(holder.surface, frame.width(), frame.height())
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        NativeEngine.nativeOnSurfaceChanged(holder.surface, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        NativeEngine.nativeOnSurfaceDestroyed()
    }

    private fun pushCombinedInput(force: Boolean = false) {
        val drawerOpen = modalOpen
        val mask = inputRouter.gameplayInputMask(drawerOpen = drawerOpen)
        val turboMask = inputRouter.turboInputMask(drawerOpen = drawerOpen)
        val pulseMask = inputRouter.consumePendingPulseMask(drawerOpen = drawerOpen)
        if (force || mask != lastPushedInputMask) {
            lastPushedInputMask = mask
            NativeEngine.nativeSetInputMask(mask)
        }
        if (force || turboMask != lastPushedTurboMask) {
            lastPushedTurboMask = turboMask
            NativeEngine.nativeSetTurboMask(turboMask)
        }
        if (pulseMask != 0) {
            NativeEngine.nativePulseInputBits(pulseMask, SELECT_TAP_PULSE_FRAMES)
        }
        syncFastForwardState(force = force)
    }

    private fun syncFastForwardState(force: Boolean = false) {
        val drawerOpen = modalOpen
        val active = cartLoaded && activityResumed && !rewindActive && !guideActive &&
            inputRouter.isFastForwardActive(drawerOpen = drawerOpen)
        if (force || active != lastPushedFastForwardActive) {
            lastPushedFastForwardActive = active
            NativeEngine.nativeSetFastForward(active)
        }
        updateFastForwardUi(active)
    }

    private fun updateFastForwardUi(active: Boolean) {
        val profile = inputRouter.profile
        val showBadge = active && profile.showFastForwardIndicator && !rewindActive && !guideActive && !modalOpen
        if (showBadge) {
            tvFastForwardBadge.text = "» ${profile.fastForwardSpeed.badgeLabel}"
            tvFastForwardBadge.visibility = View.VISIBLE
        } else {
            tvFastForwardBadge.visibility = View.GONE
        }
        val hudColor = if (inputRouter.isFastForwardToggled) 0xFF95204B.toInt() else 0xFF393950.toInt()
        btnHudFastForward.backgroundTintList = ColorStateList.valueOf(hudColor)
        refreshFastForwardMenuLabel()
        updateCompanionMenu()
    }

    private fun formatFastForwardMenuLabel(): String {
        val speedLabel = inputRouter.profile.fastForwardSpeed.badgeLabel
        return if (inputRouter.isFastForwardToggled) {
            "Fast forward • ON ($speedLabel)"
        } else {
            "Fast forward • $speedLabel"
        }
    }

    private fun refreshFastForwardMenuLabel() {
        fastForwardMenuLabel?.text = formatFastForwardMenuLabel()
    }

    private fun showFastForwardStatusToast(active: Boolean) {
        val speedLabel = inputRouter.profile.fastForwardSpeed.badgeLabel
        showStatusToast(if (active) "Fast forward: $speedLabel" else "Fast forward: Off")
    }

    private fun applyProfileFastForwardConfig(profile: InputProfile) {
        NativeEngine.nativeSetFastForwardConfig(
            profile.fastForwardSpeed.speedPercent,
            profile.fastForwardAudio.nativeMode
        )
        syncFastForwardState(force = true)
    }

    private fun hasGamepadConnected(): Boolean =
        InputDevice.getDeviceIds().any { id ->
            InputDevice.getDevice(id)?.supportsSource(InputDevice.SOURCE_GAMEPAD) == true
        }

    private fun clearControllerInput() {
        inputRouter.resetController()
        pushCombinedInput(force = true)
    }

    private fun canPlayTouch() = cartLoaded && activityResumed && !exiting && !isFinishing &&
        !isDestroyed && !modalOpen && !rewindActive && !guideActive && touchControls.isShown

    private fun clearAllInput() {
        gameLayout.cancelInput()
        inputRouter.resetAll()
        pushCombinedInput(force = true)
    }

    private fun resumeIfAllowed() {
        if (!exiting && !isFinishing && !isDestroyed && inputRouter.canResume(
                cartLoaded = cartLoaded,
                activityResumed = activityResumed,
                drawerOpen = modalOpen
            )
        ) {
            syncFastForwardState(force = true)
            NativeEngine.nativeSetPaused(false)
        }
    }

    private fun isControllerSource(source: Int): Boolean =
        (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

    private fun trackControllerDevice(deviceId: Int, source: Int) {
        if (deviceId > 0 && isControllerSource(source)) {
            activeControllerDeviceIds.add(deviceId)
        }
    }

    private fun showStatusToast(message: String, length: Int = Toast.LENGTH_SHORT) {
        statusToast?.cancel()
        statusToast = Toast.makeText(this, message, length).also { it.show() }
    }

    private fun handleRewindToggle() {
        if (guideActive) return
        if (rewindActive) {
            exitRewindOverlay()
        } else if (!modalOpen) {
            openRewindOverlay()
        }
    }

    private fun handleGuideToggle() {
        if (rewindActive) return
        if (guideActive) {
            exitGuideOverlay()
        } else if (lowerScreen?.guide?.visibility == View.VISIBLE) {
            lowerScreen?.guide?.closeOverlay()
        } else if (!modalOpen) {
            openGuideOverlay()
        }
    }

    private fun handleHotkeyAction(action: HotkeyAction) {
        when (action) {
            HotkeyAction.OPEN_MENU -> {
                if (guideActive) {
                    exitGuideOverlay()
                }
                if (rewindActive) {
                    exitRewindOverlay()
                }
                if (!modalOpen) {
                    openQuickSettingsDialog()
                }
            }
            HotkeyAction.REWIND -> handleRewindToggle()
            HotkeyAction.QUICK_SAVE -> performQuickSave()
            HotkeyAction.CYCLE_SCALING -> cycleScalingMode()
            HotkeyAction.CYCLE_SHADER -> cycleShaderPreset()
            HotkeyAction.EXIT_GAME -> quitGame()
            HotkeyAction.FAST_FORWARD -> {
                if (!cartLoaded || rewindActive || guideActive || modalOpen) return
                val active = inputRouter.toggleFastForward()
                syncFastForwardState(force = true)
                showFastForwardStatusToast(active)
            }
            HotkeyAction.GUIDE -> handleGuideToggle()
        }
    }

    private fun performQuickSave() {
        if (!cartLoaded || rewindActive || guideActive || modalOpen) return
        if (!quickSaveInFlight.compareAndSet(false, true)) return

        val stateBytes = NativeEngine.nativeCaptureState()
        if (stateBytes == null) {
            quickSaveInFlight.set(false)
            showStatusToast("Quick save failed: could not capture state")
            return
        }
        val rgba = NativeEngine.nativeCaptureThumbnailRgba()
        val cartId = activeCartId
        try {
            quickSaveExecutor.execute {
                val ok = try {
                    val thumbPng = encodeThumbnailPng(rgba)
                    storage.writeStateSlot(cartId, QUICK_SAVE_SLOT, stateBytes, thumbPng)
                } finally {
                    quickSaveInFlight.set(false)
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        showStatusToast(
                            if (ok) "Quick saved to Slot $QUICK_SAVE_SLOT"
                            else "Failed to write Quick Save (Slot $QUICK_SAVE_SLOT)"
                        )
                    }
                }
            }
        } catch (_: Exception) {
            quickSaveInFlight.set(false)
        }
    }

    private fun cycleScalingMode() {
        if (!cartLoaded || rewindActive || guideActive || modalOpen) return
        scalingMode = DisplayCycle.nextScalingMode(scalingMode)
        normalizePreset()
        NativeEngine.nativeSetScalingMode(scalingMode)
        NativeEngine.nativeSetCropAnchor(cropAnchor)
        NativeEngine.nativeSetShaderPreset(shaderPresetPath)
        saveDisplayPrefs()
        showStatusToast("Scaling: ${DisplayCycle.scalingLabel(scalingMode)}")
    }

    private fun cycleShaderPreset() {
        if (!cartLoaded || rewindActive || guideActive || modalOpen) return
        if (!NativeEngine.nativeIsLibrashaderLoaded()) {
            showStatusToast("Shaders unavailable")
            return
        }
        val presets = compatiblePresets()
        val next = DisplayCycle.nextPreset(presets) { it.path == shaderPresetPath } ?: return
        shaderPresetPath = next.path
        NativeEngine.nativeSetShaderPreset(shaderPresetPath)
        saveDisplayPrefs()
        showStatusToast("Shader: ${next.label}")
    }

    private fun quitGame() {
        if (!cartLoaded || exiting) return
        exiting = true
        gameLayout.cancelInput()
        cancelPeriodicCheckpoint()
        NativeEngine.nativeSetPaused(true)
        inputRouter.clearFastForward()
        clearAllInput()
        if (rewindActive) exitRewindOverlay()
        if (guideActive) exitGuideOverlay()
        syncCompanion()
        drawers.forEach { it.window?.setDimAmount(0f) }
        AlertDialog.Builder(this).setMessage("Saving and closing…").slideIn(allowBack = false)
        val session = resumeSession
        val id = activeCartId
        val canCopy = NativeEngine.nativeGetPersistenceWarning() == null
        quickSaveExecutor.execute {
            var committed = false
            // A queued exit must never capture a different cart after activity teardown.
            val failure = synchronized(exitLock) {
                if (!cartLoaded) return@execute
                session.quit(
                    { NativeEngine.nativeFlushSaves().also { committed = it } },
                    NativeEngine::nativeCaptureState
                )
            }
            // Wait outside the engine lock. A failed external copy cannot invalidate local progress.
            val copy = if (committed && canCopy) storage.enqueueSaveCopy(id)?.join() else null
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val resultIntent = android.content.Intent()
                if (copy?.conflict != null) {
                    resultIntent.putExtra(EXTRA_SAVE_CONFLICT_CART_ID, id)
                } else if (copy?.failed == true) {
                    showCopyWarning()
                }
                failure?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
                setResult(RESULT_OK, resultIntent)
                finish()
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        touchEditor?.dispatchKeyEvent(event) ?: lowerScreen?.activeDialog?.dispatchKeyEvent(event) ?: super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        touchEditor?.dispatchGenericMotionEvent(event) ?: lowerScreen?.activeDialog?.dispatchGenericMotionEvent(event) ?: super.dispatchGenericMotionEvent(event)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        trackControllerDevice(event.deviceId, event.source)
        val result = inputRouter.onKeyEvent(keyCode, down = true, repeatCount = event.repeatCount)

        if (result.triggeredHotkeys.isNotEmpty()) {
            result.triggeredHotkeys.forEach(::handleHotkeyAction)
            if (result.fastForwardToggled && !rewindActive && !guideActive && !modalOpen) {
                showFastForwardStatusToast(inputRouter.isFastForwardToggled)
            }
            pushCombinedInput()
            return true
        }

        if (guideActive) {
            result.guideNavActions.forEach { guideOverlay.handleNavAction(it) }
            syncFastForwardState()
            return true
        }

        if (rewindActive) {
            if (result.rewindStep != 0) rewindOverlay.stepSelection(result.rewindStep)
            if (result.rewindConfirm) rewindOverlay.confirmSelection()
            if (result.rewindCancel) exitRewindOverlay()
            syncFastForwardState()
            return true
        }

        if (result.fastForwardToggled && !modalOpen) {
            showFastForwardStatusToast(inputRouter.isFastForwardToggled)
        }

        if (result.consumed) {
            if ((event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (event.source and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD
            ) {
                if (inputRouter.gameplayInputMask() != 0 || inputRouter.turboInputMask() != 0) {
                    gameLayout.showControls(false)
                }
            }
            pushCombinedInput()
            return true
        }
        syncFastForwardState()
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        trackControllerDevice(event.deviceId, event.source)
        val result = inputRouter.onKeyEvent(keyCode, down = false, repeatCount = event.repeatCount)
        if (guideActive) {
            syncFastForwardState()
            return true
        }
        if (rewindActive) {
            syncFastForwardState()
            return true
        }
        pushCombinedInput()
        if (result.consumed) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (isControllerSource(event.source)) {
            trackControllerDevice(event.deviceId, event.source)
            val result = inputRouter.onMotionAxes(
                hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X),
                hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y),
                stickX = event.getAxisValue(MotionEvent.AXIS_X),
                stickY = event.getAxisValue(MotionEvent.AXIS_Y),
                lTrigger = event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                brake = event.getAxisValue(MotionEvent.AXIS_BRAKE),
                rTrigger = event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                gas = event.getAxisValue(MotionEvent.AXIS_GAS)
            )

            if (result.triggeredHotkeys.isNotEmpty()) {
                result.triggeredHotkeys.forEach(::handleHotkeyAction)
                if (result.fastForwardToggled && !rewindActive && !guideActive && !modalOpen) {
                    showFastForwardStatusToast(inputRouter.isFastForwardToggled)
                }
                pushCombinedInput()
                return true
            }
            if (guideActive) {
                result.guideNavActions.forEach { guideOverlay.handleNavAction(it) }
                guideOverlay.setContinuousVerticalScroll(inputRouter.currentGuideVerticalDirection)
                syncFastForwardState()
                return true
            }
            if (rewindActive) {
                if (result.rewindStep != 0) {
                    rewindOverlay.stepSelection(result.rewindStep)
                }
                syncFastForwardState()
                return true
            }

            if (result.fastForwardToggled && !modalOpen) {
                showFastForwardStatusToast(inputRouter.isFastForwardToggled)
            }

            if (inputRouter.gameplayInputMask() != 0 || inputRouter.turboInputMask() != 0) {
                gameLayout.showControls(false)
            }
            pushCombinedInput()
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private fun openRewindOverlay() {
        if (!cartLoaded || rewindActive) return
        gameLayout.cancelInput()
        // Block game input and pause emulation/audio while capturing the "Now" card.
        lastPushedInputMask = 0
        lastPushedTurboMask = 0
        lastPushedFastForwardActive = false
        NativeEngine.nativeSetInputMask(0)
        NativeEngine.nativeSetTurboMask(0)
        NativeEngine.nativeSetFastForward(false)

        val count = NativeEngine.nativeRewindEnter()
        if (count <= 0) {
            Toast.makeText(this, "No rewind history yet", Toast.LENGTH_SHORT).show()
            pushCombinedInput(force = true)
            resumeIfAllowed()
            return
        }

        val slots = ArrayList<RewindOverlayView.RewindSlot>(count)
        for (i in 0 until count) {
            val raw = NativeEngine.nativeRewindGetEntryThumbRgb565(i) ?: continue
            val ts = NativeEngine.nativeRewindGetEntryTimestampMs(i)
            slots.add(
                RewindOverlayView.RewindSlot(
                    index = i,
                    timestampMs = ts,
                    bitmap = RewindOverlayView.decodeRgb565Bitmap(raw)
                )
            )
        }
        if (slots.isEmpty()) {
            pushCombinedInput(force = true)
            resumeIfAllowed()
            return
        }
        inputRouter.onOverlayEntered()
        pushCombinedInput(force = true)
        rewindOverlay.openWithSlots(slots)
        rewindOverlay.startAnimation(android.view.animation.AnimationUtils.loadAnimation(this, R.anim.slide_in))
    }

    private fun exitRewindOverlay() {
        if (!rewindActive) return
        inputRouter.onOverlayExited()
        rewindOverlay.closeOverlay()
        pushCombinedInput(force = true)
        resumeIfAllowed()
    }

    private fun openGuideOverlay(explicitGuideId: String? = null, offerAttachWhenEmpty: Boolean = false) {
        if (!cartLoaded || guideActive || rewindActive) return
        // A touch reader is independent of the modal, controller-driven overlay.
        val lower = lowerScreen
        if (lower == null) {
            openingReader = true
            gameLayout.cancelInput()
            lastPushedInputMask = 0
            lastPushedTurboMask = 0
            lastPushedFastForwardActive = false
            NativeEngine.nativeSetInputMask(0)
            NativeEngine.nativeSetTurboMask(0)
            NativeEngine.nativeSetFastForward(false)
            NativeEngine.nativeSetPaused(true)
        }
        val token = guideOpenToken.incrementAndGet()
        val cartId = activeCartId
        guideExecutor.execute {
            val library = storage.loadCartGuideLibrary(cartId)
            val readerPrefs = storage.guideReaderPrefs
            runOnUiThread {
                if (isFinishing || isDestroyed || exiting || token != guideOpenToken.get()) return@runOnUiThread
                if (lower == null) openingReader = false
                if (lower != null && lower !== lowerScreen) return@runOnUiThread
                if (library.guides.isEmpty()) {
                    if (offerAttachWhenEmpty) {
                        openInGameGuideAttachPicker()
                    } else {
                        showStatusToast(getString(R.string.guide_none_attached_toast), Toast.LENGTH_LONG)
                        pushCombinedInput(force = true)
                        resumeIfAllowed()
                    }
                    return@runOnUiThread
                }
                if (lower != null) {
                    lower.closeMap()
                    lower.guide.openWithLibrary(library, readerPrefs, explicitGuideId)
                    return@runOnUiThread
                }
                inputRouter.onGuideOverlayEntered()
                pushCombinedInput(force = true)
                guideOverlay.openWithLibrary(library, readerPrefs, explicitGuideId)
                guideOverlay.startAnimation(
                    android.view.animation.AnimationUtils.loadAnimation(this, R.anim.slide_in)
                )
            }
        }
    }

    private fun exitGuideOverlay() {
        if (!guideActive) return
        guideOpenToken.incrementAndGet()
        inputRouter.onGuideOverlayExited()
        guideOverlay.closeOverlay()
        pushCombinedInput(force = true)
        enterImmersiveFullscreen()
        resumeIfAllowed()
    }

    private fun openInGameGuideAttachPicker() {
        val lower = lowerScreen
        val token = guideOpenToken.incrementAndGet()
        guideExecutor.execute {
            val safFiles = storage.listSafGuideFiles()
            runOnUiThread {
                if (isFinishing || isDestroyed || exiting || token != guideOpenToken.get()) return@runOnUiThread
                if (lower != null && lower !== lowerScreen) return@runOnUiThread
                if (safFiles.isEmpty()) {
                    pickInGameGuideFile.launch(arrayOf("text/plain", "text/html", "application/xhtml+xml", "*/*"))
                    return@runOnUiThread
                }
                val labels = Array(safFiles.size + 1) { i ->
                    if (i < safFiles.size) "guides/${safFiles[i].name}"
                    else getString(R.string.game_settings_cheats_browse_device)
                }
                if (lower != null) pauseForMenu()
                AlertDialog.Builder(lower?.context ?: this)
                    .setTitle(R.string.game_settings_guides_pick_title)
                    .setItems(labels) { _, which ->
                        if (which < safFiles.size) {
                            val chosen = safFiles[which]
                            attachInGameGuideUri(chosen.uri, chosen.name)
                        } else {
                            pickInGameGuideFile.launch(arrayOf("text/plain", "text/html", "application/xhtml+xml", "*/*"))
                        }
                    }
                    .setNegativeButton(R.string.game_settings_cancel, null)
                    .slideIn()
            }
        }
    }

    private fun attachInGameGuideUri(uri: Uri, displayName: String) {
        val cartId = activeCartId
        if (lowerScreen != null) pauseForMenu()
        val progress = AlertDialog.Builder(this)
            .setTitle(R.string.game_settings_guides_importing_title)
            .setMessage(getString(R.string.game_settings_guides_importing_message, displayName))
            .slideIn(allowBack = false)
        guideExecutor.execute {
            val result = storage.attachGuideFromUri(cartId, uri, displayName)
            val refreshed = if (result.isSuccess) storage.loadCartGuideLibrary(cartId) else null
            runOnUiThread {
                if (progress.isShowing) progress.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { attached ->
                    showStatusToast(getString(R.string.game_settings_guides_attached_toast, attached.title))
                    if (refreshed != null) {
                        if (guideActive) {
                            guideOverlay.updateLibrary(refreshed, openGuideId = attached.id)
                        } else if (lowerScreen?.guide?.visibility == View.VISIBLE) {
                            lowerScreen?.guide?.updateLibrary(refreshed, openGuideId = attached.id)
                        } else {
                            openGuideOverlay(explicitGuideId = attached.id)
                        }
                    }
                }.onFailure { err ->
                    showStatusToast(err.message ?: getString(R.string.game_settings_guides_import_failed), Toast.LENGTH_LONG)
                }
            }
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

    private fun AlertDialog.Builder.slideIn(allowBack: Boolean = true): AlertDialog {
        val dialog = setCancelable(allowBack).create()
        val lower = lowerScreen?.takeIf { it.display.displayId == windowDisplayId(dialog.context) }
        if (lower != null) {
            lower.attachDialog(dialog)
        } else {
            dialog.window?.apply {
                setGravity(android.view.Gravity.RIGHT)
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(getColor(R.color.paper)))
                setWindowAnimations(R.style.DrawerMotion)
            }
        }
        dialog.setOnKeyListener { d, key, event ->
            if (key != KeyEvent.KEYCODE_BUTTON_B || !allowBack) false else {
                if (event.action == KeyEvent.ACTION_UP) d.cancel()
                true
            }
        }
        drawers.add(dialog)
        gameLayout.cancelInput()
        syncFastForwardState()
        dialog.setOnDismissListener {
            drawers.remove(dialog)
            lower?.forgetDialog(dialog)
            if (pausePanel === dialog) pausePanel = null
            updateCompanionMenu()
            if (!modalOpen && !isFinishing && !isDestroyed) {
                fastForwardMenuLabel = null
                enterImmersiveFullscreen()
                resumeIfAllowed()
                syncFastForwardState()
            }
        }
        dialog.show()
        // A load warning can open during onCreate, before the activity has a width.
        if (lower == null) window.decorView.doOnLayout { sizeDrawer(dialog) }
        return dialog
    }

    private fun sizeDrawer(dialog: AlertDialog) {
        val width = window.decorView.width
        val maxWidth = (360 * resources.displayMetrics.density).toInt()
        dialog.window?.setLayout(minOf(maxWidth, (width * .92f).toInt()), -1)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (dualScreenEnabled) syncCompanion()
    }

    private fun openQuickSettingsDialog() {
        if (modalOpen || !cartLoaded || rewindActive || guideActive) return
        pauseForMenu()
        val menu = PanelMenu(this)
        lateinit var panel: AlertDialog
        for (section in GameMenuAction.sections) {
            menu.section(section.title)
            for (action in section.actions) {
                val label = when (action) {
                    GameMenuAction.FAST_FORWARD -> formatFastForwardMenuLabel()
                    GameMenuAction.COVER -> getString(R.string.capture_cover_art_menu_item)
                    GameMenuAction.TOUCH -> if (touchControls.isShown) "Hide controls" else action.label
                    else -> action.label
                }
                val row = menu.action(action.icon, label, navigates = action.opensDialog) {
                    if (lowerScreen?.activeDialog == null) performMenuAction(action, this, panel)
                }
                if (action == GameMenuAction.FAST_FORWARD) fastForwardMenuLabel = row.title
            }
        }
        panel = AlertDialog.Builder(this)
            .setTitle(if (NativeEngine.nativeIsInterpreterFallbackActive()) "Paused • Interpreter fallback" else "Paused")
            .setView(menu)
            .slideIn()
        pausePanel = panel
        updateCompanionMenu()
        flushSavesAsync()
    }

    private fun pauseForMenu() {
        clearAllInput()
        lastPushedFastForwardActive = false
        NativeEngine.nativeSetFastForward(false)
        NativeEngine.nativeSetPaused(true)
    }

    private fun onCompanionAction(action: GameMenuAction) {
        val screen = lowerScreen ?: return
        if (!canUseCompanionMenu) return
        if (action == GameMenuAction.PAUSE && pausePanel == null) {
            openQuickSettingsDialog()
            return
        }
        val modal = action.opensDialog
        if (modal && pausePanel == null) pauseForMenu()
        performMenuAction(action, screen.context, pausePanel)
        // Some actions only show a message (e.g. a cart with no cheats).
        if (modal && !modalOpen) resumeIfAllowed()
        updateCompanionMenu()
    }

    private fun performMenuAction(action: GameMenuAction, host: Context, panel: AlertDialog?) {
        when (action) {
            GameMenuAction.PAUSE -> panel?.dismiss()
            GameMenuAction.FAST_FORWARD -> openFastForwardDialog(host)
            GameMenuAction.DISPLAY -> openDisplay(host)
            GameMenuAction.CONTROLS -> openControlsDialog(host)
            GameMenuAction.EDIT_TOUCH -> openTouchEditor()
            GameMenuAction.REWIND -> {
                panel?.dismiss()
                openRewindOverlay()
            }
            GameMenuAction.GUIDE -> {
                panel?.dismiss()
                if (lowerScreen?.guide?.visibility != View.VISIBLE) openGuideOverlay(offerAttachWhenEmpty = true)
            }
            GameMenuAction.SAVE, GameMenuAction.LOAD -> openStateSlotDialog(host, action == GameMenuAction.SAVE)
            GameMenuAction.CHEATS -> openCheatsDialog(host)
            GameMenuAction.COVER -> openCaptureCoverArtDialog(host)
            GameMenuAction.TOUCH -> {
                gameLayout.showControls(!touchControls.isShown)
                panel?.dismiss()
            }
            GameMenuAction.EXIT -> AlertDialog.Builder(host)
                .setTitle(R.string.exit_confirm_title)
                .setMessage(
                    if (storage.autoResumeEnabled && NativeEngine.nativeGetPersistenceWarning() == null)
                        "Save your place and return to the library?"
                    else getString(R.string.exit_confirm_message)
                )
                .setPositiveButton(R.string.exit_confirm_positive) { _, _ -> quitGame() }
                .setNegativeButton("Cancel", null)
                .slideIn()
        }
    }

    private fun compatiblePresets(): List<ShaderPresetEntry> =
        GameDisplaySettings.compatiblePresets(shaderPresets, scalingMode)

    private fun normalizePreset() {
        shaderPresetPath = GameDisplaySettings.normalizePreset(
            savedKeyOrPath = shaderPresetPath,
            scalingMode = scalingMode,
            isColor = (activeCgbFlag and 0x80) != 0,
            availablePresets = shaderPresets,
            librashaderLoaded = NativeEngine.nativeIsLibrashaderLoaded()
        ).path
    }

    private fun openDisplay(host: Context) {
        val density = host.resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val container = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val helperNote = TextView(host).apply {
            textSize = 12.5f
            setTextColor(0xff4b4e5c.toInt())
            setPadding(0, (2 * density).toInt(), 0, (8 * density).toInt())
        }
        fun updateHelperNote() {
            helperNote.text = if (usingPerGameDisplayOverride) {
                "Changes save only for this game."
            } else {
                "Changes apply globally to games without custom display settings."
            }
        }
        updateHelperNote()

        val builder = DisplaySettingsViewBuilder(
            context = host,
            isColor = (activeCgbFlag and 0x80) != 0,
            availablePresets = shaderPresets,
            librashaderLoaded = NativeEngine.nativeIsLibrashaderLoaded(),
            librashaderStatus = NativeEngine.nativeGetLibrashaderStatus(),
            lastShaderError = NativeEngine.nativeGetLastShaderError(),
            initialScalingMode = scalingMode,
            initialCropAnchor = cropAnchor,
            initialShaderPresetPath = shaderPresetPath,
            onChanged = { mode, anchor, presetPath ->
                scalingMode = mode
                cropAnchor = anchor
                shaderPresetPath = presetPath
                NativeEngine.nativeSetScalingMode(scalingMode)
                NativeEngine.nativeSetCropAnchor(cropAnchor)
                NativeEngine.nativeSetShaderPreset(shaderPresetPath)
                saveDisplayPrefs()
            }
        )

        val overrideCheckBox = CheckBox(host).apply {
            text = "Override display settings for this game"
            textSize = 15f
            minHeight = (48 * density).toInt()
            isChecked = usingPerGameDisplayOverride
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) {
                    usingPerGameDisplayOverride = true
                    updateHelperNote()
                    saveDisplayPrefs()
                } else {
                    usingPerGameDisplayOverride = false
                    updateHelperNote()
                    runCatching { storage.updateCartDisplayOverride(activeCartId, null) }
                    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                    val globalEffective = GameDisplaySettings.resolveEffective(
                        cartOverride = null,
                        globalScalingMode = prefs.getInt(KEY_SCALING_MODE, NativeEngine.SCALE_ASPECT),
                        globalCropAnchor = prefs.getInt(KEY_CROP_ANCHOR, NativeEngine.CROP_CENTER),
                        globalShaderKeyOrPath = prefs.getString(KEY_SHADER_PRESET, DEFAULT_SHADER_PRESET).orEmpty(),
                        isColor = (activeCgbFlag and 0x80) != 0,
                        availablePresets = shaderPresets,
                        librashaderLoaded = NativeEngine.nativeIsLibrashaderLoaded()
                    )
                    scalingMode = globalEffective.scalingMode
                    cropAnchor = globalEffective.cropAnchor
                    shaderPresetPath = globalEffective.shaderPresetPath
                    NativeEngine.nativeSetScalingMode(scalingMode)
                    NativeEngine.nativeSetCropAnchor(cropAnchor)
                    NativeEngine.nativeSetShaderPreset(shaderPresetPath)
                    builder.updateSelection(scalingMode, cropAnchor, shaderPresetPath)
                }
            }
        }

        container.addView(overrideCheckBox)
        container.addView(helperNote)
        container.addView(builder.buildView())

        AlertDialog.Builder(host).setTitle(R.string.game_settings_display_title)
            .setView(ScrollView(host).apply { addView(container) })
            .setPositiveButton("Done", null).slideIn()
    }

    private fun openFastForwardDialog(host: Context) {
        FastForwardSettingsController(
            context = host,
            store = inputProfileStore,
            showDialog = { builder -> builder.slideIn() },
            isFastForwardActive = { inputRouter.isFastForwardToggled },
            onToggleFastForward = {
                val active = inputRouter.toggleFastForward()
                syncFastForwardState(force = true)
                active
            },
            onProfileChanged = { updated ->
                inputRouter.updateProfile(updated)
                applyProfileFastForwardConfig(updated)
            }
        ).open()
    }

    private fun openTouchEditor() {
        if (touchEditor != null) return
        pauseForMenu()
        val dialog = TouchEditorDialog(this, touchStore) { gameLayout.reload(touchStore) }
        touchEditor = dialog
        updateCompanionMenu()
        dialog.setOnDismissListener {
            touchEditor = null
            gameLayout.cancelInput()
            updateCompanionMenu()
            if (!modalOpen) resumeIfAllowed()
        }
        dialog.show()
    }

    private fun openControlsDialog(host: Context) {
        ControlsSettingsController(
            context = host,
            touchStore = touchStore,
            editTouchLayout = ::openTouchEditor,
            onHapticsChanged = { touchControls.feedback.enabled = it },
            store = inputProfileStore,
            showDialog = { builder -> builder.slideIn() },
            onProfileChanged = { updated ->
                inputRouter.updateProfile(updated)
                NativeEngine.nativeSetTurboHalfPeriodFrames(updated.turboSpeed.halfPeriodFrames)
                applyProfileFastForwardConfig(updated)
                pushCombinedInput(force = true)
            }
        ).open()
    }

    private fun openStateSlotDialog(host: Context, isSave: Boolean) {
        val menu = PanelMenu(host)
        lateinit var dialog: AlertDialog
        val icon = if (isSave) R.drawable.ic_save else R.drawable.ic_load
        repeat(10) { slot ->
            val occupied = storage.hasStateSlot(activeCartId, slot)
            val label = if (slot == QUICK_SAVE_SLOT) "Slot $slot • Quick save" else "Slot $slot"
            menu.action(icon, label, if (occupied) "Saved" else "Empty", navigates = false) {
                useStateSlot(slot, isSave)
                dialog.dismiss()
            }
        }
        dialog = AlertDialog.Builder(host)
            .setTitle(if (isSave) "Save state" else "Load state")
            .setView(menu)
            .setNegativeButton("Cancel", null)
            .slideIn()
    }

    private fun useStateSlot(slot: Int, isSave: Boolean) {
        if (isSave) {
            val stateBytes = NativeEngine.nativeCaptureState()
            if (stateBytes == null) {
                Toast.makeText(this, "Failed to capture state", Toast.LENGTH_SHORT).show()
                return
            }
            val thumbPng = encodeThumbnailPng(NativeEngine.nativeCaptureThumbnailRgba())
            val ok = storage.writeStateSlot(activeCartId, slot, stateBytes, thumbPng)
            Toast.makeText(
                this,
                if (ok) "Saved to Slot $slot" else "Failed to write Slot $slot",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            val stateBytes = storage.readStateSlot(activeCartId, slot)
            if (stateBytes == null) {
                Toast.makeText(this, "Slot $slot is empty", Toast.LENGTH_SHORT).show()
                return
            }
            val err = NativeEngine.nativeRestoreState(stateBytes)
            if (err != null) {
                Toast.makeText(this, "Load failed: $err", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Loaded Slot $slot", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun encodeThumbnailPng(rgba: ByteArray?): ByteArray? {
        if (rgba == null || rgba.size != 160 * 144 * 4) return null
        return runCatching {
            val bmp = Bitmap.createBitmap(160, 144, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        }.getOrNull()
    }

    private fun openCaptureCoverArtDialog(host: Context) {
        if (!cartLoaded) return
        val rgba = NativeEngine.nativeCaptureThumbnailRgba()
        if (rgba == null) {
            Toast.makeText(
                this,
                getString(R.string.capture_cover_art_error, "No video frame available yet"),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val prepared = CartArtworkProcessor.prepareFromRgbaFrame(rgba).getOrElse { err ->
            Toast.makeText(
                this,
                getString(R.string.capture_cover_art_error, err.message ?: "Failed to prepare screenshot"),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        CaptureCoverArtDialog(
            context = host,
            seedKey = activeCartId,
            cartTitle = activeCartTitle,
            isColor = (activeCgbFlag and 0x80) != 0,
            capturedArtwork = prepared,
            initialFitMode = ArtworkFitMode.FIT,
            showDialog = { builder -> builder.slideIn() },
            onSave = { fitMode ->
                val result = runCatching {
                    storage.updateCartCustomization(
                        cartId = activeCartId,
                        customTitle = null,
                        artworkChange = ArtworkChange.Replace(prepared.pngBytes, fitMode)
                    )
                }
                val saved = result.getOrNull()
                if (saved != null) {
                    Toast.makeText(this, R.string.capture_cover_art_saved, Toast.LENGTH_SHORT).show()
                } else {
                    val reason = result.exceptionOrNull()?.message
                        ?: "Cartridge not found in library"
                    Toast.makeText(
                        this,
                        getString(R.string.capture_cover_art_error, reason),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        ).open()
    }

    private fun openCheatsDialog(host: Context) {
        val count = NativeEngine.nativeGetCheatCount()
        if (count == 0) {
            Toast.makeText(
                this,
                "No cheats imported for this game. Hold cartridge or press Select on the shelf to import a .cht file.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val labels = Array(count) { i ->
            val desc = NativeEngine.nativeGetCheatDesc(i)
            val isGg = NativeEngine.nativeIsCheatGameGenie(i)
            if (isGg) "$desc [ROM Patch]" else desc
        }
        val checked = BooleanArray(count) { i -> NativeEngine.nativeIsCheatEnabled(i) }
        val builder = AlertDialog.Builder(host)
            .setTitle("Cheats • $activeCartTitle")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val interp = NativeEngine.nativeSetCheatEnabled(which, isChecked)
                if (interp && isChecked) {
                    Toast.makeText(
                        this,
                        "Game Genie ROM code patch enabled [Interpreter Fallback]",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setPositiveButton("Done", null)

        val hasAnyGameGenie = (0 until count).any { i -> NativeEngine.nativeIsCheatGameGenie(i) }
        if (hasAnyGameGenie) {
            builder.setNeutralButton("Bake & Recompile") { _, _ ->
                if (!NativeEngine.nativeHasEnabledGameGenieCheats()) {
                    Toast.makeText(
                        this,
                        "Enable at least one Game Genie cheat first",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    bakeGameGenieAndRecompile()
                }
            }
        }
        builder.slideIn()
    }

    private fun bakeGameGenieAndRecompile() {
        if (!cartLoaded) return
        NativeEngine.nativeSetPaused(true)
        flushSavesAndNotify()

        val pad = (20 * resources.displayMetrics.density).toInt()
        val statusView = TextView(this).apply {
            text = "Baking Game Genie ROM patches..."
            textSize = 14f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(ProgressBar(this@GameActivity))
            addView(statusView)
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Bake ROM Patches & Recompile")
            .setView(box)
            .slideIn(allowBack = false)

        val sourceCartId = activeCartId
        Thread {
            val result = runCatching {
                val headersDir = storage.extractBundledCompilerHeaders()
                val workDir = File(cacheDir, "compiler_work").apply { mkdirs() }
                val tmpSo = File(workDir, "patched_${System.currentTimeMillis()}.so")
                val tmpRom = File(workDir, "patched_${System.currentTimeMillis()}.gb")
                val patchedId = if (sourceCartId.endsWith("_patched")) sourceCartId else "${sourceCartId}_patched"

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
                    romPath = "",
                    outputSoPath = tmpSo.absolutePath,
                    outputRomPath = tmpRom.absolutePath,
                    cartId = patchedId,
                    headerRootDir = headersDir.absolutePath,
                    nativeLibDir = applicationInfo.nativeLibraryDir,
                    workDir = workDir.absolutePath,
                    backend = NativeEngine.COMPILER_BACKEND_AUTO,
                    bakeActiveGameGenie = true,
                    progressListener = listener
                )
                val meta = JSONObject(jsonStr)
                if (!meta.optBoolean("ok", false)) {
                    tmpSo.delete()
                    tmpRom.delete()
                    error(meta.optString("error", "Patch bake recompile failed"))
                }
                val entry = storage.installCompiledCart(meta, tmpSo, tmpRom)
                val customizedEntry = runCatching {
                    storage.copyCartCustomization(
                        fromCartId = sourceCartId,
                        toCartId = entry.cartId,
                        patchedTitle = true
                    )
                }.getOrNull() ?: entry
                Pair(customizedEntry, meta)
            }

            runOnUiThread {
                if (progressDialog.isShowing) {
                    progressDialog.dismiss()
                }
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { (entry, meta) ->
                    checkpointGeneration++
                    val loadErr = synchronized(exitLock) {
                        NativeEngine.nativeLoadCart(entry.soPath, entry.romPath, entry.cartId)
                    }
                    if (loadErr != null) {
                        // nativeLoadCart already unloaded the previous cart.
                        cartLoaded = false
                        Toast.makeText(this, "Reload failed: $loadErr", Toast.LENGTH_LONG).show()
                        finish()
                    } else {
                        resumeSession = storage.resumeSession(
                            entry.cartId, entry.romSha256, NativeEngine.nativeGetPersistenceWarning() == null
                        )
                        resumeSession.start(fresh = true, restore = NativeEngine::nativeRestoreState)
                        lowerScreen?.closeMap()
                        lowerScreen?.guide?.closeOverlay()
                        activeCartId = entry.cartId
                        activeRomSha256 = entry.romSha256
                        activeCartTitle = entry.title
                        activeCgbFlag = entry.cgbFlag
                        usingPerGameDisplayOverride = entry.displayOverride != null
                        inputRouter.clearFastForward()
                        syncFastForwardState(force = true)
                        val patches = meta.optInt("patches_applied", 0)
                        val ms = meta.optLong("elapsed_ms", 0L)
                        Toast.makeText(
                            this,
                            "Baked $patches ROM patch(es) in ${ms}ms — running natively!",
                            Toast.LENGTH_LONG
                        ).show()
                        NativeEngine.nativeSetPaused(true)
                    }
                }.onFailure { err ->
                    Toast.makeText(this, "Recompile failed: ${err.message}", Toast.LENGTH_LONG).show()
                    NativeEngine.nativeSetPaused(true)
                }
            }
        }.start()
    }

    private fun showCopyWarning() {
        Toast.makeText(applicationContext,
            "Local save kept. Review Save copies in Library → Folders.", Toast.LENGTH_LONG).show()
    }

    // Serialize the battery fingerprint and exact paused frame with periodic
    // saves. Finish the private commit before Android can stop this activity.
    private fun flushAndCheckpoint(): Boolean {
        if (!NativeEngine.nativeFlushSaves()) return false
        resumeSession.checkpoint(NativeEngine::nativeCaptureState)?.let { warning ->
            runOnUiThread {
                if (!isDestroyed && !exiting) showStatusToast(warning, Toast.LENGTH_LONG)
            }
        }
        return true
    }

    private fun flushSavesAndNotify() {
        val ok = synchronized(exitLock) { flushAndCheckpoint() }
        if (!ok) {
            val detail = NativeEngine.nativeGetLastSaveError() ?: "Could not write save data."
            Toast.makeText(this, "Save failed: $detail", Toast.LENGTH_LONG).show()
        } else if (NativeEngine.nativeGetPersistenceWarning() == null) {
            storage.enqueueSaveCopy(activeCartId)?.thenAccept { result ->
                if (result.failed) runOnUiThread { if (!isDestroyed && !exiting) showCopyWarning() }
            }
        }
    }

    private fun flushSavesAsync() {
        val id = activeCartId
        val generation = checkpointGeneration
        try {
            quickSaveExecutor.execute {
                val ok = synchronized(exitLock) {
                    if (!cartLoaded || exiting || generation != checkpointGeneration) return@execute
                    flushAndCheckpoint()
                }
                if (!ok) {
                    val detail = NativeEngine.nativeGetLastSaveError() ?: "Could not write save data."
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) {
                            Toast.makeText(this, "Save failed: $detail", Toast.LENGTH_LONG).show()
                        }
                    }
                } else if (NativeEngine.nativeGetPersistenceWarning() == null) {
                    storage.enqueueSaveCopy(id)?.thenAccept { result ->
                        if (result.failed) runOnUiThread { if (!isDestroyed && !exiting) showCopyWarning() }
                    }
                }
            }
        } catch (_: Exception) {
            // Executor already shut down during activity teardown; onDestroy performs final flush.
        }
    }

    private fun showPersistenceWarning(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .slideIn()
    }

    private fun saveDisplayPrefs() {
        val presetKey = shaderPresets.firstOrNull { it.path == shaderPresetPath }?.key ?: shaderPresetPath
        if (usingPerGameDisplayOverride) {
            runCatching {
                storage.updateCartDisplayOverride(
                    activeCartId,
                    GameDisplayOverride(
                        scalingMode = scalingMode,
                        cropAnchor = cropAnchor,
                        shaderPresetKey = presetKey
                    )
                )
            }
        } else {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putInt(KEY_SCALING_MODE, scalingMode)
                .putInt(KEY_CROP_ANCHOR, cropAnchor)
                .putString(KEY_SHADER_PRESET, presetKey)
                .apply()
        }
    }

    private fun enterImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

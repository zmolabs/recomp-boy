package com.recompboy.nativebridge

import android.view.Surface
import com.recompboy.storage.SafStorageBridge

object NativeEngine {
    init {
        // Load libgbrt.so and libtcc.so first so their symbols are visible in the app linker
        // namespace when recomp_shell and dynamically loaded cart .so modules resolve them.
        System.loadLibrary("gbrt")
        System.loadLibrary("tcc")
        System.loadLibrary("recomp_shell")
    }

    // Active-HIGH joypad bitmask (matches core/include/recomp_gbrt_bridge.h)
    const val INPUT_RIGHT = 1 shl 0
    const val INPUT_LEFT = 1 shl 1
    const val INPUT_UP = 1 shl 2
    const val INPUT_DOWN = 1 shl 3
    const val INPUT_A = 1 shl 4
    const val INPUT_B = 1 shl 5
    const val INPUT_SELECT = 1 shl 6
    const val INPUT_START = 1 shl 7

    // Scaling modes (matches core/include/recomp_scaling.h)
    const val SCALE_ASPECT = 0
    const val SCALE_INTEGER_OVERSCALE = 1
    const val SCALE_INTEGER_UNDERSCALE = 2
    const val SCALE_STRETCH = 3

    // Crop anchors for Integer Overscale (matches core/include/recomp_scaling.h)
    const val CROP_TOP = 0
    const val CROP_CENTER = 1
    const val CROP_BOTTOM = 2

    // Fast-forward audio modes (matches android/app/src/main/cpp/fast_forward.h)
    const val FAST_FORWARD_AUDIO_MUTE = 0
    const val FAST_FORWARD_AUDIO_PITCHED = 1

    @JvmStatic
    external fun nativeInit(filesDir: String, storageBridge: SafStorageBridge)

    /** Returns null on success, or a human-readable error message on failure. */
    @JvmStatic
    external fun nativeLoadCart(soPath: String, romPath: String, cartKey: String): String?

    @JvmStatic
    external fun nativeUnloadCart()

    @JvmStatic
    external fun nativeOnSurfaceChanged(surface: Surface?, width: Int, height: Int)

    @JvmStatic
    external fun nativeOnSurfaceDestroyed()

    @JvmStatic
    external fun nativeSetPaused(paused: Boolean)

    @JvmStatic
    external fun nativeSetInputMask(mask: Int)

    @JvmStatic
    external fun nativeSetTurboMask(mask: Int)

    @JvmStatic
    external fun nativeSetTurboHalfPeriodFrames(frames: Int)

    @JvmStatic
    external fun nativePulseInputBits(mask: Int, frames: Int)

    @JvmStatic
    external fun nativeSetFastForward(active: Boolean)

    @JvmStatic
    external fun nativeSetFastForwardConfig(speedPercent: Int, audioMode: Int)

    @JvmStatic
    external fun nativeSetScalingMode(mode: Int)

    @JvmStatic
    external fun nativeSetCropAnchor(anchor: Int)

    @JvmStatic
    external fun nativeSetShaderPreset(presetPath: String)

    /** Flushes pending battery RAM and RTC saves synchronously. Returns false if a write failed. */
    @JvmStatic
    external fun nativeFlushSaves(): Boolean

    /** Returns a warning message if loading persisted save/RTC data failed for the active cart. */
    @JvmStatic
    external fun nativeGetPersistenceWarning(): String?

    /** Returns the most recent battery/RTC write failure message, or null if the last save succeeded. */
    @JvmStatic
    external fun nativeGetLastSaveError(): String?

    @JvmStatic
    external fun nativeGetLastShaderError(): String?

    @JvmStatic
    external fun nativeIsLibrashaderLoaded(): Boolean

    @JvmStatic
    external fun nativeGetLibrashaderStatus(): String

    /* Milestone 2: Save States & Cheats */
    @JvmStatic
    external fun nativeCaptureState(): ByteArray?

    /** May reuse the most recent rewind frame during uninterrupted play. */
    @JvmStatic
    external fun nativePeriodicCheckpoint(): ByteArray?

    /** Returns null on success, or a human-readable error message on failure. */
    @JvmStatic
    external fun nativeRestoreState(data: ByteArray): String?

    @JvmStatic
    external fun nativeCaptureThumbnailRgba(): ByteArray?

    /** Returns the sampled frame number, or -1 if the emulator is busy or paused. */
    @JvmStatic
    external fun nativeReadMapSample(output: ByteArray, addresses: IntArray?): Long

    @JvmStatic
    external fun nativeReadStageRom(romSha256: String): ByteArray?

    @JvmStatic
    external fun nativeLoadCheats(chtText: String): Int

    /** Returns true if Game Genie ROM code patches require interpreter fallback. */
    @JvmStatic
    external fun nativeSetCheatEnabled(index: Int, enabled: Boolean): Boolean

    @JvmStatic
    external fun nativeGetCheatCount(): Int

    @JvmStatic
    external fun nativeGetCheatDesc(index: Int): String

    @JvmStatic
    external fun nativeIsCheatEnabled(index: Int): Boolean

    @JvmStatic
    external fun nativeIsCheatGameGenie(index: Int): Boolean

    @JvmStatic
    external fun nativeIsInterpreterFallbackActive(): Boolean

    /* Milestone 3: NSO-Style Rewind */
    @JvmStatic
    external fun nativeSetRewindCadence(frames: Int)

    /** Pauses emulation/audio, captures a "Now" card if needed, and returns available slot count. */
    @JvmStatic
    external fun nativeRewindEnter(): Int

    @JvmStatic
    external fun nativeRewindGetEntryTimestampMs(index: Int): Long

    @JvmStatic
    external fun nativeRewindGetEntryThumbRgb565(index: Int): ByteArray?

    /** Restores slot [index] and truncates forward history. Returns null on success or error message. */
    @JvmStatic
    external fun nativeRewindCommit(index: Int): String?

    /* Milestone 4: On-Device Compiler Pipeline & Game Genie Patch Baking */
    const val COMPILER_BACKEND_AUTO = 0
    const val COMPILER_BACKEND_TCC = 1
    const val COMPILER_BACKEND_CLANG = 2

    interface CompileProgressListener {
        fun onProgress(stage: Int, completed: Int, total: Int, message: String)
    }

    @JvmStatic
    external fun nativeIsCompilerBackendAvailable(backend: Int, externalCcPath: String): Boolean

    @JvmStatic
    external fun nativeHasEnabledGameGenieCheats(): Boolean

    /**
     * Compiles a GB/GBC ROM on-device into a read-only ARM64 cart .so module.
     * When [bakeActiveGameGenie] is true and [romPath] is empty, uses the currently loaded ROM
     * buffer and bakes all enabled Game Genie patches directly into native ARM64 code.
     * Returns a JSON object with {"ok":true, ...} or {"ok":false, "error":"..."}.
     */
    @JvmStatic
    external fun nativeCompileRom(
        romPath: String,
        outputSoPath: String,
        outputRomPath: String,
        cartId: String,
        headerRootDir: String,
        nativeLibDir: String,
        workDir: String,
        backend: Int,
        bakeActiveGameGenie: Boolean,
        progressListener: CompileProgressListener?
    ): String
}

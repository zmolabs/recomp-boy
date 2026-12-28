#include <android/log.h>
#include <android/native_window_jni.h>
#include <atomic>
#include <chrono>
#include <cstring>
#include <jni.h>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "audio_oboe.h"
#include "cart_loader.h"
#include "fast_forward.h"
#include "frame_pacer.h"
#include "playback_state.h"
#include "turbo_input.h"
#include "gbrt.h"
#include "gl_presenter.h"
#include "ppu.h"
#include "recomp_cheats.h"
#include "recomp_compiler.h"
#include "recomp_gbrt_bridge.h"
#include "recomp_rewind.h"
#include "recomp_scaling.h"
#include "recomp_snapshot.h"
#include "runtime_metrics.h"

#define LOG_TAG "RecompJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

JavaVM* g_jvm = nullptr;

class ScopedJniEnv {
public:
    ScopedJniEnv() {
        if (!g_jvm) return;
        jint rc = g_jvm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6);
        if (rc == JNI_EDETACHED) {
            if (g_jvm->AttachCurrentThread(&env_, nullptr) == JNI_OK) {
                attached_ = true;
            } else {
                env_ = nullptr;
            }
        }
    }
    ~ScopedJniEnv() {
        if (attached_ && g_jvm) {
            g_jvm->DetachCurrentThread();
        }
    }
    JNIEnv* get() const { return env_; }

private:
    JNIEnv* env_ = nullptr;
    bool attached_ = false;
};

std::string sha256ToHex(const uint8_t sha[32]);

class RecompEngine {
public:
    static RecompEngine& instance() {
        static RecompEngine inst;
        return inst;
    }

    void init(JNIEnv* env, const std::string& files_dir, jobject storage_bridge) {
        std::lock_guard<std::mutex> lock(ctrl_mutex_);
        files_dir_ = files_dir;
        if (storage_bridge_obj_) {
            env->DeleteGlobalRef(storage_bridge_obj_);
            storage_bridge_obj_ = nullptr;
        }
        if (storage_bridge) {
            storage_bridge_obj_ = env->NewGlobalRef(storage_bridge);
            jclass cls = env->GetObjectClass(storage_bridge);
            m_load_save_ = env->GetMethodID(cls, "loadBatteryRam", "(Ljava/lang/String;I)[B");
            m_write_save_ = env->GetMethodID(cls, "saveBatteryRam", "(Ljava/lang/String;[B)Z");
            m_load_rtc_ = env->GetMethodID(cls, "loadRtcData", "(Ljava/lang/String;I)[B");
            m_write_rtc_ = env->GetMethodID(cls, "saveRtcData", "(Ljava/lang/String;[B)Z");
            env->DeleteLocalRef(cls);
        }
        if (!loader_) {
            loader_ = std::make_unique<recomp::CartLoader>(files_dir_);
        }
    }

    bool loadCart(const std::string& so_path,
                  const std::string& rom_path,
                  const std::string& cart_key,
                  std::string& out_error) {
        unloadCart();

        std::lock_guard<std::mutex> lock(ctrl_mutex_);
        if (!loader_) {
            out_error = "Engine not initialized";
            last_error_ = out_error;
            return false;
        }

        if (!loader_->load(so_path, rom_path, cart_key, out_error)) {
            last_error_ = out_error;
            return false;
        }

        const recomp::LoadedCart* cart = loader_->active();
        const RecompCartDescriptor* desc = cart->descriptor;

        GBConfig cfg = *desc->default_config();
        cfg.enable_audio = true;

        ctx_ = gb_context_create(&cfg);
        if (!ctx_) {
            loader_->unload();
            out_error = "gb_context_create() failed";
            last_error_ = out_error;
            return false;
        }

        gb_context_set_save_id(ctx_, desc->cart_id);

        clearPersistenceErrors();
        flush_saves_requested_.store(false, std::memory_order_release);
        {
            std::lock_guard<std::mutex> rlock(ctx_mutex_);
            pending_save_cart_id_.clear();
            pending_sav_data_.clear();
            pending_rtc_data_.clear();
            has_pending_sav_ = false;
            has_pending_rtc_ = false;
        }

        GBPlatformCallbacks cbs {};
        cbs.on_audio_sample = &RecompEngine::onAudioSample;
        cbs.load_battery_ram = &RecompEngine::onLoadBatteryRam;
        cbs.save_battery_ram = &RecompEngine::onSaveBatteryRam;
        cbs.load_rtc_data = &RecompEngine::onLoadRtc;
        cbs.save_rtc_data = &RecompEngine::onSaveRtc;
        gb_set_platform_callbacks(ctx_, &cbs);

        if (!gb_context_load_rom(ctx_, cart->rom_bytes.data(), cart->rom_bytes.size())) {
            gb_context_destroy(ctx_);
            ctx_ = nullptr;
            loader_->unload();
            out_error = "gb_context_load_rom() failed";
            last_error_ = out_error;
            return false;
        }

        gb_context_reset(ctx_, true);
        recomp_gbrt_bind_cart(desc);
        recomp_gbrt_set_force_interpreter(false);
        recomp_gbrt_set_joypad_mask(ctx_, 0);

        frame_counter_ = 0;
        paused_redraw_.reset();
        {
            std::lock_guard<std::mutex> rlock(ctx_mutex_);
            recomp_cheats_free(&cheats_);
            recomp_cheats_init(&cheats_);
            recomp_rewind_free(&rewind_ring_);
            recomp_rewind_init(&rewind_ring_,
                               RECOMP_REWIND_DEFAULT_SLOTS,
                               RECOMP_REWIND_DEFAULT_MAX_BYTES,
                               rewind_cadence_.load(std::memory_order_relaxed));
        }
        playback_.reset(audio_);
        // GameActivity installs cheats and restores the checkpoint before the first frame.
        playback_.setPaused(true, audio_);
        turbo_input_.resetInputs();
        fast_forward_.resetActive();
        audio_.setFastForwardMode(false, recomp::kNormalSpeedPercent);
        audio_.start();

        running_.store(true, std::memory_order_release);
        emu_thread_ = std::thread(&RecompEngine::emulationLoop, this);
        last_error_.clear();
        return true;
    }

    void unloadCart() {
        {
            std::lock_guard<std::mutex> lock(ctrl_mutex_);
            running_.store(false, std::memory_order_release);
            playback_.reset(audio_);
            turbo_input_.resetInputs();
            fast_forward_.resetActive();
            audio_.setFastForwardMode(false, recomp::kNormalSpeedPercent);
        }
        if (emu_thread_.joinable()) {
            emu_thread_.join();
        }

        std::lock_guard<std::mutex> lock(ctrl_mutex_);
        audio_.stop();
        {
            std::lock_guard<std::mutex> ctx_lock(ctx_mutex_);
            if (ctx_) {
                if (!ctx_->persistence_load_failed) {
                    if (!flushSavesLocked(ctx_)) {
                        LOGE("Final save flush failed on cart unload: %s",
                             lastSaveError().c_str());
                    }
                }
                /* Prevent gb_context_destroy() from issuing a duplicate write after the flush above. */
                ctx_->callbacks.save_battery_ram = nullptr;
                ctx_->callbacks.save_rtc_data = nullptr;
                recomp_gbrt_bind_cart(nullptr);
                gb_context_destroy(ctx_);
                ctx_ = nullptr;
            }
            pending_save_cart_id_.clear();
            pending_sav_data_.clear();
            pending_rtc_data_.clear();
            has_pending_sav_ = false;
            has_pending_rtc_ = false;
            flush_saves_requested_.store(false, std::memory_order_release);
            recomp_cheats_free(&cheats_);
            recomp_cheats_init(&cheats_);
            recomp_rewind_free(&rewind_ring_);
        }
        if (loader_) {
            loader_->unload();
        }
        clearWindowLocked();
    }

    void onSurfaceChanged(ANativeWindow* window, int32_t w, int32_t h) {
        std::lock_guard<std::mutex> lock(surface_mutex_);
        if (pending_window_) {
            ANativeWindow_release(pending_window_);
        }
        pending_window_ = window;
        pending_w_ = w;
        pending_h_ = h;
        surface_changed_.store(true, std::memory_order_release);
    }

    void onSurfaceDestroyed() {
        std::lock_guard<std::mutex> lock(surface_mutex_);
        if (pending_window_) {
            ANativeWindow_release(pending_window_);
            pending_window_ = nullptr;
        }
        pending_w_ = 0;
        pending_h_ = 0;
        surface_changed_.store(true, std::memory_order_release);
    }

    void setPaused(bool paused) {
        std::lock_guard<std::mutex> lock(ctrl_mutex_);
        if (playback_.setPaused(paused, audio_) && paused) {
            turbo_input_.clearTransient();
            paused_redraw_.invalidate(false);
        }
    }

    void setInputMask(uint8_t mask) {
        turbo_input_.setNormalMask(mask);
    }

    void setTurboMask(uint8_t mask) {
        turbo_input_.setTurboMask(mask);
    }

    void setTurboHalfPeriodFrames(uint32_t frames) {
        turbo_input_.setHalfPeriodFrames(frames);
    }

    void pulseInputBits(uint8_t mask, uint32_t frames) {
        turbo_input_.pulseBits(mask, frames);
    }

    void setFastForward(bool active) {
        fast_forward_.setActive(active);
    }

    void setFastForwardConfig(uint32_t speed_percent, int32_t audio_mode) {
        fast_forward_.setConfig(speed_percent, recomp::sanitizeFastForwardAudioMode(audio_mode));
    }

    void setScalingMode(int32_t mode) {
        const int32_t prev = scaling_mode_.exchange(mode, std::memory_order_acq_rel);
        if (prev != mode) {
            paused_redraw_.invalidate(false);
        }
    }

    void setCropAnchor(int32_t anchor) {
        const int32_t prev = crop_anchor_.exchange(anchor, std::memory_order_acq_rel);
        if (prev != anchor) {
            paused_redraw_.invalidate(false);
        }
    }

    void setShaderPreset(const std::string& preset_path) {
        std::lock_guard<std::mutex> lock(shader_mutex_);
        desired_shader_preset_ = preset_path;
        shader_changed_.store(true, std::memory_order_release);
    }

    bool flushSaves() {
        flush_saves_requested_.store(true, std::memory_order_release);
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (!ctx_) {
            flush_saves_requested_.store(false, std::memory_order_release);
            return true;
        }
        return flushSavesLocked(ctx_);
    }

    std::string persistenceWarning() const {
        std::lock_guard<std::mutex> lock(persistence_err_mutex_);
        return persistence_warning_;
    }

    std::string lastSaveError() const {
        std::lock_guard<std::mutex> lock(persistence_err_mutex_);
        return last_save_error_;
    }

    std::string lastError() const {
        std::lock_guard<std::mutex> lock(ctrl_mutex_);
        return last_error_;
    }

    std::string lastShaderError() const {
        std::lock_guard<std::mutex> lock(shader_mutex_);
        return last_shader_error_;
    }

    std::vector<uint8_t> captureState(std::string& out_error, bool allow_rewind = false) {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        std::vector<uint8_t> out;
        if (!ctx_) {
            out_error = "No cart loaded";
            return out;
        }
        // Periodic saves reuse a recent compressed frame, avoiding a full ROM hash
        // on the live frame path. Pausing, quitting and manual slots need exact state.
        if (allow_rewind && rewind_ring_.count) {
            const auto* entry = recomp_rewind_get(&rewind_ring_, rewind_ring_.count - 1);
            if (entry && entry->state_blob && entry->state_size &&
                frame_counter_ - entry->frame_number <= rewind_ring_.capture_cadence) {
                return {entry->state_blob, entry->state_blob + entry->state_size};
            }
        }
        uint8_t* buf = nullptr;
        size_t size = 0;
        char err[256] = {0};
        RecompSnapshotStatus st = recomp_snapshot_capture(ctx_, &buf, &size, err, sizeof(err));
        if (st != RECOMP_SNAPSHOT_OK) {
            out_error = err[0] ? err : recomp_snapshot_status_string(st);
            return out;
        }
        out.assign(buf, buf + size);
        recomp_snapshot_free(buf);
        return out;
    }

    bool restoreState(const uint8_t* data, size_t size, std::string& out_error) {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (!ctx_) {
            out_error = "No cart loaded";
            return false;
        }
        char err[256] = {0};
        RecompSnapshotStatus st = recomp_snapshot_restore(ctx_, data, size, err, sizeof(err));
        if (!recomp::finishRestore(st == RECOMP_SNAPSHOT_OK, audio_, paused_redraw_, pacer_)) {
            out_error = err[0] ? err : recomp_snapshot_status_string(st);
            return false;
        }
        recomp_rewind_clear(&rewind_ring_);
        frame_counter_ = 0;
        return true;
    }

    // Use the loader's verified, immutable bytes for both embedded and external
    // carts. Only the cart lifetime lock is needed, never the frame lock.
    std::vector<uint8_t> stageRom(const std::string& expected_hash) {
        std::lock_guard<std::mutex> lock(ctrl_mutex_);
        const auto* cart = loader_ ? loader_->active() : nullptr;
        if (!cart || cart->rom_bytes.size() > 8u * 1024u * 1024u ||
            sha256ToHex(cart->descriptor->rom_sha256) != expected_hash) return {};
        return cart->rom_bytes;
    }

    // Pulled only by the lower-screen map worker. Never wait on rendering or
    // call into the VM with the emulation context locked.
    jlong readMapSample(JNIEnv* env, jbyteArray output, jintArray addresses) {
        constexpr size_t palette = 8;
        constexpr size_t vram = palette + 64;
        constexpr size_t pixels = vram + 2 * VRAM_SIZE;
        constexpr size_t base_size = pixels + GB_FRAMEBUFFER_SIZE;
        constexpr jsize max_reads = 5; // Two coordinates and an optional stage ID.
        const jsize count = addresses ? env->GetArrayLength(addresses) : 0;
        if (count > max_reads || !output ||
            env->GetArrayLength(output) != static_cast<jsize>(base_size) + count) return -1;
        jint reads[max_reads];
        if (count) {
            env->GetIntArrayRegion(addresses, 0, count, reads);
            if (env->ExceptionCheck()) return -1;
            for (jsize i = 0; i < count; ++i) {
                if (reads[i] < 0xc000 || reads[i] > 0xdfff) return -1;
            }
        }
        uint8_t sample[base_size + max_reads];
        uint64_t frame;
        {
            std::unique_lock lock(ctx_mutex_, std::try_to_lock);
            if (!lock || !running_.load(std::memory_order_acquire) || !ctx_ ||
                playback_.paused() || !ctx_->ppu || !ctx_->vram || (count && !ctx_->wram)) return -1;
            const auto* ppu = static_cast<const GBPPU*>(ctx_->ppu);
            frame = frame_counter_;
            sample[0] = ppu->lcdc;
            sample[1] = ppu->scx;
            sample[2] = ppu->scy;
            sample[3] = ppu->bgp;
            sample[4] = ctx_->config.model == GB_MODEL_CGB && !ctx_->config.cgb_compatibility_mode;
            sample[5] = ppu->wx;
            sample[6] = ppu->wy;
            sample[7] = 0;
            std::memcpy(sample + palette, ppu->bg_palette_ram, 64);
            std::memcpy(sample + vram, ctx_->vram, 2 * VRAM_SIZE);
            std::memcpy(sample + pixels, ppu->framebuffer, GB_FRAMEBUFFER_SIZE);
            // Fixed WRAM banks 0 and 1, independent of transient CGB bank selection.
            for (jsize i = 0; i < count; ++i) {
                sample[base_size + i] = ctx_->wram[reads[i] - 0xc000];
            }
        }
        env->SetByteArrayRegion(output, 0, base_size + count, reinterpret_cast<const jbyte*>(sample));
        return static_cast<jlong>(frame);
    }

    std::vector<uint8_t> captureThumbnailRgba() {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        std::vector<uint8_t> rgba;
        if (!ctx_) return rgba;
        rgba.resize(160u * 144u * 4u);
        recomp_gbrt_convert_frame_rgba8888(ctx_, RECOMP_DMG_PALETTE_CLASSIC, rgba.data());
        return rgba;
    }

    int loadCheats(const std::string& cht_text) {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        recomp_cheats_free(&cheats_);
        recomp_cheats_init(&cheats_);
        size_t n = recomp_cheats_parse_cht(&cheats_, cht_text.c_str(), cht_text.size());
        if (ctx_ && loader_ && loader_->active()) {
            recomp_cheats_sync_rom_patches(&cheats_, ctx_, loader_->active()->descriptor);
        }
        return static_cast<int>(n);
    }

    bool setCheatEnabled(int index, bool enabled) {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (index < 0) return cheats_.interpreter_forced;
        recomp_cheats_set_enabled(&cheats_, static_cast<size_t>(index), enabled);
        if (ctx_ && loader_ && loader_->active()) {
            return recomp_cheats_sync_rom_patches(&cheats_, ctx_, loader_->active()->descriptor);
        }
        return cheats_.interpreter_forced;
    }

    int getCheatCount() const {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        return static_cast<int>(cheats_.count);
    }

    std::string getCheatDesc(int index) const {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (index < 0 || static_cast<size_t>(index) >= cheats_.count) return "";
        return cheats_.entries[index].desc;
    }

    bool isCheatEnabled(int index) const {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (index < 0 || static_cast<size_t>(index) >= cheats_.count) return false;
        return cheats_.entries[index].enabled;
    }

    bool isCheatGameGenie(int index) const {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (index < 0 || static_cast<size_t>(index) >= cheats_.count) return false;
        return cheats_.entries[index].has_game_genie;
    }

    bool isInterpreterFallbackActive() const {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        return cheats_.interpreter_forced;
    }

    void setRewindCadence(uint32_t frames) {
        uint32_t clamped = frames > 0 ? frames : RECOMP_REWIND_DEFAULT_CADENCE;
        rewind_cadence_.store(clamped, std::memory_order_relaxed);
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        recomp_rewind_set_cadence(&rewind_ring_, clamped);
    }

    int enterRewind() {
        setPaused(true);
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (!ctx_ || !rewind_ring_.entries) return 0;

        /* Capture the current live frame as the rightmost ("Now") card if not already latest. */
        uint32_t n = recomp_rewind_count(&rewind_ring_);
        const RecompRewindEntry* latest = n > 0 ? recomp_rewind_get(&rewind_ring_, n - 1u) : nullptr;
        if (!latest || latest->frame_number != frame_counter_) {
            std::vector<uint8_t> rgba(GB_FRAMEBUFFER_SIZE * 4u, 0u);
            recomp_gbrt_convert_frame_rgba8888(ctx_, RECOMP_DMG_PALETTE_CLASSIC, rgba.data());
            uint64_t elapsed_ms = (frame_counter_ * 1000ull) / 60ull;
            char err[128] = {0};
            recomp_rewind_capture_verified(
                &rewind_ring_, ctx_, loader_->active()->descriptor->rom_sha256,
                frame_counter_, elapsed_ms, rgba.data(), err, sizeof(err));
        }
        return static_cast<int>(recomp_rewind_count(&rewind_ring_));
    }

    int64_t getRewindEntryTimestampMs(int index) const {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (index < 0) return 0;
        const RecompRewindEntry* e = recomp_rewind_get(&rewind_ring_, static_cast<uint32_t>(index));
        return e ? static_cast<int64_t>(e->elapsed_ms) : 0;
    }

    std::vector<uint8_t> getRewindEntryThumbRgb565(int index) const {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        std::vector<uint8_t> out;
        if (index < 0) return out;
        const RecompRewindEntry* e = recomp_rewind_get(&rewind_ring_, static_cast<uint32_t>(index));
        if (!e) return out;
        out.resize(RECOMP_REWIND_THUMB_BYTES);
        std::memcpy(out.data(), e->thumb_rgb565, RECOMP_REWIND_THUMB_BYTES);
        return out;
    }

    bool commitRewind(int index, std::string& out_error) {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (!ctx_ || index < 0) {
            out_error = "Invalid rewind state";
            return false;
        }
        const RecompRewindEntry* target = recomp_rewind_get(&rewind_ring_, static_cast<uint32_t>(index));
        uint64_t target_frame = target ? target->frame_number : frame_counter_;
        char err[256] = {0};
        RecompSnapshotStatus st = recomp_rewind_restore_and_truncate(
            &rewind_ring_, ctx_, static_cast<uint32_t>(index), err, sizeof(err));
        if (!recomp::finishRestore(st == RECOMP_SNAPSHOT_OK, audio_, paused_redraw_, pacer_)) {
            out_error = err[0] ? err : recomp_snapshot_status_string(st);
            return false;
        }
        frame_counter_ = target_frame;
        return true;
    }

    std::vector<uint8_t> getActiveRomBytes() {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        if (!ctx_ || !ctx_->rom || ctx_->rom_size == 0) return {};
        return std::vector<uint8_t>(ctx_->rom, ctx_->rom + ctx_->rom_size);
    }

    std::vector<RecompCheatOp> getActiveGameGenieOps() {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        std::vector<RecompCheatOp> ops;
        for (size_t i = 0; i < cheats_.count; ++i) {
            const RecompCheatEntry& e = cheats_.entries[i];
            if (!e.enabled || !e.has_game_genie) continue;
            for (size_t j = 0; j < e.op_count; ++j) {
                if (e.ops[j].type == RECOMP_CHEAT_OP_GAMEGENIE) {
                    ops.push_back(e.ops[j]);
                }
            }
        }
        return ops;
    }

    bool hasEnabledGameGenieCheats() {
        std::lock_guard<std::mutex> lock(ctx_mutex_);
        for (size_t i = 0; i < cheats_.count; ++i) {
            if (cheats_.entries[i].enabled && cheats_.entries[i].has_game_genie) {
                return true;
            }
        }
        return false;
    }

private:
    RecompEngine() = default;

    void clearWindowLocked() {
        std::lock_guard<std::mutex> slock(surface_mutex_);
        if (pending_window_) {
            ANativeWindow_release(pending_window_);
            pending_window_ = nullptr;
        }
    }

    static void onAudioSample(GBContext* /*ctx*/, int16_t left, int16_t right) {
        RecompEngine::instance().audio_.pushSample(left, right);
    }

    static bool onLoadBatteryRam(GBContext* ctx, const char* rom_name, void* data, size_t size) {
        return RecompEngine::instance().invokeJniLoad(ctx, rom_name, data, size, false);
    }

    static bool onSaveBatteryRam(GBContext* ctx, const char* rom_name, const void* data, size_t size) {
        return RecompEngine::instance().invokeJniSave(ctx, rom_name, data, size, false);
    }

    static bool onLoadRtc(GBContext* ctx, const char* rom_name, void* data, size_t size) {
        return RecompEngine::instance().invokeJniLoad(ctx, rom_name, data, size, true);
    }

    static bool onSaveRtc(GBContext* ctx, const char* rom_name, const void* data, size_t size) {
        return RecompEngine::instance().invokeJniSave(ctx, rom_name, data, size, true);
    }

    void clearPersistenceErrors() {
        std::lock_guard<std::mutex> lock(persistence_err_mutex_);
        persistence_warning_.clear();
        last_save_error_.clear();
    }

    void setPersistenceWarning(const std::string& msg) {
        std::lock_guard<std::mutex> lock(persistence_err_mutex_);
        if (persistence_warning_.empty()) {
            persistence_warning_ = msg;
        }
    }

    void setLastSaveError(const std::string& msg) {
        std::lock_guard<std::mutex> lock(persistence_err_mutex_);
        last_save_error_ = msg;
    }

    static std::string describeJavaThrowable(JNIEnv* env, jthrowable exc) {
        if (!env || !exc) return "";
        jclass cls = env->GetObjectClass(exc);
        if (!cls) return "";
        jmethodID getMessage = env->GetMethodID(cls, "getMessage", "()Ljava/lang/String;");
        std::string result;
        if (getMessage) {
            auto jmsg = static_cast<jstring>(env->CallObjectMethod(exc, getMessage));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            } else if (jmsg) {
                const char* chars = env->GetStringUTFChars(jmsg, nullptr);
                if (chars) {
                    result = chars;
                    env->ReleaseStringUTFChars(jmsg, chars);
                }
                env->DeleteLocalRef(jmsg);
            }
        }
        env->DeleteLocalRef(cls);
        return result;
    }

    bool flushSavesLocked(GBContext* ctx) {
        if (!ctx) {
            flush_saves_requested_.store(false, std::memory_order_release);
            return true;
        }
        if (ctx->persistence_load_failed) {
            flush_saves_requested_.store(false, std::memory_order_release);
            pending_save_cart_id_.clear();
            pending_sav_data_.clear();
            pending_rtc_data_.clear();
            has_pending_sav_ = false;
            has_pending_rtc_ = false;
            return true;
        }
        // A cart without external RAM has nothing to flush.
        const bool ok = !ctx->eram_size || gb_context_save_ram(ctx);
        if (ok) {
            flush_saves_requested_.store(false, std::memory_order_release);
            setLastSaveError("");
        } else {
            /* Keep flush request cleared so the loop does not spin retrying, while retaining
             * pending bytes in pending_sav_data_/pending_rtc_data_ for the next explicit flush
             * or cart unload retry. */
            flush_saves_requested_.store(false, std::memory_order_release);
        }
        return ok;
    }

    bool invokeJniLoad(GBContext* ctx, const char* rom_name, void* data, size_t size, bool is_rtc) {
        if (!storage_bridge_obj_ || !rom_name || !data || size == 0) return false;
        ScopedJniEnv scoped;
        JNIEnv* env = scoped.get();
        if (!env) return false;

        jmethodID mid = is_rtc ? m_load_rtc_ : m_load_save_;
        if (!mid) return false;

        jstring jid = env->NewStringUTF(rom_name);
        auto jbytes = static_cast<jbyteArray>(
            env->CallObjectMethod(storage_bridge_obj_, mid, jid, static_cast<jint>(size)));
        env->DeleteLocalRef(jid);

        if (env->ExceptionCheck()) {
            jthrowable exc = env->ExceptionOccurred();
            env->ExceptionClear();
            std::string reason = describeJavaThrowable(env, exc);
            if (exc) env->DeleteLocalRef(exc);
            if (reason.empty()) {
                reason = std::string("Could not read ") + (is_rtc ? "RTC" : "save") +
                         " data for '" + rom_name + "'.";
            }
            LOGE("Failed loading %s for '%s': %s",
                 is_rtc ? "RTC" : "SAV", rom_name, reason.c_str());
            if (ctx) {
                ctx->persistence_load_failed = true;
            }
            setPersistenceWarning(reason);
            return false;
        }
        if (!jbytes) {
            return false; /* File does not exist yet (normal first boot) */
        }

        const jsize len = env->GetArrayLength(jbytes);
        if (static_cast<size_t>(len) != size) {
            /* Corrupt/wrong-size save: preserve upstream rule (reject and suppress overwrite!) */
            char msg[256];
            std::snprintf(msg, sizeof(msg),
                          "Rejecting %s for '%s': expected %zu bytes, got %d bytes.",
                          is_rtc ? "RTC" : "SAV", rom_name, size, static_cast<int>(len));
            LOGE("%s", msg);
            if (ctx) {
                ctx->persistence_load_failed = true;
            }
            setPersistenceWarning(msg);
            env->DeleteLocalRef(jbytes);
            return false;
        }

        env->GetByteArrayRegion(jbytes, 0, len, reinterpret_cast<jbyte*>(data));
        env->DeleteLocalRef(jbytes);
        return true;
    }

    bool invokeJniSave(GBContext* ctx, const char* rom_name, const void* data, size_t size, bool is_rtc) {
        if (ctx && ctx->persistence_load_failed) {
            LOGW("Refusing to write %s for '%s' after failed load",
                 is_rtc ? "RTC" : "SAV", rom_name ? rom_name : "");
            return false;
        }
        if (!storage_bridge_obj_ || !rom_name || !data || size == 0) return false;
        ScopedJniEnv scoped;
        JNIEnv* env = scoped.get();
        if (!env) return false;

        jmethodID mid = is_rtc ? m_write_rtc_ : m_write_save_;
        if (!mid) return false;

        jstring jid = env->NewStringUTF(rom_name);
        jbyteArray jbytes = env->NewByteArray(static_cast<jsize>(size));
        if (!jbytes) {
            env->DeleteLocalRef(jid);
            return false;
        }
        env->SetByteArrayRegion(jbytes, 0, static_cast<jsize>(size),
                                reinterpret_cast<const jbyte*>(data));
        jboolean ok = env->CallBooleanMethod(storage_bridge_obj_, mid, jid, jbytes);
        env->DeleteLocalRef(jbytes);
        env->DeleteLocalRef(jid);
        std::string err_msg;
        if (env->ExceptionCheck()) {
            jthrowable exc = env->ExceptionOccurred();
            env->ExceptionClear();
            err_msg = describeJavaThrowable(env, exc);
            if (exc) env->DeleteLocalRef(exc);
            ok = JNI_FALSE;
        }

        if (ok == JNI_TRUE) {
            if (pending_save_cart_id_ == rom_name) {
                if (is_rtc) {
                    has_pending_rtc_ = false;
                    pending_rtc_data_.clear();
                } else {
                    has_pending_sav_ = false;
                    pending_sav_data_.clear();
                }
                if (!has_pending_sav_ && !has_pending_rtc_) {
                    pending_save_cart_id_.clear();
                }
            }
            return true;
        }

        const auto* bytes = static_cast<const uint8_t*>(data);
        pending_save_cart_id_ = rom_name;
        if (is_rtc) {
            pending_rtc_data_.assign(bytes, bytes + size);
            has_pending_rtc_ = true;
        } else {
            pending_sav_data_.assign(bytes, bytes + size);
            has_pending_sav_ = true;
        }
        if (err_msg.empty()) {
            err_msg = std::string("Failed to write ") + (is_rtc ? "RTC" : "save") +
                      " for '" + rom_name + "'.";
        }
        LOGE("%s", err_msg.c_str());
        setLastSaveError(err_msg);
        return false;
    }

    RecompDmgPalette selectDmgPaletteForPreset(const std::string& preset) const {
        /* Pass neutral grayscale to DMG/Pocket palette shaders to prevent double-tinting */
        if (preset.find("dmg-dot-matrix") != std::string::npos ||
            preset.find("gb-pocket-lcd") != std::string::npos) {
            return RECOMP_DMG_PALETTE_GRAYSCALE;
        }
        return RECOMP_DMG_PALETTE_CLASSIC;
    }

    void emulationLoop() {
        using Clock = std::chrono::steady_clock;
        auto toNs = [](Clock::time_point tp) -> uint64_t {
            const auto d = std::chrono::duration_cast<std::chrono::nanoseconds>(
                tp.time_since_epoch());
            return d.count() > 0 ? static_cast<uint64_t>(d.count()) : 0ULL;
        };

        recomp::GlPresenter presenter;
        std::vector<uint8_t> rgba_buf(GB_FRAMEBUFFER_SIZE * 4u, 0u);
        std::string current_preset;
        ANativeWindow* current_window = nullptr;
        bool first_presented = false;

        const auto loop_start = Clock::now();
        const uint64_t loop_start_ns = toNs(loop_start);
        pacer_.reset(loop_start_ns);
        recomp::FastForwardThrottle ff_throttle;
        recomp::FastForwardSnapshot ff_applied = fast_forward_.snapshot();
        pacer_.setSpeedPercent(ff_applied.effective_speed_percent, loop_start_ns);
        audio_.setFastForwardMode(ff_applied.audio_muted, ff_applied.audio_decimation_speed_percent);
        bool rgba_stale = false;
        bool was_paused_loop = playback_.paused();
#if !defined(NDEBUG)
        recomp::RuntimeMetrics metrics;
        bool prev_paused = was_paused_loop;
        bool prev_surface_ready = presenter.isReady();
        metrics.reset(toNs(loop_start), prev_paused, prev_surface_ready);
        auto emitWindowIfReady = [&](Clock::time_point now_tp) {
            recomp::RuntimeMetricsReport report{};
            if (metrics.maybeCloseWindow(toNs(now_tp), report)) {
                char line[512];
                recomp::RuntimeMetrics::formatReport(report, line, sizeof(line));
                LOGI("%s", line);
            }
        };
#endif

        while (running_.load(std::memory_order_acquire)) {
            const auto iter_start = Clock::now();
            bool rebased_this_iter = false;
            bool resized_surface = false;
#if !defined(NDEBUG)
            bool metrics_transitioned = false;
#endif
            /* Handle SurfaceView creation / resize / destruction on the GL thread */
            if (surface_changed_.exchange(false, std::memory_order_acq_rel)) {
#if !defined(NDEBUG)
                metrics_transitioned = true;
#endif
                ANativeWindow* new_win = nullptr;
                int32_t w = 0, h = 0;
                {
                    std::lock_guard<std::mutex> lock(surface_mutex_);
                    new_win = pending_window_;
                    pending_window_ = nullptr;
                    w = pending_w_;
                    h = pending_h_;
                }

                if (new_win == nullptr) {
                    presenter.destroySurface();
                    if (current_window) {
                        ANativeWindow_release(current_window);
                        current_window = nullptr;
                    }
                } else if (new_win == current_window && presenter.isReady()) {
                    presenter.resize(w, h);
                    resized_surface = true;
                    ANativeWindow_release(new_win);
                    paused_redraw_.invalidate(false);
                } else {
                    presenter.destroySurface();
                    if (current_window) {
                        ANativeWindow_release(current_window);
                    }
                    current_window = new_win;
                    presenter.initSurface(current_window, w, h);
                    presenter.setShaderPreset(current_preset);
                    paused_redraw_.invalidate(rgba_stale);
                    rgba_stale = false;
                    pacer_.rebase(toNs(Clock::now()));
                    rebased_this_iter = true;
                }
            }

            /* Handle shader preset switches */
            if (shader_changed_.exchange(false, std::memory_order_acq_rel)) {
#if !defined(NDEBUG)
                metrics_transitioned = true;
#endif
                std::lock_guard<std::mutex> lock(shader_mutex_);
                current_preset = desired_shader_preset_;
                presenter.setShaderPreset(current_preset);
                paused_redraw_.invalidate(true);
                rgba_stale = false;
                pacer_.rebase(toNs(Clock::now()));
                rebased_this_iter = true;
            }

            /* Consume cross-thread timeline rebase requests (restoreState / commitRewind) */
            if (pacer_.consumePendingRebase(toNs(Clock::now()))) {
                rebased_this_iter = true;
            }

            /* Apply atomic fast-forward state or config transitions */
            const recomp::FastForwardSnapshot ff_now = fast_forward_.snapshot();
            if (ff_now.generation != ff_applied.generation) {
                const bool was_ff_active = ff_applied.active;
                ff_applied = ff_now;
                const uint64_t ff_change_ns = toNs(Clock::now());
                if (pacer_.setSpeedPercent(ff_applied.effective_speed_percent, ff_change_ns)) {
                    rebased_this_iter = true;
                }
                audio_.setFastForwardMode(
                    ff_applied.audio_muted, ff_applied.audio_decimation_speed_percent);
                if (was_ff_active && !ff_applied.active) {
                    ff_throttle.onExitFastForward();
                }
#if !defined(NDEBUG)
                metrics_transitioned = true;
#endif
            }

            /* Handle explicit save flushes (onPause / menu) */
            if (flush_saves_requested_.load(std::memory_order_acquire)) {
                std::lock_guard<std::mutex> ctx_lock(ctx_mutex_);
                if (ctx_) {
                    flushSavesLocked(ctx_);
                } else {
                    flush_saves_requested_.store(false, std::memory_order_release);
                }
            }

            /* Recover AAudio stream after route/disconnect errors and log XRun telemetry */
            audio_.pollRestart();

            const bool is_paused = playback_.paused();
            if (is_paused && !was_paused_loop) {
                paused_redraw_.invalidate(rgba_stale);
                rgba_stale = false;
            } else if (!is_paused && was_paused_loop) {
                ff_throttle.onExitFastForward();
                pacer_.rebase(toNs(Clock::now()));
                rebased_this_iter = true;
            }
            was_paused_loop = is_paused;

#if !defined(NDEBUG)
            const bool cur_surface_ready = presenter.isReady();
            if (metrics_transitioned || is_paused != prev_paused ||
                cur_surface_ready != prev_surface_ready) {
                prev_paused = is_paused;
                prev_surface_ready = cur_surface_ready;
                metrics.transition(toNs(Clock::now()), is_paused, cur_surface_ready);
            }
            metrics.recordAudioSnapshot(audio_.snapshotMetrics());
#endif

            if (is_paused) {
                /* Re-present static frame only when invalidated (and surface + frame exist) */
                const recomp::PausedDrawPlan plan = paused_redraw_.beginDraw(presenter.isReady());
                if (plan.should_draw) {
                    bool rgba_refreshed = false;
                    bool can_present = true;
                    uint64_t frame_counter_copy = 0;
                    {
                        std::lock_guard<std::mutex> ctx_lock(ctx_mutex_);
                        frame_counter_copy = frame_counter_;
                        if (plan.refresh_rgba) {
                            if (ctx_) {
                                recomp_gbrt_convert_frame_rgba8888(
                                    ctx_, selectDmgPaletteForPreset(current_preset), rgba_buf.data());
                                rgba_refreshed = true;
                            } else {
                                can_present = false;
                            }
                        }
                    }

                    if (can_present) {
#if !defined(NDEBUG)
                        const auto present_start = Clock::now();
#endif
                        presenter.presentFrame(
                            rgba_buf.data(), frame_counter_copy,
                            static_cast<RecompScalingMode>(scaling_mode_.load(std::memory_order_relaxed)),
                            static_cast<RecompCropAnchor>(crop_anchor_.load(std::memory_order_relaxed)));
                        paused_redraw_.commitDraw(plan, rgba_refreshed);
                        // EGL can keep the old back buffer until the first swap after
                        // rotation. Present the same paused frame once at the new size.
                        if (resized_surface) paused_redraw_.invalidate(false);
#if !defined(NDEBUG)
                        const auto present_end = Clock::now();
                        metrics.recordPresent(toNs(present_start), toNs(present_end), false);
#endif
                    }
                }
#if !defined(NDEBUG)
                const auto work_end = Clock::now();
                const uint64_t work_start_ns = toNs(iter_start);
                const uint64_t work_end_ns = toNs(work_end);
                const uint64_t work_ns = work_end_ns >= work_start_ns
                    ? (work_end_ns - work_start_ns)
                    : 0ULL;
                metrics.recordLoopWork(work_ns, 0, false, false, true);
                emitWindowIfReady(work_end);
#endif
                std::this_thread::sleep_for(std::chrono::milliseconds(16));
                continue;
            }

            uint32_t ran_cycles = 0;
            bool frame_completed = false;
            bool should_present = false;
            uint64_t presented_frame = 0;
#if !defined(NDEBUG)
            bool rewind_captured = false;
#endif
            if (ctx_) {
                {
                    std::lock_guard<std::mutex> ctx_lock(ctx_mutex_);
                    // Pause may have arrived while this iteration waited for the context.
                    if (playback_.paused() || !running_.load(std::memory_order_acquire)) continue;
                    recomp_gbrt_set_joypad_mask(ctx_, turbo_input_.currentMask());
                    /* Cap each host iteration to one Game Boy frame of system cycles
                     * (70,224). When LCDC is off, ppu_tick() stops asserting frame_done,
                     * and an uncapped gb_run_frame() would run multiple frames in one
                     * burst and flood the audio ring buffer. */
                    ran_cycles = gb_run_cycles(ctx_, recomp::kGbFrameCycleBudget);
                    frame_completed = (ctx_->frame_done != 0);
                    if (frame_completed) {
                        turbo_input_.onFrameCompleted();
                        recomp_cheats_tick(&cheats_, ctx_);
                        gb_reset_frame(ctx_);
                        presented_frame = ++frame_counter_;
                        paused_redraw_.markFrameAvailable();

                        const uint64_t frame_now_ns = toNs(Clock::now());
                        should_present = presenter.isReady() &&
                            ff_throttle.shouldPresent(ff_applied.active, first_presented, frame_now_ns);
                        const uint32_t cadence = rewind_ring_.capture_cadence;
                        const bool want_rewind = rewind_ring_.entries &&
                            ff_throttle.shouldCaptureRewind(
                                ff_applied.active, frame_counter_, cadence, frame_now_ns);

                        if (should_present || want_rewind || !ff_applied.active) {
                            recomp_gbrt_convert_frame_rgba8888(
                                ctx_, selectDmgPaletteForPreset(current_preset), rgba_buf.data());
                            rgba_stale = false;
                        } else {
                            rgba_stale = true;
                        }

                        if (want_rewind) {
                            uint64_t elapsed_ms = (frame_counter_ * 1000ull) / 60ull;
                            recomp_rewind_capture_verified(
                                &rewind_ring_, ctx_, loader_->active()->descriptor->rom_sha256,
                                frame_counter_, elapsed_ms, rgba_buf.data(), nullptr, 0);
#if !defined(NDEBUG)
                            rewind_captured = true;
#endif
                        }
                    }
                }

                if (should_present) {
#if !defined(NDEBUG)
                    const auto present_start = Clock::now();
#endif
                    presenter.presentFrame(
                        rgba_buf.data(),
                        presented_frame,
                        static_cast<RecompScalingMode>(scaling_mode_.load(std::memory_order_relaxed)),
                        static_cast<RecompCropAnchor>(crop_anchor_.load(std::memory_order_relaxed)));
#if !defined(NDEBUG)
                    const auto present_end = Clock::now();
                    metrics.recordPresent(toNs(present_start), toNs(present_end), true);
#endif

                    std::string sh_err = presenter.lastShaderError();
                    {
                        std::lock_guard<std::mutex> lock(shader_mutex_);
                        if (last_shader_error_ != sh_err) {
                            last_shader_error_ = std::move(sh_err);
                        }
                    }

                    if (!first_presented) {
                        std::lock_guard<std::mutex> lock(ctrl_mutex_);
                        if (running_.load(std::memory_order_acquire)) {
                            playback_.firstPresentation(audio_);
                        }
                        first_presented = true;
                        pacer_.rebase(toNs(Clock::now()));
                        rebased_this_iter = true;
                    }
                }
            }

            const auto now = Clock::now();
            const uint64_t now_ns = toNs(now);
            const recomp::PacingStep pacing = pacer_.advance(ran_cycles, now_ns);
#if !defined(NDEBUG)
            const uint64_t work_start_ns = toNs(iter_start);
            const uint64_t work_ns = now_ns >= work_start_ns
                ? (now_ns - work_start_ns)
                : 0ULL;
            metrics.recordLoopWork(work_ns, ran_cycles, frame_completed,
                                   rewind_captured, rebased_this_iter || pacing.late_reset);
            emitWindowIfReady(now);
#endif
            if (pacing.should_sleep) {
                std::this_thread::sleep_until(
                    Clock::time_point(std::chrono::duration_cast<Clock::duration>(
                        std::chrono::nanoseconds(pacing.sleep_until_ns))));
            }
        }

        presenter.destroySurface();
        if (current_window) {
            ANativeWindow_release(current_window);
            current_window = nullptr;
        }
    }

    mutable std::mutex ctrl_mutex_;
    mutable std::mutex ctx_mutex_;
    RecompCheatList cheats_{};
    RecompRewindRing rewind_ring_{};
    std::atomic<uint32_t> rewind_cadence_{RECOMP_REWIND_DEFAULT_CADENCE};
    std::string files_dir_;
    std::string last_error_;
    std::unique_ptr<recomp::CartLoader> loader_;
    GBContext* ctx_ = nullptr;
    recomp::AudioEngine audio_;
    recomp::FramePacer pacer_;
    recomp::PausedRedrawState paused_redraw_;
    uint64_t frame_counter_ = 0;

    jobject storage_bridge_obj_ = nullptr;
    jmethodID m_load_save_ = nullptr;
    jmethodID m_write_save_ = nullptr;
    jmethodID m_load_rtc_ = nullptr;
    jmethodID m_write_rtc_ = nullptr;

    std::atomic<bool> running_{false};
    recomp::PlaybackState playback_;
    recomp::TurboInputState turbo_input_;
    recomp::FastForwardState fast_forward_;
    std::atomic<int32_t> scaling_mode_{RECOMP_SCALE_ASPECT};
    std::atomic<int32_t> crop_anchor_{RECOMP_CROP_CENTER};
    mutable std::mutex persistence_err_mutex_;
    std::string persistence_warning_;
    std::string last_save_error_;
    std::string pending_save_cart_id_;
    std::vector<uint8_t> pending_sav_data_;
    std::vector<uint8_t> pending_rtc_data_;
    bool has_pending_sav_ = false;
    bool has_pending_rtc_ = false;
    std::atomic<bool> flush_saves_requested_{false};

    std::mutex surface_mutex_;
    ANativeWindow* pending_window_ = nullptr;
    int32_t pending_w_ = 0;
    int32_t pending_h_ = 0;
    std::atomic<bool> surface_changed_{false};

    mutable std::mutex shader_mutex_;
    std::string desired_shader_preset_;
    std::string last_shader_error_;
    std::atomic<bool> shader_changed_{false};

    std::thread emu_thread_;
};

std::string jstringToStd(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* chars = env->GetStringUTFChars(s, nullptr);
    std::string out = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(s, chars);
    return out;
}

std::string jsonEscape(const std::string& raw) {
    std::string out;
    out.reserve(raw.size() + 8);
    for (char c : raw) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (static_cast<unsigned char>(c) >= 0x20) {
                    out.push_back(c);
                }
                break;
        }
    }
    return out;
}

std::string sha256ToHex(const uint8_t sha[32]) {
    static const char kHex[] = "0123456789abcdef";
    std::string out;
    out.reserve(64);
    for (int i = 0; i < 32; ++i) {
        out.push_back(kHex[(sha[i] >> 4) & 0xF]);
        out.push_back(kHex[sha[i] & 0xF]);
    }
    return out;
}

struct JniProgressBridge {
    JNIEnv* env = nullptr;
    jobject listener = nullptr;
    jmethodID on_progress = nullptr;
};

void jniCompileProgressCb(RecompCompileStage stage,
                          int completed,
                          int total,
                          const char* msg,
                          void* user_data) {
    auto* bridge = static_cast<JniProgressBridge*>(user_data);
    if (!bridge || !bridge->env || !bridge->listener || !bridge->on_progress) return;
    jstring jmsg = bridge->env->NewStringUTF(msg ? msg : "");
    bridge->env->CallVoidMethod(
        bridge->listener, bridge->on_progress,
        static_cast<jint>(stage), static_cast<jint>(completed), static_cast<jint>(total), jmsg);
    bridge->env->DeleteLocalRef(jmsg);
    if (bridge->env->ExceptionCheck()) {
        bridge->env->ExceptionClear();
    }
}

std::string formatCompileResultJson(const RecompCompileResult& res) {
    if (!res.ok) {
        return std::string("{\"ok\":false,\"error\":\"") +
               jsonEscape(res.error_message[0] ? res.error_message : "Compilation failed") +
               "\"}";
    }
    const char* backend_str =
        (res.used_backend == RECOMP_COMPILER_BACKEND_CLANG) ? "clang" : "libtcc";
    char buf[1024];
    std::snprintf(
        buf, sizeof(buf),
        "{\"ok\":true,\"cart_id\":\"%s\",\"title\":\"%s\",\"rom_sha256\":\"%s\","
        "\"rom_size\":%llu,\"mbc_type\":%u,\"cgb_flag\":%u,\"has_battery\":%s,"
        "\"has_rtc\":%s,\"functions\":%u,\"code_ranges\":%u,\"patches_applied\":%u,"
        "\"elapsed_ms\":%llu,\"backend\":\"%s\"}",
        jsonEscape(res.cart_id).c_str(),
        jsonEscape(res.title).c_str(),
        sha256ToHex(res.rom_sha256).c_str(),
        static_cast<unsigned long long>(res.rom_size),
        static_cast<unsigned>(res.mbc_type),
        static_cast<unsigned>(res.cgb_flag),
        res.has_battery ? "true" : "false",
        res.has_rtc ? "true" : "false",
        static_cast<unsigned>(res.function_count),
        static_cast<unsigned>(res.code_range_count),
        static_cast<unsigned>(res.patches_applied),
        static_cast<unsigned long long>(res.elapsed_ms),
        backend_str);
    return std::string(buf);
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeInit(
    JNIEnv* env, jclass /*clazz*/, jstring jFilesDir, jobject storageBridge) {
    RecompEngine::instance().init(env, jstringToStd(env, jFilesDir), storageBridge);
}

JNIEXPORT jstring JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeLoadCart(
    JNIEnv* env, jclass /*clazz*/, jstring jSoPath, jstring jRomPath, jstring jCartKey) {
    std::string err;
    const bool ok = RecompEngine::instance().loadCart(
        jstringToStd(env, jSoPath),
        jstringToStd(env, jRomPath),
        jstringToStd(env, jCartKey),
        err);
    return ok ? nullptr : env->NewStringUTF(err.c_str());
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeUnloadCart(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    RecompEngine::instance().unloadCart();
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeOnSurfaceChanged(
    JNIEnv* env, jclass /*clazz*/, jobject surface, jint width, jint height) {
    ANativeWindow* win = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    RecompEngine::instance().onSurfaceChanged(win, width, height);
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeOnSurfaceDestroyed(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    RecompEngine::instance().onSurfaceDestroyed();
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetPaused(
    JNIEnv* /*env*/, jclass /*clazz*/, jboolean paused) {
    RecompEngine::instance().setPaused(paused == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetInputMask(
    JNIEnv* /*env*/, jclass /*clazz*/, jint mask) {
    RecompEngine::instance().setInputMask(static_cast<uint8_t>(mask & 0xFF));
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetTurboMask(
    JNIEnv* /*env*/, jclass /*clazz*/, jint mask) {
    RecompEngine::instance().setTurboMask(static_cast<uint8_t>(mask & 0xFF));
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetTurboHalfPeriodFrames(
    JNIEnv* /*env*/, jclass /*clazz*/, jint frames) {
    RecompEngine::instance().setTurboHalfPeriodFrames(
        frames > 0 ? static_cast<uint32_t>(frames) : recomp::kDefaultTurboHalfPeriodFrames);
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativePulseInputBits(
    JNIEnv* /*env*/, jclass /*clazz*/, jint mask, jint frames) {
    if (frames <= 0) return;
    RecompEngine::instance().pulseInputBits(
        static_cast<uint8_t>(mask & 0xFF), static_cast<uint32_t>(frames));
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetFastForward(
    JNIEnv* /*env*/, jclass /*clazz*/, jboolean active) {
    RecompEngine::instance().setFastForward(active == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetFastForwardConfig(
    JNIEnv* /*env*/, jclass /*clazz*/, jint speedPercent, jint audioMode) {
    const uint32_t sanitized = speedPercent < 0 ? 0u : static_cast<uint32_t>(speedPercent);
    RecompEngine::instance().setFastForwardConfig(sanitized, static_cast<int32_t>(audioMode));
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetScalingMode(
    JNIEnv* /*env*/, jclass /*clazz*/, jint mode) {
    RecompEngine::instance().setScalingMode(mode);
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetCropAnchor(
    JNIEnv* /*env*/, jclass /*clazz*/, jint anchor) {
    RecompEngine::instance().setCropAnchor(anchor);
}

JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetShaderPreset(
    JNIEnv* env, jclass /*clazz*/, jstring jPresetPath) {
    RecompEngine::instance().setShaderPreset(jstringToStd(env, jPresetPath));
}

JNIEXPORT jboolean JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeFlushSaves(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    return RecompEngine::instance().flushSaves() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeGetPersistenceWarning(
    JNIEnv* env, jclass /*clazz*/) {
    std::string warn = RecompEngine::instance().persistenceWarning();
    return warn.empty() ? nullptr : env->NewStringUTF(warn.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeGetLastSaveError(
    JNIEnv* env, jclass /*clazz*/) {
    std::string err = RecompEngine::instance().lastSaveError();
    return err.empty() ? nullptr : env->NewStringUTF(err.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeGetLastShaderError(
    JNIEnv* env, jclass /*clazz*/) {
    std::string err = RecompEngine::instance().lastShaderError();
    return err.empty() ? nullptr : env->NewStringUTF(err.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeIsLibrashaderLoaded(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    return recomp::GlPresenter::isLibrashaderLoaded() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeGetLibrashaderStatus(
    JNIEnv* env, jclass /*clazz*/) {
    std::string status = recomp::GlPresenter::librashaderStatus();
    return env->NewStringUTF(status.c_str());
}

static jbyteArray captureSnapshot(JNIEnv* env, bool allow_rewind) {
    std::string err;
    std::vector<uint8_t> data = RecompEngine::instance().captureState(err, allow_rewind);
    if (data.empty()) {
        LOGE("nativeCaptureState failed: %s", err.c_str());
        return nullptr;
    }
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(data.size()));
    if (arr) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(data.size()),
                                reinterpret_cast<const jbyte*>(data.data()));
    }
    return arr;
}

JNIEXPORT jbyteArray JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeCaptureState(JNIEnv* env, jclass) {
    return captureSnapshot(env, false);
}

JNIEXPORT jbyteArray JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativePeriodicCheckpoint(JNIEnv* env, jclass) {
    return captureSnapshot(env, true);
}

JNIEXPORT jstring JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeRestoreState(
    JNIEnv* env, jclass /*clazz*/, jbyteArray jData) {
    if (!jData) return env->NewStringUTF("Empty state buffer");
    const jsize len = env->GetArrayLength(jData);
    std::vector<uint8_t> buf(static_cast<size_t>(len));
    env->GetByteArrayRegion(jData, 0, len, reinterpret_cast<jbyte*>(buf.data()));
    std::string err;
    const bool ok = RecompEngine::instance().restoreState(buf.data(), buf.size(), err);
    return ok ? nullptr : env->NewStringUTF(err.c_str());
}

JNIEXPORT jbyteArray JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeReadStageRom(
    JNIEnv* env, jclass, jstring hash) {
    const auto bytes = RecompEngine::instance().stageRom(jstringToStd(env, hash));
    if (bytes.empty()) return nullptr;
    auto result = env->NewByteArray(static_cast<jsize>(bytes.size()));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(bytes.size()),
                                        reinterpret_cast<const jbyte*>(bytes.data()));
    return result;
}

JNIEXPORT jlong JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeReadMapSample(
    JNIEnv* env, jclass, jbyteArray output, jintArray addresses) {
    return RecompEngine::instance().readMapSample(env, output, addresses);
}

JNIEXPORT jbyteArray JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeCaptureThumbnailRgba(
    JNIEnv* env, jclass /*clazz*/) {
    std::vector<uint8_t> rgba = RecompEngine::instance().captureThumbnailRgba();
    if (rgba.empty()) return nullptr;
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(rgba.size()));
    if (arr) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(rgba.size()),
                                reinterpret_cast<const jbyte*>(rgba.data()));
    }
    return arr;
}

JNIEXPORT jint JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeLoadCheats(
    JNIEnv* env, jclass /*clazz*/, jstring jChtText) {
    return static_cast<jint>(RecompEngine::instance().loadCheats(jstringToStd(env, jChtText)));
}

JNIEXPORT jboolean JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetCheatEnabled(
    JNIEnv* /*env*/, jclass /*clazz*/, jint index, jboolean enabled) {
    return RecompEngine::instance().setCheatEnabled(index, enabled == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeGetCheatCount(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    return static_cast<jint>(RecompEngine::instance().getCheatCount());
}

JNIEXPORT jstring JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeGetCheatDesc(
    JNIEnv* env, jclass /*clazz*/, jint index) {
    return env->NewStringUTF(RecompEngine::instance().getCheatDesc(index).c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeIsCheatEnabled(
    JNIEnv* /*env*/, jclass /*clazz*/, jint index) {
    return RecompEngine::instance().isCheatEnabled(index) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeIsCheatGameGenie(
    JNIEnv* /*env*/, jclass /*clazz*/, jint index) {
    return RecompEngine::instance().isCheatGameGenie(index) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeIsInterpreterFallbackActive(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    return RecompEngine::instance().isInterpreterFallbackActive() ? JNI_TRUE : JNI_FALSE;
}

/* Milestone 3: NSO-Style Rewind */
JNIEXPORT void JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeSetRewindCadence(
    JNIEnv* /*env*/, jclass /*clazz*/, jint frames) {
    RecompEngine::instance().setRewindCadence(frames > 0 ? static_cast<uint32_t>(frames) : 30u);
}

JNIEXPORT jint JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeRewindEnter(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    return static_cast<jint>(RecompEngine::instance().enterRewind());
}

JNIEXPORT jlong JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeRewindGetEntryTimestampMs(
    JNIEnv* /*env*/, jclass /*clazz*/, jint index) {
    return static_cast<jlong>(RecompEngine::instance().getRewindEntryTimestampMs(index));
}

JNIEXPORT jbyteArray JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeRewindGetEntryThumbRgb565(
    JNIEnv* env, jclass /*clazz*/, jint index) {
    std::vector<uint8_t> thumb = RecompEngine::instance().getRewindEntryThumbRgb565(index);
    if (thumb.empty()) return nullptr;
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(thumb.size()));
    if (arr) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(thumb.size()),
                                reinterpret_cast<const jbyte*>(thumb.data()));
    }
    return arr;
}

JNIEXPORT jstring JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeRewindCommit(
    JNIEnv* env, jclass /*clazz*/, jint index) {
    std::string err;
    const bool ok = RecompEngine::instance().commitRewind(index, err);
    return ok ? nullptr : env->NewStringUTF(err.c_str());
}

/* Milestone 4: On-Device Compiler Pipeline & Game Genie Patch Baking */
JNIEXPORT jboolean JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeIsCompilerBackendAvailable(
    JNIEnv* env, jclass /*clazz*/, jint backend, jstring jExternalCcPath) {
    std::string ext = jstringToStd(env, jExternalCcPath);
    bool avail = recomp_compiler_backend_available(
        static_cast<RecompCompilerBackend>(backend),
        ext.empty() ? nullptr : ext.c_str());
    return avail ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeHasEnabledGameGenieCheats(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    return RecompEngine::instance().hasEnabledGameGenieCheats() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_recompboy_nativebridge_NativeEngine_nativeCompileRom(
    JNIEnv* env,
    jclass /*clazz*/,
    jstring jRomPath,
    jstring jOutputSoPath,
    jstring jOutputRomPath,
    jstring jCartId,
    jstring jHeaderRootDir,
    jstring jNativeLibDir,
    jstring jWorkDir,
    jint backend,
    jboolean bakeActiveGameGenie,
    jobject progressListener) {
    const std::string rom_path = jstringToStd(env, jRomPath);
    const std::string out_so = jstringToStd(env, jOutputSoPath);
    const std::string out_rom = jstringToStd(env, jOutputRomPath);
    const std::string cart_id = jstringToStd(env, jCartId);
    const std::string header_root = jstringToStd(env, jHeaderRootDir);
    const std::string native_lib_dir = jstringToStd(env, jNativeLibDir);
    const std::string work_dir = jstringToStd(env, jWorkDir);

    const std::string shim_inc = header_root + "/shim";
    const std::string runtime_inc = header_root + "/runtime";
    const std::string abi_inc = header_root + "/abi";
    const std::string ext_clang = native_lib_dir + "/libclang_driver.so";

    JniProgressBridge progress_bridge {};
    if (progressListener) {
        jclass cls = env->GetObjectClass(progressListener);
        progress_bridge.env = env;
        progress_bridge.listener = progressListener;
        progress_bridge.on_progress = env->GetMethodID(cls, "onProgress", "(IIILjava/lang/String;)V");
        env->DeleteLocalRef(cls);
    }

    std::vector<RecompCheatOp> gg_ops;
    if (bakeActiveGameGenie == JNI_TRUE) {
        gg_ops = RecompEngine::instance().getActiveGameGenieOps();
    }

    RecompCompileOptions opts {};
    opts.backend = static_cast<RecompCompilerBackend>(backend);
    opts.cart_id = cart_id.empty() ? nullptr : cart_id.c_str();
    opts.output_so_path = out_so.c_str();
    opts.output_rom_path = out_rom.empty() ? nullptr : out_rom.c_str();
    opts.work_dir = work_dir.c_str();
    opts.shim_include_dir = shim_inc.c_str();
    opts.runtime_include_dir = runtime_inc.c_str();
    opts.abi_include_dir = abi_inc.c_str();
    opts.libgbrt_dir = native_lib_dir.c_str();
    opts.external_cc_path = ext_clang.c_str();
    opts.embed_rom = false;
    opts.aggressive_scan = false;
    opts.rom_patches = gg_ops.empty() ? nullptr : gg_ops.data();
    opts.rom_patch_count = gg_ops.size();
    opts.progress_cb = progressListener ? jniCompileProgressCb : nullptr;
    opts.progress_user_data = progressListener ? &progress_bridge : nullptr;

    RecompCompileResult res {};
    if (rom_path.empty() && bakeActiveGameGenie == JNI_TRUE) {
        std::vector<uint8_t> active_rom = RecompEngine::instance().getActiveRomBytes();
        if (active_rom.empty()) {
            std::snprintf(res.error_message, sizeof(res.error_message), "No active ROM loaded to patch");
        } else {
            recomp_compile_rom_buffer(
                active_rom.data(), active_rom.size(),
                cart_id.empty() ? "patched" : cart_id.c_str(),
                &opts, &res);
        }
    } else {
        recomp_compile_rom_file(rom_path.c_str(), &opts, &res);
    }

    const std::string json = formatCompileResultJson(res);
    return env->NewStringUTF(json.c_str());
}

} // extern "C"

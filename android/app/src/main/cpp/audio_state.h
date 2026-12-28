#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace recomp {

inline constexpr uint32_t kAudioInputSampleRate = 44100u;
inline constexpr uint32_t kAudioRingCapacityFrames = 8192u; /* power of two (~186 ms at 44.1 kHz) */
inline constexpr uint32_t kAudioRingMask = kAudioRingCapacityFrames - 1u;

inline constexpr std::array<uint64_t, 4> kAudioRestartBackoffNs = {
    250'000'000ULL,
    500'000'000ULL,
    1'000'000'000ULL,
    2'000'000'000ULL,
};

struct AudioStreamGeometry {
    uint32_t output_sample_rate = kAudioInputSampleRate;
    uint32_t frames_per_burst = 0;
    int32_t desired_buffer_frames = 0;
    uint32_t target_fill_frames = 2048u;
    double base_ratio = 1.0;
};

/*
 * Derive output buffer and DRC target fill from the stream's reported sample rate,
 * framesPerBurst, and buffer capacity without per-device hardcoding.
 */
inline AudioStreamGeometry computeAudioStreamGeometry(int32_t reported_sample_rate,
                                                      int32_t reported_burst,
                                                      int32_t reported_capacity) {
    AudioStreamGeometry g{};
    g.output_sample_rate = reported_sample_rate > 0
        ? static_cast<uint32_t>(reported_sample_rate)
        : kAudioInputSampleRate;
    g.base_ratio = static_cast<double>(kAudioInputSampleRate) /
                   static_cast<double>(g.output_sample_rate);

    const int32_t burst = std::max<int32_t>(1, reported_burst);
    const int32_t capacity = std::max<int32_t>(burst, reported_capacity);
    g.frames_per_burst = static_cast<uint32_t>(burst);
    g.desired_buffer_frames = std::clamp<int32_t>(burst * 2, burst, capacity);

    const uint32_t min_target = (kAudioInputSampleRate * 45u) / 1000u; /* ~45 ms headroom */
    const uint32_t burst_target = static_cast<uint32_t>(
        std::ceil(static_cast<double>(burst) * g.base_ratio * 3.0));
    g.target_fill_frames = std::clamp<uint32_t>(
        std::max(min_target, burst_target), 1024u, kAudioRingCapacityFrames - 1024u);
    return g;
}

inline uint64_t computeAudioRestartBackoffNs(uint32_t consecutive_failures) {
    if (consecutive_failures == 0u) {
        return kAudioRestartBackoffNs[0];
    }
    const size_t idx = std::min<size_t>(
        static_cast<size_t>(consecutive_failures - 1u),
        kAudioRestartBackoffNs.size() - 1u);
    return kAudioRestartBackoffNs[idx];
}

// Apply at 44.1 kHz before resampling so the response is independent of the
// output route. The symmetric [1, 2, 1] FIR rolls off near Nyquist and adds
// one sample of delay. Use 0.7 gain on the four equal-range PCM channels.
// Keep gain compensation here so the APU sum retains its int16 headroom.
class AudioOutputFilter {
public:
    int16_t process(int16_t sample) {
        const int sum = sample + 2 * previous_ + older_;
        older_ = previous_;
        previous_ = sample;
        return static_cast<int16_t>(sum * 7 / 40);
    }

private:
    int16_t previous_ = 0;
    int16_t older_ = 0;
};

// AAudio can stay STARTED without consuming data after Android freezes a
// background process. Observe the consumer cursor from the producer thread.
class AudioProgressMonitor {
public:
    bool stalled(uint64_t now_ns, uint32_t cursor, bool ready) {
        if (!ready || !tracking_ || cursor != cursor_) {
            if (tracking_ && cursor != cursor_) failures_ = 0;
            tracking_ = ready;
            cursor_ = cursor;
            since_ns_ = now_ns;
            return false;
        }
        // Allow several bursts even for a 1,920-frame HAL. If a successful
        // reopen also makes no progress, space retries like failed opens.
        const uint64_t timeout = failures_ ? computeAudioRestartBackoffNs(failures_)
                                           : 120'000'000ULL;
        if (now_ns - since_ns_ < timeout) return false;
        tracking_ = false;
        ++failures_;
        return true;
    }

private:
    bool tracking_ = false;
    uint32_t cursor_ = 0;
    uint32_t failures_ = 0;
    uint64_t since_ns_ = 0;
};

/*
 * Header-only lock-free SPSC stereo ring buffer and linear resampler with smoothed
 * dynamic rate control (DRC). Safe for one producer thread (emulation), one real-time
 * consumer callback (audio), and atomic pause/flush requests from any UI thread.
 */
class AudioRingResampler {
public:
    static constexpr uint32_t kInputSampleRate = kAudioInputSampleRate;
    static constexpr uint32_t kRingCapacityFrames = kAudioRingCapacityFrames;
    static constexpr uint32_t kRingMask = kAudioRingMask;

    AudioRingResampler() = default;

    AudioRingResampler(const AudioRingResampler&) = delete;
    AudioRingResampler& operator=(const AudioRingResampler&) = delete;

    /*
     * Configure stream geometry. Must only be called when no audio callback is active
     * (before requestStart() or after stream close/quiesce).
     */
    void configure(const AudioStreamGeometry& geometry) {
        geometry_ = geometry;
        if (geometry_.output_sample_rate == 0u) {
            geometry_.output_sample_rate = kInputSampleRate;
            geometry_.base_ratio = 1.0;
        }
    }

    const AudioStreamGeometry& geometry() const { return geometry_; }

    /*
     * Reset ring indices, pending flush flag, resampler state, and counters.
     * Must only be called when no audio callback is active (before requestStart()
     * or after stream close/quiesce).
     */
    void resetAfterQuiesce() {
        const uint32_t w = write_pos_.load(std::memory_order_acquire);
        read_pos_.store(w, std::memory_order_release);
        flush_requested_.store(false, std::memory_order_release);
        filter_reset_.store(false, std::memory_order_release);
        left_filter_ = {};
        right_filter_ = {};
        resetDecimatorState();
        resetResamplerState();
        overrun_count_.store(0u, std::memory_order_relaxed);
        underrun_count_.store(0u, std::memory_order_relaxed);
    }

    /*
     * Publish pause state without touching stream pointers or callback-owned data.
     * Pausing also requests a flush so stale pre-pause samples never replay on resume.
     */
    void setPaused(bool paused) {
        paused_.store(paused, std::memory_order_release);
        if (paused) {
            requestFlush();
        }
    }

    bool isPaused() const {
        return paused_.load(std::memory_order_acquire);
    }

    /*
     * Configure fast-forward audio handling without touching stream pointers:
     * - mute=true drops incoming samples without counting overruns and fades
     *   callback output smoothly to silence without counting underruns.
     * - mute=false with decimation_speed_percent > 100 box-averages incoming
     *   samples by speed_percent/100 so ring fill stays near target at ~44.1 kHz.
     * Any mode or speed change flushes stale samples so transitions are clean.
     */
    void setFastForwardMode(bool mute, uint32_t decimation_speed_percent) {
        const uint32_t sanitized_dec = mute
            ? 100u
            : std::clamp<uint32_t>(decimation_speed_percent, 100u, 1000u);
        const bool prev_mute = ff_muted_.exchange(mute, std::memory_order_acq_rel);
        const uint32_t prev_dec = ff_decimation_percent_.exchange(sanitized_dec, std::memory_order_acq_rel);
        if (prev_mute != mute || prev_dec != sanitized_dec) {
            requestFlush();
        }
    }

    bool isFastForwardMuted() const {
        return ff_muted_.load(std::memory_order_acquire);
    }

    uint32_t fastForwardDecimationPercent() const {
        return ff_decimation_percent_.load(std::memory_order_acquire);
    }

    /*
     * Publish a flush request without touching stream pointers or callback-owned data.
     * Consumed by the audio callback (or cleared on resetAfterQuiesce after stop).
     */
    void requestFlush() {
        filter_reset_.store(true, std::memory_order_release);
        flush_requested_.store(true, std::memory_order_release);
    }

    bool flushPending() const {
        return flush_requested_.load(std::memory_order_acquire);
    }

    // Only the producer touches filter history. A UI flush publishes a reset
    // even if the consumer acknowledges the ring flush before the next sample.
    void pushMixedSample(int16_t left, int16_t right) {
        if (isPaused() || isFastForwardMuted()) return;
        if (filter_reset_.load(std::memory_order_acquire) &&
            filter_reset_.exchange(false, std::memory_order_acq_rel)) {
            left_filter_ = {};
            right_filter_ = {};
            resetDecimatorState();
        }
        const int16_t fl = left_filter_.process(left);
        const int16_t fr = right_filter_.process(right);
        const uint32_t dec = ff_decimation_percent_.load(std::memory_order_acquire);
        if (dec <= 100u) {
            pushSample(fl, fr);
            return;
        }
        if (dec != dec_last_percent_) {
            resetDecimatorState();
            dec_last_percent_ = dec;
        }
        dec_sum_l_ += static_cast<int64_t>(fl);
        dec_sum_r_ += static_cast<int64_t>(fr);
        ++dec_count_;
        dec_accum_percent_ += 100u;
        if (dec_accum_percent_ >= dec) {
            const int16_t avg_l = static_cast<int16_t>(dec_sum_l_ / static_cast<int64_t>(dec_count_));
            const int16_t avg_r = static_cast<int16_t>(dec_sum_r_ / static_cast<int64_t>(dec_count_));
            pushSample(avg_l, avg_r);
            dec_accum_percent_ -= dec;
            dec_sum_l_ = 0;
            dec_sum_r_ = 0;
            dec_count_ = 0;
        }
    }

    uint32_t readPosition() const {
        return read_pos_.load(std::memory_order_acquire);
    }

    /* Producer-thread enqueue. Drops incoming frame when full (one reserved slot). */
    void pushSample(int16_t left, int16_t right) {
        if (paused_.load(std::memory_order_relaxed) || ff_muted_.load(std::memory_order_relaxed)) {
            return;
        }
        const uint32_t w = write_pos_.load(std::memory_order_relaxed);
        const uint32_t r = read_pos_.load(std::memory_order_acquire);
        if ((w - r) >= (kRingCapacityFrames - 1u)) {
            overrun_count_.fetch_add(1u, std::memory_order_relaxed);
            return;
        }
        const uint32_t idx = (w & kRingMask) * 2u;
        ring_[idx] = left;
        ring_[idx + 1u] = right;
        write_pos_.store(w + 1u, std::memory_order_release);
    }

    /*
     * Real-time audio callback consumer.
     * Bounded, lock-free, allocation-free, log-free.
     * Returns true if this callback experienced starvation (underrun).
     */
    bool fillOutput(int16_t* out, int32_t num_frames) {
        if (!out || num_frames <= 0) {
            return false;
        }

        const bool ff_muted = ff_muted_.load(std::memory_order_acquire);
        if (ff_muted) {
            if (flush_requested_.exchange(false, std::memory_order_acq_rel)) {
                const uint32_t w = write_pos_.load(std::memory_order_acquire);
                read_pos_.store(w, std::memory_order_release);
                frac_phase_ = 0.0;
                smoothed_fill_err_ = 0.0;
                primed_ = false;
            }
            if (paused_.load(std::memory_order_acquire) || (last_l_ == 0 && last_r_ == 0)) {
                std::memset(out, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
                last_l_ = 0;
                last_r_ = 0;
                return false;
            }
            int16_t cur_l = last_l_;
            int16_t cur_r = last_r_;
            for (int32_t i = 0; i < num_frames; ++i) {
                cur_l = static_cast<int16_t>((cur_l * 15) / 16);
                cur_r = static_cast<int16_t>((cur_r * 15) / 16);
                out[i * 2] = cur_l;
                out[i * 2 + 1] = cur_r;
            }
            last_l_ = cur_l;
            last_r_ = cur_r;
            return false;
        }

        if (flush_requested_.exchange(false, std::memory_order_acq_rel)) {
            const uint32_t w = write_pos_.load(std::memory_order_acquire);
            read_pos_.store(w, std::memory_order_release);
            resetResamplerState();
        }

        if (paused_.load(std::memory_order_acquire)) {
            std::memset(out, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
            return false;
        }

        uint32_t r = read_pos_.load(std::memory_order_relaxed);
        const uint32_t w = write_pos_.load(std::memory_order_acquire);
        const uint32_t available = w - r;

        /* Pre-buffer until half of target fill is queued to avoid startup underrun pops. */
        if (!primed_) {
            if (available < (geometry_.target_fill_frames / 2u)) {
                std::memset(out, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
                return false;
            }
            primed_ = true;
        }

        /* First-order low-pass filtered DRC (~0.35 s time constant) eliminates
         * burst-induced pitch wobble while smoothly locking onto target_fill_frames. */
        const double raw_err =
            (static_cast<double>(available) - static_cast<double>(geometry_.target_fill_frames)) /
            static_cast<double>(kRingCapacityFrames);
        const double dt = static_cast<double>(num_frames) /
                          static_cast<double>(geometry_.output_sample_rate);
        const double alpha = 1.0 - std::exp(-dt / 0.35);
        smoothed_fill_err_ += alpha * (raw_err - smoothed_fill_err_);

        double drc_adj = 0.0;
        if (std::abs(smoothed_fill_err_) > 0.015) {
            drc_adj = std::clamp(smoothed_fill_err_ * 0.015, -0.006, 0.006);
        }
        const double step = geometry_.base_ratio * (1.0 + drc_adj);

        double phase = frac_phase_;
        int16_t cur_l = last_l_;
        int16_t cur_r = last_r_;
        bool had_underrun = false;

        for (int32_t i = 0; i < num_frames; ++i) {
            const uint32_t avail_now = w - r;
            if (avail_now >= 2u) {
                const uint32_t i0 = (r & kRingMask) * 2u;
                const uint32_t i1 = ((r + 1u) & kRingMask) * 2u;
                const double t = phase;
                cur_l = static_cast<int16_t>(
                    static_cast<double>(ring_[i0]) * (1.0 - t) +
                    static_cast<double>(ring_[i1]) * t);
                cur_r = static_cast<int16_t>(
                    static_cast<double>(ring_[i0 + 1u]) * (1.0 - t) +
                    static_cast<double>(ring_[i1 + 1u]) * t);
                out[i * 2] = cur_l;
                out[i * 2 + 1] = cur_r;

                phase += step;
                const uint32_t advance = static_cast<uint32_t>(phase);
                phase -= static_cast<double>(advance);
                r += std::min(advance, avail_now - 1u);
            } else if (avail_now == 1u) {
                const uint32_t i0 = (r & kRingMask) * 2u;
                cur_l = ring_[i0];
                cur_r = ring_[i0 + 1u];
                out[i * 2] = cur_l;
                out[i * 2 + 1] = cur_r;
                r += 1u;
                phase = 0.0;
            } else {
                /* Gentle decay to zero on underrun to prevent audible clicks. */
                had_underrun = true;
                cur_l = static_cast<int16_t>((cur_l * 15) / 16);
                cur_r = static_cast<int16_t>((cur_r * 15) / 16);
                out[i * 2] = cur_l;
                out[i * 2 + 1] = cur_r;
                phase = 0.0;
            }
        }

        if (had_underrun) {
            underrun_count_.fetch_add(1u, std::memory_order_relaxed);
            /* Re-prime before consuming another burst so brief starvation stays silent
             * instead of thrashing between 1-frame reads and repeated underruns. */
            primed_ = false;
            phase = 0.0;
        }

        read_pos_.store(r, std::memory_order_release);
        frac_phase_ = phase;
        last_l_ = cur_l;
        last_r_ = cur_r;
        return had_underrun;
    }

    uint32_t queuedFrames() const {
        const uint32_t w = write_pos_.load(std::memory_order_relaxed);
        const uint32_t r = read_pos_.load(std::memory_order_acquire);
        return w - r;
    }

    uint64_t overrunCount() const {
        return overrun_count_.load(std::memory_order_relaxed);
    }

    uint64_t underrunCount() const {
        return underrun_count_.load(std::memory_order_relaxed);
    }

    bool isPrimed() const { return primed_; }
    double fracPhase() const { return frac_phase_; }
    double smoothedFillErr() const { return smoothed_fill_err_; }
    int16_t lastLeft() const { return last_l_; }
    int16_t lastRight() const { return last_r_; }

    /* Test-only helper for positioning ring indices near UINT32_MAX when quiesced. */
    void setIndicesForTest(uint32_t write_pos, uint32_t read_pos) {
        write_pos_.store(write_pos, std::memory_order_release);
        read_pos_.store(read_pos, std::memory_order_release);
    }

private:
    void resetResamplerState() {
        frac_phase_ = 0.0;
        smoothed_fill_err_ = 0.0;
        primed_ = false;
        last_l_ = 0;
        last_r_ = 0;
    }

    void resetDecimatorState() {
        dec_accum_percent_ = 0u;
        dec_sum_l_ = 0;
        dec_sum_r_ = 0;
        dec_count_ = 0u;
        dec_last_percent_ = 100u;
    }

    AudioStreamGeometry geometry_{};

    AudioOutputFilter left_filter_, right_filter_;
    uint32_t dec_accum_percent_ = 0u;
    int64_t dec_sum_l_ = 0;
    int64_t dec_sum_r_ = 0;
    uint32_t dec_count_ = 0u;
    uint32_t dec_last_percent_ = 100u;
    std::atomic<bool> filter_reset_{false};
    std::atomic<bool> paused_{false};
    std::atomic<bool> flush_requested_{false};
    std::atomic<bool> ff_muted_{false};
    std::atomic<uint32_t> ff_decimation_percent_{100u};

    /* Stereo interleaved ring: [2 * i] = L, [2 * i + 1] = R */
    int16_t ring_[kRingCapacityFrames * 2u] = {0};
    std::atomic<uint32_t> write_pos_{0u};
    std::atomic<uint32_t> read_pos_{0u};

    /* Audio-thread-only resampler & smoothed DRC state. */
    double frac_phase_ = 0.0;
    double smoothed_fill_err_ = 0.0;
    bool primed_ = false;
    int16_t last_l_ = 0;
    int16_t last_r_ = 0;

    /* Lightweight telemetry counters. */
    std::atomic<uint64_t> overrun_count_{0u};
    std::atomic<uint64_t> underrun_count_{0u};
};

enum class AudioRestartAction {
    None,
    DeferredPaused,
    WaitingBackoff,
    Restarted,
    RestartedWithPendingError,
    RetryFailed,
};

struct AudioRestartPollResult {
    AudioRestartAction action = AudioRestartAction::None;
    bool saw_error = false;
    int32_t error_code = 0;
    uint32_t consecutive_failures = 0;
    uint64_t next_retry_delay_ms = 0;
};

/*
 * Monotonic restart state machine separating error notification (audio callback),
 * internal reopen/backoff retries, pause deferral, and final stop (unload).
 */
class AudioRestartController {
public:
    /*
     * Signal stream error from any thread (including real-time error callback).
     * Lock-free, allocation-free, log-free. Duplicate errors coalesce.
     */
    void onError(int32_t error_code) {
        last_error_code_.store(error_code, std::memory_order_relaxed);
        error_pending_.store(true, std::memory_order_release);
    }

    /*
     * Start audio playback lifecycle and invoke open_fn() to open & start the stream.
     * On failure, schedules retry with 250/500/1000/2000 ms monotonic backoff.
     */
    template <typename OpenFn>
    bool start(uint64_t now_ns, OpenFn&& open_fn) {
        active_ = true;
        error_pending_.store(false, std::memory_order_release);

        if (open_fn()) {
            stream_open_ = true;
            stream_generation_.fetch_add(1u, std::memory_order_release);
            consecutive_failures_ = 0u;
            if (error_pending_.exchange(false, std::memory_order_acq_rel)) {
                restart_scheduled_ = true;
                has_deadline_ = false;
            } else {
                restart_scheduled_ = false;
                has_deadline_ = false;
                next_retry_ns_ = 0u;
            }
            return true;
        }

        stream_open_ = false;
        ++consecutive_failures_;
        restart_scheduled_ = true;
        has_deadline_ = true;
        next_retry_ns_ = now_ns + computeAudioRestartBackoffNs(consecutive_failures_);
        return false;
    }

    /*
     * Final stop (unload / destructor). Cancels any pending restart or error.
     */
    void stop() {
        active_ = false;
        stream_open_ = false;
        restart_scheduled_ = false;
        has_deadline_ = false;
        next_retry_ns_ = 0u;
        consecutive_failures_ = 0u;
        error_pending_.store(false, std::memory_order_release);
    }

    /*
     * Poll for deferred/scheduled stream recovery from the owning producer thread.
     * Preserves restart requests while paused and respects monotonic retry deadlines.
     */
    template <typename OpenFn>
    AudioRestartPollResult poll(uint64_t now_ns, bool paused, OpenFn&& open_fn) {
        AudioRestartPollResult result{};
        if (!active_) {
            error_pending_.store(false, std::memory_order_release);
            return result;
        }

        if (error_pending_.exchange(false, std::memory_order_acq_rel)) {
            result.saw_error = true;
            result.error_code = last_error_code_.load(std::memory_order_relaxed);
            if (!restart_scheduled_) {
                restart_scheduled_ = true;
                has_deadline_ = false;
            }
        }

        if (paused) {
            if (restart_scheduled_) {
                result.action = AudioRestartAction::DeferredPaused;
            }
            return result;
        }

        if (!restart_scheduled_) {
            return result;
        }

        if (has_deadline_ && now_ns < next_retry_ns_) {
            result.action = AudioRestartAction::WaitingBackoff;
            result.consecutive_failures = consecutive_failures_;
            result.next_retry_delay_ms = (next_retry_ns_ - now_ns) / 1'000'000ULL;
            return result;
        }

        restart_attempts_.fetch_add(1u, std::memory_order_relaxed);
        /* Clear stale pre-reopen flags right before open_fn so errors arriving
         * during reopen are preserved for the next poll. */
        error_pending_.store(false, std::memory_order_release);

        if (open_fn()) {
            stream_open_ = true;
            stream_generation_.fetch_add(1u, std::memory_order_release);
            consecutive_failures_ = 0u;
            if (error_pending_.exchange(false, std::memory_order_acq_rel)) {
                restart_scheduled_ = true;
                has_deadline_ = false;
                result.saw_error = true;
                result.error_code = last_error_code_.load(std::memory_order_relaxed);
                result.action = AudioRestartAction::RestartedWithPendingError;
            } else {
                restart_scheduled_ = false;
                has_deadline_ = false;
                next_retry_ns_ = 0u;
                result.action = AudioRestartAction::Restarted;
            }
            return result;
        }

        stream_open_ = false;
        ++consecutive_failures_;
        restart_scheduled_ = true;
        has_deadline_ = true;
        const uint64_t delay_ns = computeAudioRestartBackoffNs(consecutive_failures_);
        next_retry_ns_ = now_ns + delay_ns;
        result.action = AudioRestartAction::RetryFailed;
        result.consecutive_failures = consecutive_failures_;
        result.next_retry_delay_ms = delay_ns / 1'000'000ULL;
        return result;
    }

    bool isActive() const { return active_; }
    bool isStreamOpen() const { return stream_open_; }
    bool isRestartPending() const { return restart_scheduled_; }
    uint32_t consecutiveFailures() const { return consecutive_failures_; }
    uint64_t nextRetryNs() const { return next_retry_ns_; }
    uint32_t streamGeneration() const { return stream_generation_.load(std::memory_order_acquire); }
    uint64_t restartAttempts() const { return restart_attempts_.load(std::memory_order_relaxed); }

private:
    bool active_ = false;
    bool stream_open_ = false;
    bool restart_scheduled_ = false;
    bool has_deadline_ = false;
    uint64_t next_retry_ns_ = 0u;
    uint32_t consecutive_failures_ = 0u;

    std::atomic<bool> error_pending_{false};
    std::atomic<int32_t> last_error_code_{0};
    std::atomic<uint32_t> stream_generation_{0u};
    std::atomic<uint64_t> restart_attempts_{0u};
};

} // namespace recomp

#pragma once

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstdio>

namespace recomp {

inline constexpr uint64_t kMetricsWindowDurationNs = 5'000'000'000ULL;
inline constexpr size_t kMetricsSampleCapacity = 512;

struct DistributionStats {
    bool valid = false;
    uint32_t count = 0;
    uint32_t overflow = 0;
    uint64_t p50_us = 0;
    uint64_t p95_us = 0;
    uint64_t p99_us = 0;
    uint64_t max_us = 0;
};

template <size_t Capacity = kMetricsSampleCapacity>
class FixedDistribution {
public:
    void reset() {
        count_ = 0;
        overflow_ = 0;
    }

    void addNs(uint64_t ns) {
        if (count_ < Capacity) {
            samples_ns_[count_++] = ns;
        } else {
            ++overflow_;
        }
    }

    uint32_t count() const { return count_; }
    uint32_t overflow() const { return overflow_; }

    DistributionStats summarize() const {
        DistributionStats stats{};
        stats.count = count_;
        stats.overflow = overflow_;
        if (count_ == 0) {
            return stats;
        }

        std::array<uint64_t, Capacity> sorted{};
        std::copy_n(samples_ns_.data(), count_, sorted.data());
        std::sort(sorted.data(), sorted.data() + count_);

        stats.valid = true;
        stats.p50_us = nearestRankUs(sorted, count_, 50u);
        stats.p95_us = nearestRankUs(sorted, count_, 95u);
        stats.p99_us = nearestRankUs(sorted, count_, 99u);
        stats.max_us = sorted[count_ - 1u] / 1000ULL;
        return stats;
    }

private:
    static uint64_t nearestRankUs(const std::array<uint64_t, Capacity>& sorted,
                                  uint32_t count,
                                  uint32_t percentile) {
        const size_t rank = (static_cast<size_t>(percentile) * count + 99u) / 100u;
        const size_t idx = (rank > 0u) ? (rank - 1u) : 0u;
        return sorted[idx] / 1000ULL;
    }

    std::array<uint64_t, Capacity> samples_ns_{};
    uint32_t count_ = 0;
    uint32_t overflow_ = 0;
};

struct AudioMetricsSnapshot {
    uint32_t stream_generation = 0;
    bool stream_open = false;
    uint32_t sample_rate_hz = 0;
    uint32_t frames_per_burst = 0;
    uint32_t target_fill_frames = 0;
    uint32_t queued_frames = 0;
    bool xruns_supported = false;
    uint64_t xruns = 0;
    uint64_t underrun_callbacks = 0;
    uint64_t dropped_input_frames = 0;
    uint64_t restart_attempts = 0;
};

struct CounterDelta {
    bool available = false;
    uint64_t value = 0;
};

struct AudioWindowReport {
    bool valid = false;
    uint32_t stream_generation = 0;
    bool stream_open = false;
    uint32_t sample_rate_hz = 0;
    uint32_t frames_per_burst = 0;
    uint32_t target_fill_frames = 0;
    bool queued_valid = false;
    uint32_t queued_min_frames = 0;
    uint32_t queued_max_frames = 0;
    CounterDelta xruns_delta{};
    CounterDelta underrun_callbacks_delta{};
    CounterDelta dropped_input_frames_delta{};
    CounterDelta restart_attempts_delta{};
};

struct RuntimeMetricsReport {
    uint64_t seq = 0;
    bool paused = false;
    bool surface_ready = false;
    uint64_t elapsed_ns = 0;
    uint64_t cycles = 0;
    uint64_t frames = 0;
    uint64_t presents = 0;
    uint64_t rewinds = 0;
    uint64_t deadline_resets = 0;
    DistributionStats work_us{};
    DistributionStats present_us{};
    DistributionStats present_interval_us{};
    AudioWindowReport audio{};
};

class RuntimeMetrics {
public:
    RuntimeMetrics() = default;

    void reset(uint64_t now_ns, bool paused, bool surface_ready) {
        transition(now_ns, paused, surface_ready);
    }

    /* Drops any partial window and resets the previous presentation timestamp. */
    void transition(uint64_t now_ns, bool paused, bool surface_ready) {
        window_active_ = true;
        window_start_ns_ = now_ns;
        paused_ = paused;
        surface_ready_ = surface_ready;
        has_last_present_ = false;
        last_present_start_ns_ = 0;
        clearWindowCounters();
        resetAudioBaseline();
    }

    void recordLoopWork(uint64_t work_ns,
                        uint64_t cycles,
                        bool frame_completed,
                        bool rewind_captured,
                        bool deadline_reset) {
        work_dist_.addNs(work_ns);
        cycles_ += cycles;
        if (frame_completed) {
            ++frames_;
        }
        if (rewind_captured) {
            ++rewinds_;
        }
        if (deadline_reset) {
            ++deadline_resets_;
        }
    }

    void recordDeadlineReset() {
        ++deadline_resets_;
    }

    void recordPresent(uint64_t start_ns, uint64_t end_ns, bool active) {
        ++presents_;
        present_dist_.addNs(end_ns >= start_ns ? (end_ns - start_ns) : 0ULL);
        if (active) {
            if (has_last_present_ && start_ns >= last_present_start_ns_) {
                present_interval_dist_.addNs(start_ns - last_present_start_ns_);
            }
            last_present_start_ns_ = start_ns;
            has_last_present_ = true;
        }
    }

    void recordAudioSnapshot(const AudioMetricsSnapshot& snap) {
        has_audio_snapshot_ = true;
        last_audio_ = snap;

        if (!queued_valid_) {
            queued_valid_ = true;
            queued_min_frames_ = snap.queued_frames;
            queued_max_frames_ = snap.queued_frames;
        } else {
            queued_min_frames_ = std::min(queued_min_frames_, snap.queued_frames);
            queued_max_frames_ = std::max(queued_max_frames_, snap.queued_frames);
        }

        if (!audio_has_baseline_ || snap.stream_generation != audio_prev_.stream_generation) {
            audio_has_baseline_ = true;
            audio_prev_ = snap;
            xruns_delta_ = CounterDelta{.available = snap.xruns_supported, .value = 0};
            underrun_delta_ = CounterDelta{.available = true, .value = 0};
            dropped_delta_ = CounterDelta{.available = true, .value = 0};
            restart_delta_ = CounterDelta{.available = true, .value = 0};
            return;
        }

        accumulateCounter(snap.xruns_supported, snap.xruns,
                          audio_prev_.xruns_supported, audio_prev_.xruns, xruns_delta_);
        accumulateCounter(true, snap.underrun_callbacks,
                          always_supported_, audio_prev_.underrun_callbacks, underrun_delta_);
        accumulateCounter(true, snap.dropped_input_frames,
                          always_supported_, audio_prev_.dropped_input_frames, dropped_delta_);
        accumulateCounter(true, snap.restart_attempts,
                          always_supported_, audio_prev_.restart_attempts, restart_delta_);
    }

    bool maybeCloseWindow(uint64_t now_ns, RuntimeMetricsReport& out) {
        if (!window_active_ || now_ns < window_start_ns_) {
            return false;
        }
        const uint64_t elapsed_ns = now_ns - window_start_ns_;
        if (elapsed_ns < kMetricsWindowDurationNs) {
            return false;
        }

        out = RuntimeMetricsReport{};
        out.seq = ++seq_;
        out.paused = paused_;
        out.surface_ready = surface_ready_;
        out.elapsed_ns = elapsed_ns;
        out.cycles = cycles_;
        out.frames = frames_;
        out.presents = presents_;
        out.rewinds = rewinds_;
        out.deadline_resets = deadline_resets_;
        out.work_us = work_dist_.summarize();
        out.present_us = present_dist_.summarize();
        out.present_interval_us = present_interval_dist_.summarize();

        if (has_audio_snapshot_) {
            out.audio.valid = true;
            out.audio.stream_generation = last_audio_.stream_generation;
            out.audio.stream_open = last_audio_.stream_open;
            out.audio.sample_rate_hz = last_audio_.sample_rate_hz;
            out.audio.frames_per_burst = last_audio_.frames_per_burst;
            out.audio.target_fill_frames = last_audio_.target_fill_frames;
            out.audio.queued_valid = queued_valid_;
            out.audio.queued_min_frames = queued_min_frames_;
            out.audio.queued_max_frames = queued_max_frames_;
            out.audio.xruns_delta = xruns_delta_;
            out.audio.underrun_callbacks_delta = underrun_delta_;
            out.audio.dropped_input_frames_delta = dropped_delta_;
            out.audio.restart_attempts_delta = restart_delta_;
        }

        window_start_ns_ = now_ns;
        clearWindowCounters();
        return true;
    }

    static size_t formatReport(const RuntimeMetricsReport& r, char* buf, size_t buf_size) {
        if (!buf || buf_size == 0) {
            return 0;
        }

        char work_buf[96];
        char pres_buf[96];
        char pint_buf[96];
        char audio_buf[256];

        formatDist(work_buf, sizeof(work_buf), r.work_us);
        formatDist(pres_buf, sizeof(pres_buf), r.present_us);
        formatDist(pint_buf, sizeof(pint_buf), r.present_interval_us);

        if (r.audio.valid) {
            char q_buf[48];
            if (r.audio.queued_valid) {
                std::snprintf(q_buf, sizeof(q_buf), "%u/%u",
                              r.audio.queued_min_frames, r.audio.queued_max_frames);
            } else {
                std::snprintf(q_buf, sizeof(q_buf), "na");
            }
            char xr_buf[32];
            char ur_buf[32];
            char dr_buf[32];
            char rs_buf[32];
            formatDelta(xr_buf, sizeof(xr_buf), r.audio.xruns_delta);
            formatDelta(ur_buf, sizeof(ur_buf), r.audio.underrun_callbacks_delta);
            formatDelta(dr_buf, sizeof(dr_buf), r.audio.dropped_input_frames_delta);
            formatDelta(rs_buf, sizeof(rs_buf), r.audio.restart_attempts_delta);

            std::snprintf(audio_buf, sizeof(audio_buf),
                          "agen=%u aopen=%d rate=%u burst=%u target=%u qmm=%s "
                          "dxrun=%s dund=%s ddrop=%s drst=%s",
                          r.audio.stream_generation,
                          r.audio.stream_open ? 1 : 0,
                          r.audio.sample_rate_hz,
                          r.audio.frames_per_burst,
                          r.audio.target_fill_frames,
                          q_buf,
                          xr_buf,
                          ur_buf,
                          dr_buf,
                          rs_buf);
        } else {
            std::snprintf(audio_buf, sizeof(audio_buf), "audio=na");
        }

        const int n = std::snprintf(
            buf, buf_size,
            "M13 seq=%llu state=%s surf=%d elapsed_ns=%llu cycles=%llu frames=%llu "
            "presents=%llu rewinds=%llu dreset=%llu work_us=%s pres_us=%s pint_us=%s %s",
            static_cast<unsigned long long>(r.seq),
            r.paused ? "paused" : "active",
            r.surface_ready ? 1 : 0,
            static_cast<unsigned long long>(r.elapsed_ns),
            static_cast<unsigned long long>(r.cycles),
            static_cast<unsigned long long>(r.frames),
            static_cast<unsigned long long>(r.presents),
            static_cast<unsigned long long>(r.rewinds),
            static_cast<unsigned long long>(r.deadline_resets),
            work_buf,
            pres_buf,
            pint_buf,
            audio_buf);
        if (n < 0) {
            buf[0] = '\0';
            return 0;
        }
        return std::min(static_cast<size_t>(n), buf_size - 1u);
    }

private:
    static void accumulateCounter(bool supported,
                                  uint64_t current,
                                  bool& prev_supported,
                                  uint64_t& prev_value,
                                  CounterDelta& delta) {
        if (!supported) {
            prev_supported = false;
            prev_value = 0;
            delta.available = false;
            delta.value = 0;
            return;
        }
        if (!prev_supported) {
            prev_supported = true;
            prev_value = current;
            delta.available = true;
            delta.value = 0;
            return;
        }
        if (current < prev_value) {
            prev_value = current;
            delta.available = true;
            delta.value = 0;
            return;
        }
        delta.available = true;
        delta.value += (current - prev_value);
        prev_value = current;
    }

    static void formatDist(char* buf, size_t buf_size, const DistributionStats& d) {
        if (!d.valid) {
            std::snprintf(buf, buf_size, "na(n=%u,ov=%u)", d.count, d.overflow);
            return;
        }
        std::snprintf(buf, buf_size, "%llu/%llu/%llu/%llu(n=%u,ov=%u)",
                      static_cast<unsigned long long>(d.p50_us),
                      static_cast<unsigned long long>(d.p95_us),
                      static_cast<unsigned long long>(d.p99_us),
                      static_cast<unsigned long long>(d.max_us),
                      d.count,
                      d.overflow);
    }

    static void formatDelta(char* buf, size_t buf_size, const CounterDelta& d) {
        if (!d.available) {
            std::snprintf(buf, buf_size, "na");
            return;
        }
        std::snprintf(buf, buf_size, "%llu", static_cast<unsigned long long>(d.value));
    }

    void clearWindowCounters() {
        cycles_ = 0;
        frames_ = 0;
        presents_ = 0;
        rewinds_ = 0;
        deadline_resets_ = 0;
        work_dist_.reset();
        present_dist_.reset();
        present_interval_dist_.reset();
        queued_valid_ = false;
        queued_min_frames_ = 0;
        queued_max_frames_ = 0;
        has_audio_snapshot_ = false;
        xruns_delta_ = CounterDelta{.available = audio_has_baseline_ && audio_prev_.xruns_supported, .value = 0};
        underrun_delta_ = CounterDelta{.available = audio_has_baseline_, .value = 0};
        dropped_delta_ = CounterDelta{.available = audio_has_baseline_, .value = 0};
        restart_delta_ = CounterDelta{.available = audio_has_baseline_, .value = 0};
    }

    void resetAudioBaseline() {
        audio_has_baseline_ = false;
        audio_prev_ = AudioMetricsSnapshot{};
        always_supported_ = true;
        xruns_delta_ = CounterDelta{};
        underrun_delta_ = CounterDelta{};
        dropped_delta_ = CounterDelta{};
        restart_delta_ = CounterDelta{};
    }

    bool window_active_ = false;
    uint64_t window_start_ns_ = 0;
    uint64_t seq_ = 0;
    bool paused_ = false;
    bool surface_ready_ = false;

    uint64_t cycles_ = 0;
    uint64_t frames_ = 0;
    uint64_t presents_ = 0;
    uint64_t rewinds_ = 0;
    uint64_t deadline_resets_ = 0;

    bool has_last_present_ = false;
    uint64_t last_present_start_ns_ = 0;

    FixedDistribution<> work_dist_{};
    FixedDistribution<> present_dist_{};
    FixedDistribution<> present_interval_dist_{};

    bool has_audio_snapshot_ = false;
    AudioMetricsSnapshot last_audio_{};
    bool queued_valid_ = false;
    uint32_t queued_min_frames_ = 0;
    uint32_t queued_max_frames_ = 0;

    bool audio_has_baseline_ = false;
    AudioMetricsSnapshot audio_prev_{};
    bool always_supported_ = true;
    CounterDelta xruns_delta_{};
    CounterDelta underrun_delta_{};
    CounterDelta dropped_delta_{};
    CounterDelta restart_delta_{};
};

} // namespace recomp

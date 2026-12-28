#pragma once

#include <algorithm>
#include <atomic>
#include <cstdint>

namespace recomp {

inline constexpr uint32_t kGbSystemClockHz = 4'194'304u;
inline constexpr uint32_t kGbFrameCycleBudget = 70'224u;
inline constexpr uint64_t kNsPerSecond = 1'000'000'000ULL;
inline constexpr uint64_t kMaxDeadlineLatenessNs = 50'000'000ULL;
inline constexpr uint64_t kNominalFrameDurationNs =
    (static_cast<uint64_t>(kGbFrameCycleBudget) * kNsPerSecond) / kGbSystemClockHz;
inline constexpr uint32_t kUncappedSpeedPercent = 0u;
inline constexpr uint32_t kNormalSpeedPercent = 100u;
inline constexpr uint32_t kMaxCappedSpeedPercent = 1000u;

inline constexpr uint32_t sanitizeSpeedPercent(uint32_t speed_percent) {
    if (speed_percent == kUncappedSpeedPercent) {
        return kUncappedSpeedPercent;
    }
    return std::clamp(speed_percent, kNormalSpeedPercent, kMaxCappedSpeedPercent);
}

struct PacingStep {
    uint64_t step_ns = 0;
    uint64_t deadline_ns = 0;
    uint64_t sleep_until_ns = 0;
    bool should_sleep = false;
    bool late_reset = false;
    bool zero_cycle_fallback = false;
};

class FramePacer {
public:
    FramePacer() = default;

    void reset(uint64_t now_ns) {
        rebase_requested_.store(false, std::memory_order_release);
        initialized_ = true;
        speed_percent_ = kNormalSpeedPercent;
        deadline_ns_ = now_ns;
        rem_num_ = 0;
        rebase_count_ = 0;
        late_reset_count_ = 0;
    }

    bool setSpeedPercent(uint32_t speed_percent, uint64_t now_ns) {
        const uint32_t sanitized = sanitizeSpeedPercent(speed_percent);
        if (sanitized == speed_percent_) {
            return false;
        }
        speed_percent_ = sanitized;
        rebase(now_ns);
        return true;
    }

    uint32_t speedPercent() const { return speed_percent_; }

    void requestRebase() {
        rebase_requested_.store(true, std::memory_order_release);
    }

    bool consumePendingRebase(uint64_t now_ns) {
        if (rebase_requested_.exchange(false, std::memory_order_acq_rel)) {
            rebase(now_ns);
            return true;
        }
        return false;
    }

    void rebase(uint64_t now_ns) {
        rebase_requested_.store(false, std::memory_order_release);
        initialized_ = true;
        deadline_ns_ = now_ns;
        rem_num_ = 0;
        ++rebase_count_;
    }

    PacingStep advance(uint32_t ran_cycles, uint64_t now_ns) {
        if (!initialized_) {
            initialized_ = true;
            deadline_ns_ = now_ns;
            rem_num_ = 0;
        }

        PacingStep out{};
        if (speed_percent_ == kUncappedSpeedPercent) {
            deadline_ns_ = now_ns;
            rem_num_ = 0;
            out.step_ns = 0;
            out.deadline_ns = deadline_ns_;
            out.should_sleep = false;
            out.zero_cycle_fallback = (ran_cycles == 0u);
            return out;
        }

        if (ran_cycles > 0u) {
            if (speed_percent_ == kNormalSpeedPercent) {
                const uint64_t cycles = static_cast<uint64_t>(ran_cycles);
                const uint64_t sec_whole = cycles / kGbSystemClockHz;
                const uint64_t sec_rem = cycles % kGbSystemClockHz;
                const uint64_t num = sec_rem * kNsPerSecond + rem_num_;
                out.step_ns = sec_whole * kNsPerSecond + (num / kGbSystemClockHz);
                rem_num_ = num % kGbSystemClockHz;
            } else {
                const uint64_t denom =
                    static_cast<uint64_t>(kGbSystemClockHz) * static_cast<uint64_t>(speed_percent_);
                const uint64_t scaled_cycles = static_cast<uint64_t>(ran_cycles) * 100ULL;
                const uint64_t sec_whole = scaled_cycles / denom;
                const uint64_t sec_rem = scaled_cycles % denom;
                const uint64_t num = sec_rem * kNsPerSecond + rem_num_;
                out.step_ns = sec_whole * kNsPerSecond + (num / denom);
                rem_num_ = num % denom;
            }
        } else {
            out.step_ns = (speed_percent_ == kNormalSpeedPercent)
                ? kNominalFrameDurationNs
                : (kNominalFrameDurationNs * 100ULL) / static_cast<uint64_t>(speed_percent_);
            out.zero_cycle_fallback = true;
        }

        deadline_ns_ += out.step_ns;
        if (deadline_ns_ > now_ns) {
            out.should_sleep = true;
            out.sleep_until_ns = deadline_ns_;
        } else {
            const uint64_t lateness_ns = now_ns - deadline_ns_;
            if (lateness_ns > kMaxDeadlineLatenessNs) {
                deadline_ns_ = now_ns;
                rem_num_ = 0;
                out.late_reset = true;
                ++late_reset_count_;
            }
        }

        out.deadline_ns = deadline_ns_;
        return out;
    }

    bool isInitialized() const { return initialized_; }
    uint64_t deadlineNs() const { return deadline_ns_; }
    uint64_t remainderNumerator() const { return rem_num_; }
    uint64_t rebaseCount() const { return rebase_count_; }
    uint64_t lateResetCount() const { return late_reset_count_; }

private:
    std::atomic<bool> rebase_requested_{false};
    bool initialized_ = false;
    uint32_t speed_percent_ = kNormalSpeedPercent;
    uint64_t deadline_ns_ = 0;
    uint64_t rem_num_ = 0;
    uint64_t rebase_count_ = 0;
    uint64_t late_reset_count_ = 0;
};

struct PausedDrawPlan {
    bool should_draw = false;
    bool refresh_rgba = false;
    uint64_t target_redraw_gen = 0;
    uint64_t target_rgba_gen = 0;
};

class PausedRedrawState {
public:
    PausedRedrawState() = default;

    void reset() {
        has_frame_.store(false, std::memory_order_release);
        redraw_gen_.store(0, std::memory_order_release);
        rgba_gen_.store(0, std::memory_order_release);
        presented_gen_ = 0;
        refreshed_rgba_gen_ = 0;
    }

    void markFrameAvailable() {
        has_frame_.store(true, std::memory_order_release);
    }

    bool hasFrame() const {
        return has_frame_.load(std::memory_order_acquire);
    }

    void invalidate(bool refresh_rgba) {
        /* Update rgba_gen_ before redraw_gen_ so an acquire load of redraw_gen_
         * followed by rgba_gen_ always observes the matching RGBA refresh request. */
        if (refresh_rgba) {
            rgba_gen_.fetch_add(1, std::memory_order_release);
        }
        redraw_gen_.fetch_add(1, std::memory_order_release);
    }

    PausedDrawPlan beginDraw(bool surface_ready) const {
        PausedDrawPlan plan{};
        if (!surface_ready || !has_frame_.load(std::memory_order_acquire)) {
            return plan;
        }
        const uint64_t target_redraw = redraw_gen_.load(std::memory_order_acquire);
        if (target_redraw == presented_gen_) {
            return plan;
        }
        const uint64_t target_rgba = rgba_gen_.load(std::memory_order_acquire);
        plan.should_draw = true;
        plan.refresh_rgba = (target_rgba != refreshed_rgba_gen_);
        plan.target_redraw_gen = target_redraw;
        plan.target_rgba_gen = target_rgba;
        return plan;
    }

    void commitDraw(const PausedDrawPlan& plan, bool rgba_refreshed) {
        if (!plan.should_draw) {
            return;
        }
        if (plan.refresh_rgba && rgba_refreshed) {
            refreshed_rgba_gen_ = plan.target_rgba_gen;
        }
        presented_gen_ = plan.target_redraw_gen;
    }

    uint64_t pendingRedrawGen() const {
        return redraw_gen_.load(std::memory_order_acquire);
    }

    uint64_t presentedGen() const {
        return presented_gen_;
    }

    uint64_t pendingRgbaGen() const {
        return rgba_gen_.load(std::memory_order_acquire);
    }

    uint64_t refreshedRgbaGen() const {
        return refreshed_rgba_gen_;
    }

private:
    std::atomic<bool> has_frame_{false};
    std::atomic<uint64_t> redraw_gen_{0};
    std::atomic<uint64_t> rgba_gen_{0};
    uint64_t presented_gen_ = 0;
    uint64_t refreshed_rgba_gen_ = 0;
};

} // namespace recomp

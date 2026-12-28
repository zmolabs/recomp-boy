#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <mutex>

namespace recomp {

constexpr uint32_t kDefaultTurboHalfPeriodFrames = 3u;
constexpr uint32_t kMinTurboHalfPeriodFrames = 1u;
constexpr uint32_t kMaxTurboHalfPeriodFrames = 60u;
constexpr uint32_t kDefaultPulseFrames = 4u;
constexpr uint32_t kMaxPulseFrames = 60u;

/**
 * Deterministic frame-synced turbo and one-shot input pulse generator.
 *
 * Thread-safe between UI/input setters and the emulation loop stepper.
 * Each turbo bit starts pressed immediately on a 0 -> 1 edge (phase 0) and
 * toggles every half_period_frames completed Game Boy frames. One-shot pulse
 * bits stay asserted for a fixed number of completed frames and then clear.
 */
class TurboInputState {
public:
    void setNormalMask(uint8_t mask) {
        std::lock_guard<std::mutex> lock(mutex_);
        normal_mask_ = mask;
    }

    void setTurboMask(uint8_t mask) {
        std::lock_guard<std::mutex> lock(mutex_);
        for (uint32_t bit = 0; bit < 8u; ++bit) {
            const uint8_t bit_mask = static_cast<uint8_t>(1u << bit);
            const bool was_set = (turbo_mask_ & bit_mask) != 0;
            const bool now_set = (mask & bit_mask) != 0;
            if (!now_set || !was_set) {
                turbo_phase_[bit] = 0u;
            }
        }
        turbo_mask_ = mask;
    }

    void setHalfPeriodFrames(uint32_t frames) {
        std::lock_guard<std::mutex> lock(mutex_);
        half_period_frames_ = std::clamp(
            frames, kMinTurboHalfPeriodFrames, kMaxTurboHalfPeriodFrames);
        const uint32_t full_period = half_period_frames_ * 2u;
        for (uint32_t& phase : turbo_phase_) {
            if (phase >= full_period) {
                phase %= full_period;
            }
        }
    }

    uint32_t halfPeriodFrames() const {
        std::lock_guard<std::mutex> lock(mutex_);
        return half_period_frames_;
    }

    void pulseBits(uint8_t mask, uint32_t frames = kDefaultPulseFrames) {
        if (mask == 0u || frames == 0u) return;
        const uint32_t clamped = std::clamp(frames, 1u, kMaxPulseFrames);
        std::lock_guard<std::mutex> lock(mutex_);
        for (uint32_t bit = 0; bit < 8u; ++bit) {
            const uint8_t bit_mask = static_cast<uint8_t>(1u << bit);
            if ((mask & bit_mask) != 0 && pulse_frames_[bit] < clamped) {
                pulse_frames_[bit] = clamped;
            }
        }
    }

    /** Clears active normal, turbo, phase, and pulse state while preserving cadence config. */
    void resetInputs() {
        std::lock_guard<std::mutex> lock(mutex_);
        normal_mask_ = 0u;
        turbo_mask_ = 0u;
        turbo_phase_.fill(0u);
        pulse_frames_.fill(0u);
    }

    /** Clears turbo phases and one-shot pulses (e.g., on pause) without discarding config. */
    void clearTransient() {
        std::lock_guard<std::mutex> lock(mutex_);
        turbo_phase_.fill(0u);
        pulse_frames_.fill(0u);
    }

    /** Returns the effective active-HIGH joypad bitmask for the current frame. */
    uint8_t currentMask() const {
        std::lock_guard<std::mutex> lock(mutex_);
        uint8_t mask = normal_mask_;
        for (uint32_t bit = 0; bit < 8u; ++bit) {
            const uint8_t bit_mask = static_cast<uint8_t>(1u << bit);
            if ((turbo_mask_ & bit_mask) != 0 && turbo_phase_[bit] < half_period_frames_) {
                mask |= bit_mask;
            }
            if (pulse_frames_[bit] > 0u) {
                mask |= bit_mask;
            }
        }
        return mask;
    }

    /** Advances turbo phase and one-shot pulse counters after a completed Game Boy frame. */
    void onFrameCompleted() {
        std::lock_guard<std::mutex> lock(mutex_);
        const uint32_t full_period = half_period_frames_ * 2u;
        for (uint32_t bit = 0; bit < 8u; ++bit) {
            const uint8_t bit_mask = static_cast<uint8_t>(1u << bit);
            if ((turbo_mask_ & bit_mask) != 0) {
                turbo_phase_[bit] = (turbo_phase_[bit] + 1u) % full_period;
            } else {
                turbo_phase_[bit] = 0u;
            }
            if (pulse_frames_[bit] > 0u) {
                --pulse_frames_[bit];
            }
        }
    }

private:
    mutable std::mutex mutex_;
    uint8_t normal_mask_ = 0u;
    uint8_t turbo_mask_ = 0u;
    uint32_t half_period_frames_ = kDefaultTurboHalfPeriodFrames;
    std::array<uint32_t, 8> turbo_phase_{};
    std::array<uint32_t, 8> pulse_frames_{};
};

} // namespace recomp

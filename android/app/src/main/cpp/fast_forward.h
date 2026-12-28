#pragma once

#include <atomic>
#include <cstdint>

#include "frame_pacer.h"

namespace recomp {

enum class FastForwardAudioMode : int32_t {
    Mute = 0,
    Pitched = 1,
};

inline constexpr uint32_t kDefaultFastForwardSpeedPercent = 300u;

inline constexpr FastForwardAudioMode sanitizeFastForwardAudioMode(int32_t raw_mode) {
    return raw_mode == static_cast<int32_t>(FastForwardAudioMode::Pitched)
        ? FastForwardAudioMode::Pitched
        : FastForwardAudioMode::Mute;
}

struct FastForwardSnapshot {
    bool active = false;
    uint32_t configured_speed_percent = kDefaultFastForwardSpeedPercent;
    uint32_t effective_speed_percent = kNormalSpeedPercent;
    FastForwardAudioMode configured_audio_mode = FastForwardAudioMode::Mute;
    bool audio_muted = false;
    uint32_t audio_decimation_speed_percent = kNormalSpeedPercent;
    uint64_t generation = 0;
};

/*
 * Lock-free atomic fast-forward state shared between UI/JNI threads and the
 * emulation thread. Packs active flag, speed_percent, audio_mode, and a 43-bit
 * monotonic generation counter into a single 64-bit atomic word so snapshots
 * are always tear-free.
 */
class FastForwardState {
public:
    FastForwardState()
        : packed_(pack(false, kDefaultFastForwardSpeedPercent, FastForwardAudioMode::Mute, 0ULL)) {}

    void setActive(bool active) {
        uint64_t cur = packed_.load(std::memory_order_acquire);
        for (;;) {
            if (unpackActive(cur) == active) {
                return;
            }
            const uint64_t next = pack(
                active,
                unpackSpeed(cur),
                unpackAudio(cur),
                unpackGen(cur) + 1ULL);
            if (packed_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
                return;
            }
        }
    }

    void setConfig(uint32_t speed_percent, FastForwardAudioMode audio_mode) {
        const uint32_t sanitized_speed = sanitizeSpeedPercent(speed_percent);
        uint64_t cur = packed_.load(std::memory_order_acquire);
        for (;;) {
            if (unpackSpeed(cur) == sanitized_speed && unpackAudio(cur) == audio_mode) {
                return;
            }
            const uint64_t next = pack(
                unpackActive(cur),
                sanitized_speed,
                audio_mode,
                unpackGen(cur) + 1ULL);
            if (packed_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
                return;
            }
        }
    }

    /* Deactivates fast forward on cart load/unload while preserving user config. */
    void resetActive() {
        setActive(false);
    }

    FastForwardSnapshot snapshot() const {
        const uint64_t cur = packed_.load(std::memory_order_acquire);
        FastForwardSnapshot s{};
        s.active = unpackActive(cur);
        s.configured_speed_percent = unpackSpeed(cur);
        s.configured_audio_mode = unpackAudio(cur);
        s.generation = unpackGen(cur);

        if (!s.active) {
            s.effective_speed_percent = kNormalSpeedPercent;
            s.audio_muted = false;
            s.audio_decimation_speed_percent = kNormalSpeedPercent;
            return s;
        }

        s.effective_speed_percent = s.configured_speed_percent;
        const bool uncapped = (s.configured_speed_percent == kUncappedSpeedPercent);
        if (s.configured_audio_mode == FastForwardAudioMode::Mute || uncapped) {
            s.audio_muted = true;
            s.audio_decimation_speed_percent = kNormalSpeedPercent;
        } else {
            s.audio_muted = false;
            s.audio_decimation_speed_percent = s.configured_speed_percent;
        }
        return s;
    }

private:
    static constexpr uint64_t kActiveMask = 1ULL;
    static constexpr unsigned kSpeedShift = 1u;
    static constexpr uint64_t kSpeedMask = 0xFFFFULL;
    static constexpr unsigned kAudioShift = 17u;
    static constexpr uint64_t kAudioMask = 0xFULL;
    static constexpr unsigned kGenShift = 21u;
    static constexpr uint64_t kGenMask = (1ULL << 43u) - 1ULL;

    static constexpr uint64_t pack(bool active,
                                   uint32_t speed_percent,
                                   FastForwardAudioMode audio_mode,
                                   uint64_t gen) {
        return (active ? 1ULL : 0ULL) |
               ((static_cast<uint64_t>(speed_percent) & kSpeedMask) << kSpeedShift) |
               ((static_cast<uint64_t>(static_cast<uint32_t>(audio_mode)) & kAudioMask) << kAudioShift) |
               ((gen & kGenMask) << kGenShift);
    }

    static constexpr bool unpackActive(uint64_t v) {
        return (v & kActiveMask) != 0ULL;
    }

    static constexpr uint32_t unpackSpeed(uint64_t v) {
        return static_cast<uint32_t>((v >> kSpeedShift) & kSpeedMask);
    }

    static constexpr FastForwardAudioMode unpackAudio(uint64_t v) {
        return sanitizeFastForwardAudioMode(static_cast<int32_t>((v >> kAudioShift) & kAudioMask));
    }

    static constexpr uint64_t unpackGen(uint64_t v) {
        return (v >> kGenShift) & kGenMask;
    }

    std::atomic<uint64_t> packed_;
};

/*
 * Emulation-thread-only helper that caps GL presentation to ~60 Hz and gates
 * rewind snapshot captures by wall-clock cadence while fast forward is active,
 * leaving normal 1x behavior bit-for-bit identical.
 */
class FastForwardThrottle {
public:
    void reset() {
        has_presented_ = false;
        last_present_ns_ = 0;
        has_rewind_ts_ = false;
        last_rewind_ns_ = 0;
    }

    /* Call when leaving fast forward so the very first 1x frame presents immediately. */
    void onExitFastForward() {
        has_presented_ = false;
    }

    bool shouldPresent(bool fast_forward_active, bool first_presented, uint64_t now_ns) {
        if (!fast_forward_active || !first_presented) {
            has_presented_ = true;
            last_present_ns_ = now_ns;
            return true;
        }
        if (!has_presented_ || now_ns < last_present_ns_ ||
            (now_ns - last_present_ns_) >= kNominalFrameDurationNs) {
            has_presented_ = true;
            last_present_ns_ = now_ns;
            return true;
        }
        return false;
    }

    bool shouldCaptureRewind(bool fast_forward_active,
                             uint64_t frame_counter,
                             uint32_t cadence,
                             uint64_t now_ns) {
        if (cadence == 0u) {
            return false;
        }
        if (!fast_forward_active) {
            if ((frame_counter % static_cast<uint64_t>(cadence)) == 0ULL) {
                has_rewind_ts_ = true;
                last_rewind_ns_ = now_ns;
                return true;
            }
            return false;
        }

        const uint64_t min_interval_ns =
            (static_cast<uint64_t>(cadence) * kNsPerSecond) / 60ULL;
        if (!has_rewind_ts_) {
            has_rewind_ts_ = true;
            last_rewind_ns_ = now_ns;
            return false;
        }
        if (now_ns < last_rewind_ns_ || (now_ns - last_rewind_ns_) >= min_interval_ns) {
            last_rewind_ns_ = now_ns;
            return true;
        }
        return false;
    }

private:
    bool has_presented_ = false;
    uint64_t last_present_ns_ = 0;
    bool has_rewind_ts_ = false;
    uint64_t last_rewind_ns_ = 0;
};

} // namespace recomp

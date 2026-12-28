#include "fast_forward.h"

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <thread>

#define CHECK(cond)                                                              \
    do {                                                                         \
        if (!(cond)) {                                                           \
            std::fprintf(stderr, "CHECK FAILED at %s:%d: %s\n",                  \
                         __FILE__, __LINE__, #cond);                             \
            std::exit(1);                                                        \
        }                                                                        \
    } while (0)

namespace {

constexpr uint64_t kMs = 1'000'000ULL;
constexpr uint64_t kSec = 1'000'000'000ULL;

void testStateDefaultsAndTransitions() {
    recomp::FastForwardState state;

    recomp::FastForwardSnapshot s = state.snapshot();
    CHECK(!s.active);
    CHECK(s.configured_speed_percent == 300u);
    CHECK(s.effective_speed_percent == 100u);
    CHECK(s.configured_audio_mode == recomp::FastForwardAudioMode::Mute);
    CHECK(!s.audio_muted);
    CHECK(s.audio_decimation_speed_percent == 100u);
    CHECK(s.generation == 0ULL);

    // No-op update does not bump generation.
    state.setActive(false);
    state.setConfig(300u, recomp::FastForwardAudioMode::Mute);
    CHECK(state.snapshot().generation == 0ULL);

    // Activate at default 3x Mute.
    state.setActive(true);
    s = state.snapshot();
    CHECK(s.active);
    CHECK(s.effective_speed_percent == 300u);
    CHECK(s.audio_muted);
    CHECK(s.audio_decimation_speed_percent == 100u);
    CHECK(s.generation == 1ULL);

    // Switch to Pitched at 4x while active.
    state.setConfig(400u, recomp::FastForwardAudioMode::Pitched);
    s = state.snapshot();
    CHECK(s.active);
    CHECK(s.configured_speed_percent == 400u);
    CHECK(s.effective_speed_percent == 400u);
    CHECK(!s.audio_muted);
    CHECK(s.audio_decimation_speed_percent == 400u);
    CHECK(s.generation == 2ULL);

    // Max (uncapped = 0) forces audio mute even when Pitched is configured.
    state.setConfig(0u, recomp::FastForwardAudioMode::Pitched);
    s = state.snapshot();
    CHECK(s.active);
    CHECK(s.configured_speed_percent == 0u);
    CHECK(s.effective_speed_percent == 0u);
    CHECK(s.configured_audio_mode == recomp::FastForwardAudioMode::Pitched);
    CHECK(s.audio_muted);
    CHECK(s.audio_decimation_speed_percent == 100u);
    CHECK(s.generation == 3ULL);

    // Out-of-range non-zero speed clamps to [100, 1000].
    state.setConfig(50u, recomp::FastForwardAudioMode::Pitched);
    CHECK(state.snapshot().configured_speed_percent == 100u);
    state.setConfig(5000u, recomp::FastForwardAudioMode::Pitched);
    CHECK(state.snapshot().configured_speed_percent == 1000u);

    // resetActive clears active but preserves user config.
    state.resetActive();
    s = state.snapshot();
    CHECK(!s.active);
    CHECK(s.configured_speed_percent == 1000u);
    CHECK(s.effective_speed_percent == 100u);
    CHECK(!s.audio_muted);
    CHECK(s.audio_decimation_speed_percent == 100u);
}

void testPresentationThrottle() {
    recomp::FastForwardThrottle throttle;

    // At 1x, every frame presents regardless of wall-clock spacing.
    uint64_t t = 10ULL * kSec;
    for (int i = 0; i < 10; ++i) {
        CHECK(throttle.shouldPresent(false, i > 0, t));
        t += 1ULL * kMs;
    }

    // First frame always presents even if fast forward is already active.
    throttle.reset();
    CHECK(throttle.shouldPresent(true, false, 1ULL * kSec));

    // During FF, frames closer than kNominalFrameDurationNs are skipped.
    uint64_t ff_t = 1ULL * kSec;
    int presented = 0;
    for (int i = 0; i < 60; ++i) {
        ff_t += 2ULL * kMs; // ~500 fps emulated (120 ms total -> ~7 presents at ~60 Hz)
        if (throttle.shouldPresent(true, true, ff_t)) {
            ++presented;
        }
    }
    CHECK(presented >= 6 && presented <= 8);

    // Exiting FF clears presentation timestamp so next 1x frame presents immediately.
    throttle.onExitFastForward();
    CHECK(throttle.shouldPresent(false, true, ff_t));
}

void testRewindThrottle() {
    recomp::FastForwardThrottle throttle;

    // At 1x with cadence 30, captures strictly on multiples of 30.
    int captures_1x = 0;
    uint64_t t = 1ULL * kSec;
    for (uint64_t frame = 1; frame <= 120; ++frame) {
        t += recomp::kNominalFrameDurationNs;
        if (throttle.shouldCaptureRewind(false, frame, 30u, t)) {
            CHECK((frame % 30ULL) == 0ULL);
            ++captures_1x;
        }
    }
    CHECK(captures_1x == 4);

    // During 10x FF (600 frames in 1 wall-clock second), wall-clock gating captures ~2 slots (500 ms interval).
    int captures_ff = 0;
    for (uint64_t frame = 121; frame <= 720; ++frame) {
        t += 1'666'667ULL; // 600 emulated fps -> 1.0 s total
        if (throttle.shouldCaptureRewind(true, frame, 30u, t)) {
            ++captures_ff;
        }
    }
    CHECK(captures_ff == 2);

    // Cadence 0 never captures.
    CHECK(!throttle.shouldCaptureRewind(false, 30u, 0u, t));
    CHECK(!throttle.shouldCaptureRewind(true, 30u, 0u, t + kSec));

    // Fresh throttle entering FF seeds timestamp and captures after 500 ms.
    throttle.reset();
    const uint64_t t0 = 5ULL * kSec;
    CHECK(!throttle.shouldCaptureRewind(true, 1u, 30u, t0));
    CHECK(!throttle.shouldCaptureRewind(true, 100u, 30u, t0 + 499ULL * kMs));
    CHECK(throttle.shouldCaptureRewind(true, 101u, 30u, t0 + 500ULL * kMs));
}

void testConcurrentSnapshotSafety() {
    recomp::FastForwardState state;
    std::atomic<bool> stop{false};

    std::thread writer([&]() {
        const uint32_t speeds[] = {150u, 200u, 300u, 400u, 800u, 0u};
        for (int i = 0; i < 50000; ++i) {
            state.setConfig(speeds[i % 6], (i % 2 == 0)
                ? recomp::FastForwardAudioMode::Mute
                : recomp::FastForwardAudioMode::Pitched);
            state.setActive((i % 3) != 0);
        }
        stop.store(true, std::memory_order_release);
    });

    uint64_t last_gen = 0;
    while (!stop.load(std::memory_order_acquire)) {
        const recomp::FastForwardSnapshot s = state.snapshot();
        CHECK(s.generation >= last_gen);
        last_gen = s.generation;
        if (!s.active) {
            CHECK(s.effective_speed_percent == 100u);
            CHECK(!s.audio_muted);
            CHECK(s.audio_decimation_speed_percent == 100u);
        } else if (s.configured_speed_percent == 0u ||
                   s.configured_audio_mode == recomp::FastForwardAudioMode::Mute) {
            CHECK(s.audio_muted);
            CHECK(s.audio_decimation_speed_percent == 100u);
        } else {
            CHECK(!s.audio_muted);
            CHECK(s.audio_decimation_speed_percent == s.configured_speed_percent);
        }
    }

    writer.join();
}

} // namespace

int main() {
    testStateDefaultsAndTransitions();
    testPresentationThrottle();
    testRewindThrottle();
    testConcurrentSnapshotSafety();
    std::printf("test_fast_forward: PASS\n");
    return 0;
}

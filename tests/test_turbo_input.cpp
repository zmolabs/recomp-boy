#include "turbo_input.h"

#include <cstdint>
#include <cstdio>
#include <cstdlib>

#define CHECK(cond)                                                              \
    do {                                                                         \
        if (!(cond)) {                                                           \
            std::fprintf(stderr, "CHECK FAILED at %s:%d: %s\n",                  \
                         __FILE__, __LINE__, #cond);                             \
            std::exit(1);                                                        \
        }                                                                        \
    } while (0)

namespace {

constexpr uint8_t kBitA = (1u << 4);
constexpr uint8_t kBitB = (1u << 5);
constexpr uint8_t kBitSelect = (1u << 6);
constexpr uint8_t kBitRight = (1u << 0);

void testCadence(uint32_t half_period) {
    recomp::TurboInputState state;
    state.setHalfPeriodFrames(half_period);
    CHECK(state.halfPeriodFrames() == half_period);
    CHECK(state.currentMask() == 0u);

    state.setTurboMask(kBitA);
    // Run three full periods: immediate ON for half_period frames, then OFF for half_period frames.
    for (uint32_t cycle = 0; cycle < 3u; ++cycle) {
        for (uint32_t f = 0; f < half_period; ++f) {
            CHECK(state.currentMask() == kBitA);
            state.onFrameCompleted();
        }
        for (uint32_t f = 0; f < half_period; ++f) {
            CHECK(state.currentMask() == 0u);
            state.onFrameCompleted();
        }
    }

    // Releasing stops immediately even mid-ON phase.
    CHECK(state.currentMask() == kBitA);
    state.setTurboMask(0u);
    CHECK(state.currentMask() == 0u);
}

void testIndependentPhasesAndRepressEdge() {
    recomp::TurboInputState state;
    state.setHalfPeriodFrames(3u);

    // Press Turbo A on frame 0; press Turbo B on frame 2 (offset phase).
    state.setTurboMask(kBitA);
    CHECK(state.currentMask() == kBitA); // A phase 0 (ON)
    state.onFrameCompleted();
    CHECK(state.currentMask() == kBitA); // A phase 1 (ON)
    state.onFrameCompleted();

    state.setTurboMask(kBitA | kBitB);
    CHECK(state.currentMask() == (kBitA | kBitB)); // A phase 2 (ON), B phase 0 (ON)
    state.onFrameCompleted();
    CHECK(state.currentMask() == kBitB); // A phase 3 (OFF), B phase 1 (ON)
    state.onFrameCompleted();
    CHECK(state.currentMask() == kBitB); // A phase 4 (OFF), B phase 2 (ON)
    state.onFrameCompleted();
    CHECK(state.currentMask() == 0u); // A phase 5 (OFF), B phase 3 (OFF)
    state.onFrameCompleted();
    CHECK(state.currentMask() == kBitA); // A phase 0 (ON), B phase 4 (OFF)

    // Release and immediately repress B between frames: B restarts at phase 0 (immediate ON).
    state.setTurboMask(kBitA);
    state.setTurboMask(kBitA | kBitB);
    CHECK(state.currentMask() == (kBitA | kBitB));
}

void testNormalAndTurboOrBehavior() {
    recomp::TurboInputState state;
    state.setHalfPeriodFrames(2u);
    state.setNormalMask(kBitRight | kBitA);
    state.setTurboMask(kBitA | kBitB);

    // Frame 0-1: A + B + Right.
    for (int i = 0; i < 2; ++i) {
        CHECK(state.currentMask() == (kBitRight | kBitA | kBitB));
        state.onFrameCompleted();
    }
    // Frame 2-3: Turbo OFF, but normal A + Right stay asserted.
    for (int i = 0; i < 2; ++i) {
        CHECK(state.currentMask() == (kBitRight | kBitA));
        state.onFrameCompleted();
    }
    // Releasing normal A lets Turbo A resume pulsing without disturbing phase.
    state.setNormalMask(kBitRight);
    CHECK(state.currentMask() == (kBitRight | kBitA | kBitB));
}

void testOneShotPulseAndExtension() {
    recomp::TurboInputState state;
    state.pulseBits(kBitSelect, 4u);

    // Without completed frames (e.g. LCD-off iteration), pulse remains active without decaying.
    CHECK(state.currentMask() == kBitSelect);
    CHECK(state.currentMask() == kBitSelect);

    for (int f = 0; f < 4; ++f) {
        CHECK(state.currentMask() == kBitSelect);
        state.onFrameCompleted();
    }
    CHECK(state.currentMask() == 0u);

    // Shorter pulse does not truncate a longer active pulse; longer pulse extends it.
    state.pulseBits(kBitSelect, 4u);
    state.onFrameCompleted(); // 3 remaining
    state.pulseBits(kBitSelect, 2u); // still 3 remaining
    for (int f = 0; f < 3; ++f) {
        CHECK(state.currentMask() == kBitSelect);
        state.onFrameCompleted();
    }
    CHECK(state.currentMask() == 0u);
}

void testResetAndPausePreservesCadence() {
    recomp::TurboInputState state;
    state.setHalfPeriodFrames(5u);
    state.setNormalMask(kBitRight);
    state.setTurboMask(kBitA);
    state.pulseBits(kBitSelect, 4u);
    state.onFrameCompleted();
    state.onFrameCompleted();

    // clearTransient clears pulse and resets turbo phase while keeping cadence.
    state.clearTransient();
    CHECK(state.halfPeriodFrames() == 5u);
    CHECK(state.currentMask() == (kBitRight | kBitA)); // turbo phase reset to 0

    // resetInputs clears normal, turbo, and pulse while keeping configured cadence.
    state.pulseBits(kBitSelect, 4u);
    state.resetInputs();
    CHECK(state.halfPeriodFrames() == 5u);
    CHECK(state.currentMask() == 0u);

    // Invalid cadence clamps safely.
    state.setHalfPeriodFrames(0u);
    CHECK(state.halfPeriodFrames() == recomp::kMinTurboHalfPeriodFrames);
    state.setHalfPeriodFrames(999u);
    CHECK(state.halfPeriodFrames() == recomp::kMaxTurboHalfPeriodFrames);
}

} // namespace

int main() {
    testCadence(2u);
    testCadence(3u);
    testCadence(5u);
    testIndependentPhasesAndRepressEdge();
    testNormalAndTurboOrBehavior();
    testOneShotPulseAndExtension();
    testResetAndPausePreservesCadence();
    std::printf("test_turbo_input: PASS\n");
    return 0;
}

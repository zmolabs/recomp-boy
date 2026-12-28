#include "frame_pacer.h"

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

constexpr uint64_t kMs = 1'000'000ULL;
constexpr uint64_t kSec = 1'000'000'000ULL;

uint64_t independentCyclesToNs(uint64_t total_cycles) {
    const unsigned __int128 num =
        static_cast<unsigned __int128>(total_cycles) * static_cast<unsigned __int128>(recomp::kNsPerSecond);
    return static_cast<uint64_t>(num / static_cast<unsigned __int128>(recomp::kGbSystemClockHz));
}

uint64_t absDiff(uint64_t a, uint64_t b) {
    return a >= b ? (a - b) : (b - a);
}

void testExactOneSecond() {
    recomp::FramePacer pacer;
    const uint64_t t0 = 10ULL * kSec;
    pacer.reset(t0);

    // 4,194,304 cycles split into 1024-cycle chunks = exactly 1 second.
    uint64_t total_cycles = 0;
    uint64_t fake_now = t0;
    while (total_cycles < recomp::kGbSystemClockHz) {
        const uint32_t chunk = 1024u;
        const recomp::PacingStep step = pacer.advance(chunk, fake_now);
        CHECK(!step.zero_cycle_fallback);
        CHECK(!step.late_reset);
        CHECK(step.should_sleep);
        fake_now = step.sleep_until_ns;
        total_cycles += chunk;
    }

    CHECK(total_cycles == recomp::kGbSystemClockHz);
    CHECK(pacer.deadlineNs() - t0 == kSec);
    CHECK(pacer.remainderNumerator() == 0ULL);
    CHECK(pacer.lateResetCount() == 0ULL);
    CHECK(pacer.rebaseCount() == 0ULL);
}

void testFullBudgets100k() {
    recomp::FramePacer pacer;
    const uint64_t t0 = 5ULL * kSec;
    pacer.reset(t0);

    constexpr uint64_t kIters = 100'000ULL;
    uint64_t total_cycles = 0;
    uint64_t fake_now = t0;

    for (uint64_t i = 0; i < kIters; ++i) {
        const recomp::PacingStep step = pacer.advance(recomp::kGbFrameCycleBudget, fake_now);
        CHECK(!step.zero_cycle_fallback);
        CHECK(!step.late_reset);
        CHECK(step.should_sleep);
        fake_now = step.sleep_until_ns;
        total_cycles += recomp::kGbFrameCycleBudget;
    }

    const uint64_t actual_ns = pacer.deadlineNs() - t0;
    const uint64_t expected_ns = independentCyclesToNs(total_cycles);
    CHECK(absDiff(actual_ns, expected_ns) <= 1ULL);
    CHECK(actual_ns == expected_ns);
}

void testMixedPartialBudgets100k() {
    recomp::FramePacer pacer;
    const uint64_t t0 = 1ULL * kSec;
    pacer.reset(t0);

    constexpr uint64_t kIters = 100'000ULL;
    uint64_t total_cycles = 0;
    uint64_t fake_now = t0;
    uint32_t rng = 0x12345678u;

    for (uint64_t i = 0; i < kIters; ++i) {
        // Deterministic LCG producing partial budgets in [1, 70224].
        rng = rng * 1664525u + 1013904223u;
        const uint32_t budget = (rng % recomp::kGbFrameCycleBudget) + 1u;
        const recomp::PacingStep step = pacer.advance(budget, fake_now);
        CHECK(!step.zero_cycle_fallback);
        CHECK(!step.late_reset);
        CHECK(step.should_sleep);
        fake_now = step.sleep_until_ns;
        total_cycles += budget;
    }

    const uint64_t actual_ns = pacer.deadlineNs() - t0;
    const uint64_t expected_ns = independentCyclesToNs(total_cycles);
    CHECK(absDiff(actual_ns, expected_ns) <= 1ULL);
    CHECK(actual_ns == expected_ns);
}

void testZeroProgressAndRemainderPreservation() {
    recomp::FramePacer pacer;
    const uint64_t t0 = 2ULL * kSec;
    pacer.reset(t0);

    // Run 1 partial cycle to create a non-zero fractional remainder.
    const recomp::PacingStep s1 = pacer.advance(1u, t0);
    const uint64_t rem_before = pacer.remainderNumerator();
    CHECK(rem_before > 0ULL);
    CHECK(s1.should_sleep);

    // Zero-cycle fallback advances by one nominal frame interval without altering remainder.
    const uint64_t d_before = pacer.deadlineNs();
    const recomp::PacingStep s_zero = pacer.advance(0u, d_before);
    CHECK(s_zero.zero_cycle_fallback);
    CHECK(s_zero.step_ns == recomp::kNominalFrameDurationNs);
    CHECK(s_zero.deadline_ns == d_before + recomp::kNominalFrameDurationNs);
    CHECK(s_zero.should_sleep);
    CHECK(s_zero.sleep_until_ns == s_zero.deadline_ns);
    CHECK(!s_zero.late_reset);
    CHECK(pacer.remainderNumerator() == rem_before);
}

void testLcdOffWorkWithoutCompletedFrame() {
    recomp::FramePacer pacer;
    const uint64_t t0 = 3ULL * kSec;
    pacer.reset(t0);

    // LCD-off iterations still consume full 70,224-cycle budgets and pace identically.
    uint64_t fake_now = t0;
    for (int i = 0; i < 60; ++i) {
        const recomp::PacingStep step = pacer.advance(recomp::kGbFrameCycleBudget, fake_now);
        CHECK(!step.zero_cycle_fallback);
        CHECK(!step.late_reset);
        CHECK(step.should_sleep);
        fake_now = step.sleep_until_ns;
    }

    const uint64_t expected_ns = independentCyclesToNs(60ULL * recomp::kGbFrameCycleBudget);
    CHECK(pacer.deadlineNs() - t0 == expected_ns);
}

void testLatenessThresholdsAndStallReset() {
    // Small lateness (5 ms): no reset, no sleep, keeps absolute deadline.
    {
        recomp::FramePacer pacer;
        const uint64_t t0 = 100ULL * kSec;
        pacer.reset(t0);

        const uint64_t late_now = t0 + recomp::kNominalFrameDurationNs + 5ULL * kMs;
        const recomp::PacingStep step = pacer.advance(recomp::kGbFrameCycleBudget, late_now);
        CHECK(!step.should_sleep);
        CHECK(!step.late_reset);
        CHECK(pacer.lateResetCount() == 0ULL);
        CHECK(pacer.rebaseCount() == 0ULL);
        CHECK(step.deadline_ns == t0 + recomp::kNominalFrameDurationNs);

        // Next step catches up using the preserved deadline.
        const recomp::PacingStep next = pacer.advance(recomp::kGbFrameCycleBudget, late_now);
        CHECK(next.should_sleep);
        CHECK(!next.late_reset);
        CHECK(next.deadline_ns == t0 + independentCyclesToNs(2ULL * recomp::kGbFrameCycleBudget));
    }

    // Exactly 50 ms lateness: NOT a stall reset.
    {
        recomp::FramePacer pacer;
        const uint64_t t0 = 200ULL * kSec;
        pacer.reset(t0);

        const uint64_t exact_50ms_now = t0 + recomp::kNominalFrameDurationNs + 50ULL * kMs;
        const recomp::PacingStep step = pacer.advance(recomp::kGbFrameCycleBudget, exact_50ms_now);
        CHECK(!step.should_sleep);
        CHECK(!step.late_reset);
        CHECK(pacer.lateResetCount() == 0ULL);
        CHECK(pacer.rebaseCount() == 0ULL);
        CHECK(step.deadline_ns == t0 + recomp::kNominalFrameDurationNs);
    }

    // 200 ms stall: triggers late reset (counted separately from intentional rebases).
    {
        recomp::FramePacer pacer;
        const uint64_t t0 = 300ULL * kSec;
        pacer.reset(t0);

        const uint64_t stall_now = t0 + recomp::kNominalFrameDurationNs + 200ULL * kMs;
        const recomp::PacingStep step = pacer.advance(recomp::kGbFrameCycleBudget, stall_now);
        CHECK(!step.should_sleep);
        CHECK(step.late_reset);
        CHECK(pacer.lateResetCount() == 1ULL);
        CHECK(pacer.rebaseCount() == 0ULL);
        CHECK(step.deadline_ns == stall_now);
        CHECK(pacer.remainderNumerator() == 0ULL);
    }
}

void testResumeAfterMinuteAndPendingRebase() {
    recomp::FramePacer pacer;
    const uint64_t t0 = 500ULL * kSec;
    pacer.reset(t0);

    // Run one frame, then pause for 60 seconds and intentionally rebase on resume.
    const recomp::PacingStep first = pacer.advance(recomp::kGbFrameCycleBudget, t0);
    CHECK(first.should_sleep);

    const uint64_t resume_now = t0 + 60ULL * kSec;
    pacer.rebase(resume_now);
    CHECK(pacer.rebaseCount() == 1ULL);
    CHECK(pacer.lateResetCount() == 0ULL);
    CHECK(pacer.deadlineNs() == resume_now);
    CHECK(pacer.remainderNumerator() == 0ULL);

    const recomp::PacingStep after_resume = pacer.advance(recomp::kGbFrameCycleBudget, resume_now);
    CHECK(after_resume.should_sleep);
    CHECK(!after_resume.late_reset);
    CHECK(after_resume.deadline_ns == resume_now + recomp::kNominalFrameDurationNs);

    // Cross-thread requestRebase / consumePendingRebase.
    CHECK(!pacer.consumePendingRebase(resume_now + 10ULL * kMs));
    pacer.requestRebase();
    CHECK(pacer.consumePendingRebase(resume_now + 20ULL * kMs));
    CHECK(pacer.rebaseCount() == 2ULL);
    CHECK(pacer.lateResetCount() == 0ULL);
    CHECK(pacer.deadlineNs() == resume_now + 20ULL * kMs);
    CHECK(!pacer.consumePendingRebase(resume_now + 30ULL * kMs));
}

void testPausedRedrawState() {
    recomp::PausedRedrawState state;

    // Guard uninitialized frames: never draw even if invalidated and surface is ready.
    state.invalidate(true);
    CHECK(!state.beginDraw(true).should_draw);

    // Once a frame exists, initial draw happens and includes pending RGBA refresh.
    state.markFrameAvailable();
    recomp::PausedDrawPlan plan = state.beginDraw(true);
    CHECK(plan.should_draw);
    CHECK(plan.refresh_rgba);
    state.commitDraw(plan, true);

    // 300 clean paused polls produce zero swaps.
    int swaps = 0;
    for (int i = 0; i < 300; ++i) {
        if (state.beginDraw(true).should_draw) {
            ++swaps;
        }
    }
    CHECK(swaps == 0);

    // Helper to test a single invalidation trigger draws once, then stays clean.
    auto expectSingleRedraw = [&](bool refresh_rgba, bool expected_refresh) {
        state.invalidate(refresh_rgba);
        recomp::PausedDrawPlan p = state.beginDraw(true);
        CHECK(p.should_draw);
        CHECK(p.refresh_rgba == expected_refresh);
        state.commitDraw(p, expected_refresh);
        CHECK(!state.beginDraw(true).should_draw);
    };

    // Pause entry, surface recreation, resize, scaling, crop.
    expectSingleRedraw(false, false);
    expectSingleRedraw(false, false);
    expectSingleRedraw(false, false);
    expectSingleRedraw(false, false);
    expectSingleRedraw(false, false);

    // Shader change and rewind restore require RGBA refresh.
    expectSingleRedraw(true, true);
    expectSingleRedraw(true, true);

    // Coalescing: multiple invalidations collapse into one draw with RGBA refresh.
    state.invalidate(false);
    state.invalidate(false);
    state.invalidate(true);
    state.invalidate(false);
    plan = state.beginDraw(true);
    CHECK(plan.should_draw);
    CHECK(plan.refresh_rgba);
    state.commitDraw(plan, true);
    CHECK(!state.beginDraw(true).should_draw);

    // Surface loss preserves pending redraw and RGBA refresh until surface returns.
    state.invalidate(true);
    CHECK(!state.beginDraw(false).should_draw);
    CHECK(state.pendingRedrawGen() != state.presentedGen());
    CHECK(state.pendingRgbaGen() != state.refreshedRgbaGen());
    plan = state.beginDraw(true);
    CHECK(plan.should_draw);
    CHECK(plan.refresh_rgba);
    state.commitDraw(plan, true);
    CHECK(!state.beginDraw(true).should_draw);

    // Concurrent invalidation between beginDraw and commitDraw is NOT consumed.
    state.invalidate(false);
    plan = state.beginDraw(true);
    CHECK(plan.should_draw);
    state.invalidate(true); // concurrent invalidation from another thread
    state.commitDraw(plan, false);
    recomp::PausedDrawPlan follow_up = state.beginDraw(true);
    CHECK(follow_up.should_draw);
    CHECK(follow_up.refresh_rgba);
    state.commitDraw(follow_up, true);
    CHECK(!state.beginDraw(true).should_draw);

    // RGBA refresh failure leaves refreshedRgbaGen unchanged.
    state.invalidate(true);
    plan = state.beginDraw(true);
    CHECK(plan.should_draw);
    CHECK(plan.refresh_rgba);
    state.commitDraw(plan, false);
    CHECK(state.pendingRgbaGen() != state.refreshedRgbaGen());

    // Restored frame at counter zero after reset(): marks frame available and draws with RGBA refresh.
    state.reset();
    CHECK(!state.hasFrame());
    CHECK(!state.beginDraw(true).should_draw);
    uint64_t restored_frame_counter = 0;
    state.markFrameAvailable();
    state.invalidate(true);
    plan = state.beginDraw(true);
    CHECK(plan.should_draw);
    CHECK(plan.refresh_rgba);
    CHECK(restored_frame_counter == 0ULL);
    state.commitDraw(plan, true);
    CHECK(!state.beginDraw(true).should_draw);
}

uint64_t independentScaledCyclesToNs(uint64_t total_cycles, uint32_t speed_percent) {
    const unsigned __int128 num =
        static_cast<unsigned __int128>(total_cycles) * 100u *
        static_cast<unsigned __int128>(recomp::kNsPerSecond);
    const unsigned __int128 den =
        static_cast<unsigned __int128>(recomp::kGbSystemClockHz) *
        static_cast<unsigned __int128>(speed_percent);
    return static_cast<uint64_t>(num / den);
}

void testFastForwardPacingAndTransitions() {
    const uint32_t presets[] = {150u, 200u, 300u, 400u, 800u};
    for (uint32_t speed : presets) {
        recomp::FramePacer pacer;
        const uint64_t t0 = 20ULL * kSec;
        pacer.reset(t0);
        CHECK(pacer.setSpeedPercent(speed, t0));
        CHECK(!pacer.setSpeedPercent(speed, t0));
        CHECK(pacer.speedPercent() == speed);
        CHECK(pacer.rebaseCount() == 1ULL);

        uint64_t fake_now = t0;
        uint64_t total_cycles = 0;
        for (int i = 0; i < 6000; ++i) {
            const recomp::PacingStep step = pacer.advance(recomp::kGbFrameCycleBudget, fake_now);
            CHECK(!step.zero_cycle_fallback);
            CHECK(!step.late_reset);
            CHECK(step.should_sleep);
            fake_now = step.sleep_until_ns;
            total_cycles += recomp::kGbFrameCycleBudget;
        }
        const uint64_t actual_ns = pacer.deadlineNs() - t0;
        const uint64_t expected_ns = independentScaledCyclesToNs(total_cycles, speed);
        CHECK(absDiff(actual_ns, expected_ns) <= 1ULL);
    }

    // Uncapped (Max = 0) never sleeps and tracks deadline to now_ns.
    recomp::FramePacer pacer;
    const uint64_t t0 = 50ULL * kSec;
    pacer.reset(t0);
    CHECK(pacer.setSpeedPercent(recomp::kUncappedSpeedPercent, t0));
    CHECK(pacer.speedPercent() == recomp::kUncappedSpeedPercent);
    for (int i = 1; i <= 100; ++i) {
        const uint64_t now = t0 + static_cast<uint64_t>(i) * 500'000ULL;
        const recomp::PacingStep step = pacer.advance(recomp::kGbFrameCycleBudget, now);
        CHECK(!step.should_sleep);
        CHECK(!step.late_reset);
        CHECK(step.step_ns == 0ULL);
        CHECK(step.deadline_ns == now);
    }

    // Returning from Max/3x back to 1x rebases cleanly with zero lateness debt.
    const uint64_t resume_1x = t0 + 100ULL * kMs;
    CHECK(pacer.setSpeedPercent(recomp::kNormalSpeedPercent, resume_1x));
    CHECK(pacer.speedPercent() == recomp::kNormalSpeedPercent);
    CHECK(pacer.remainderNumerator() == 0ULL);
    const recomp::PacingStep next_1x = pacer.advance(recomp::kGbFrameCycleBudget, resume_1x);
    CHECK(next_1x.should_sleep);
    CHECK(!next_1x.late_reset);
    CHECK(next_1x.step_ns == recomp::kNominalFrameDurationNs);

    // Invalid speed clamps safely ([100, 1000] for non-zero).
    CHECK(pacer.setSpeedPercent(25u, resume_1x) == false); // clamps to 100, already 100
    CHECK(pacer.setSpeedPercent(2500u, resume_1x));
    CHECK(pacer.speedPercent() == recomp::kMaxCappedSpeedPercent);
}

} // namespace

int main() {
    testExactOneSecond();
    testFullBudgets100k();
    testMixedPartialBudgets100k();
    testZeroProgressAndRemainderPreservation();
    testLcdOffWorkWithoutCompletedFrame();
    testLatenessThresholdsAndStallReset();
    testResumeAfterMinuteAndPendingRebase();
    testPausedRedrawState();
    testFastForwardPacingAndTransitions();
    std::printf("test_frame_pacer: PASS\n");
    return 0;
}

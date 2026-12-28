#include "runtime_metrics.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#define CHECK(cond)                                                              \
    do {                                                                         \
        if (!(cond)) {                                                           \
            std::fprintf(stderr, "CHECK FAILED at %s:%d: %s\n",                  \
                         __FILE__, __LINE__, #cond);                             \
            std::exit(1);                                                        \
        }                                                                        \
    } while (0)

namespace {

constexpr uint64_t kUs = 1000ULL;
constexpr uint64_t kMs = 1'000'000ULL;
constexpr uint64_t kSec = 1'000'000'000ULL;

void testPercentiles1To100() {
    recomp::RuntimeMetrics metrics;
    metrics.reset(0, false, true);

    // Feed 1..100 us in a non-sorted order to verify sorting.
    for (uint64_t i = 0; i < 100; ++i) {
        const uint64_t val_us = ((i * 37u) % 100u) + 1u;
        metrics.recordLoopWork(val_us * kUs, 70224u, true, (i % 30u) == 0u, false);
    }

    recomp::RuntimeMetricsReport r{};
    CHECK(!metrics.maybeCloseWindow(5u * kSec - 1u, r));
    CHECK(metrics.maybeCloseWindow(5u * kSec, r));
    CHECK(r.seq == 1u);
    CHECK(!r.paused);
    CHECK(r.surface_ready);
    CHECK(r.elapsed_ns == 5u * kSec);
    CHECK(r.cycles == 100u * 70224u);
    CHECK(r.frames == 100u);
    CHECK(r.rewinds == 4u);
    CHECK(r.deadline_resets == 0u);

    CHECK(r.work_us.valid);
    CHECK(r.work_us.count == 100u);
    CHECK(r.work_us.overflow == 0u);
    CHECK(r.work_us.p50_us == 50u);
    CHECK(r.work_us.p95_us == 95u);
    CHECK(r.work_us.p99_us == 99u);
    CHECK(r.work_us.max_us == 100u);

    CHECK(!r.present_us.valid);
    CHECK(r.present_us.count == 0u);
    CHECK(!r.present_interval_us.valid);
    CHECK(r.present_interval_us.count == 0u);
}

void testEmptyAndOverflow() {
    recomp::RuntimeMetrics metrics;
    metrics.reset(10u * kSec, true, false);

    // Empty idle window still emits at 5s.
    recomp::RuntimeMetricsReport r{};
    CHECK(metrics.maybeCloseWindow(15u * kSec, r));
    CHECK(r.seq == 1u);
    CHECK(r.paused);
    CHECK(!r.surface_ready);
    CHECK(r.frames == 0u);
    CHECK(r.presents == 0u);
    CHECK(!r.work_us.valid);
    CHECK(!r.present_us.valid);
    CHECK(!r.present_interval_us.valid);

    char line[512];
    recomp::RuntimeMetrics::formatReport(r, line, sizeof(line));
    CHECK(std::strstr(line, "work_us=na(n=0,ov=0)") != nullptr);
    CHECK(std::strstr(line, "pres_us=na(n=0,ov=0)") != nullptr);
    CHECK(std::strstr(line, "pint_us=na(n=0,ov=0)") != nullptr);
    CHECK(std::strstr(line, "audio=na") != nullptr);

    // Overflow beyond fixed capacity.
    constexpr uint32_t kExtra = 8u;
    for (uint32_t i = 0; i < static_cast<uint32_t>(recomp::kMetricsSampleCapacity) + kExtra; ++i) {
        metrics.recordLoopWork(250u * kUs, 0u, false, false, false);
    }
    CHECK(metrics.maybeCloseWindow(20u * kSec, r));
    CHECK(r.seq == 2u);
    CHECK(r.work_us.valid);
    CHECK(r.work_us.count == static_cast<uint32_t>(recomp::kMetricsSampleCapacity));
    CHECK(r.work_us.overflow == kExtra);
}

void testExactRolloverAndTransitions() {
    recomp::RuntimeMetrics metrics;
    metrics.reset(100u * kSec, false, true);

    metrics.recordPresent(100u * kSec + 10u * kMs, 100u * kSec + 12u * kMs, true);
    metrics.recordPresent(100u * kSec + 27u * kMs, 100u * kSec + 29u * kMs, true);

    // Exact 5s rollover check.
    recomp::RuntimeMetricsReport r{};
    CHECK(!metrics.maybeCloseWindow(104u * kSec + 999'999'999ULL, r));
    CHECK(metrics.maybeCloseWindow(105u * kSec, r));
    CHECK(r.seq == 1u);
    CHECK(r.presents == 2u);
    CHECK(r.present_interval_us.valid);
    CHECK(r.present_interval_us.count == 1u);
    CHECK(r.present_interval_us.p50_us == 17000u);

    // Partial active window followed by long pause transition.
    metrics.recordPresent(105u * kSec + 10u * kMs, 105u * kSec + 11u * kMs, true);
    metrics.transition(106u * kSec, true, true); // Drops partial window & resets last present.
    CHECK(!metrics.maybeCloseWindow(110u * kSec, r)); // Only 4s since transition.

    // Paused for 60s.
    metrics.recordPresent(111u * kSec, 111u * kSec + 2u * kMs, false);
    CHECK(metrics.maybeCloseWindow(166u * kSec, r));
    CHECK(r.seq == 2u);
    CHECK(r.paused);
    CHECK(r.elapsed_ns == 60u * kSec);
    CHECK(r.presents == 1u);
    CHECK(r.present_us.valid);
    CHECK(r.present_us.count == 1u);
    CHECK(!r.present_interval_us.valid); // Paused presents do not create active intervals.

    // Resume after pause: first active present must NOT span the pause gap.
    metrics.transition(166u * kSec + 50u * kMs, false, true);
    metrics.recordPresent(166u * kSec + 66u * kMs, 166u * kSec + 68u * kMs, true);
    metrics.recordPresent(166u * kSec + 83u * kMs, 166u * kSec + 85u * kMs, true);
    CHECK(metrics.maybeCloseWindow(171u * kSec + 50u * kMs, r));
    CHECK(r.seq == 3u);
    CHECK(!r.paused);
    CHECK(r.presents == 2u);
    CHECK(r.present_interval_us.valid);
    CHECK(r.present_interval_us.count == 1u);
    CHECK(r.present_interval_us.p50_us == 17000u);
    CHECK(r.present_interval_us.max_us == 17000u);
}

void testAudioDeltasRolloverUnavailableAndNewStream() {
    recomp::RuntimeMetrics metrics;
    metrics.reset(0, false, true);

    // Baseline snapshot on stream generation 1 with zero deltas preserved.
    recomp::AudioMetricsSnapshot s{};
    s.stream_generation = 1;
    s.stream_open = true;
    s.sample_rate_hz = 48000;
    s.frames_per_burst = 192;
    s.target_fill_frames = 1984;
    s.queued_frames = 1800;
    s.xruns_supported = true;
    s.xruns = 10;
    s.underrun_callbacks = 5;
    s.dropped_input_frames = 0;
    s.restart_attempts = 1;
    metrics.recordAudioSnapshot(s);

    // Unchanged counters -> zero deltas preserved!
    s.queued_frames = 2100;
    metrics.recordAudioSnapshot(s);

    recomp::RuntimeMetricsReport r{};
    CHECK(metrics.maybeCloseWindow(5u * kSec, r));
    CHECK(r.audio.valid);
    CHECK(r.audio.stream_generation == 1u);
    CHECK(r.audio.stream_open);
    CHECK(r.audio.sample_rate_hz == 48000u);
    CHECK(r.audio.frames_per_burst == 192u);
    CHECK(r.audio.target_fill_frames == 1984u);
    CHECK(r.audio.queued_valid);
    CHECK(r.audio.queued_min_frames == 1800u);
    CHECK(r.audio.queued_max_frames == 2100u);
    CHECK(r.audio.xruns_delta.available && r.audio.xruns_delta.value == 0u);
    CHECK(r.audio.underrun_callbacks_delta.available && r.audio.underrun_callbacks_delta.value == 0u);
    CHECK(r.audio.dropped_input_frames_delta.available && r.audio.dropped_input_frames_delta.value == 0u);
    CHECK(r.audio.restart_attempts_delta.available && r.audio.restart_attempts_delta.value == 0u);

    char line[512];
    recomp::RuntimeMetrics::formatReport(r, line, sizeof(line));
    CHECK(std::strstr(line, "dxrun=0") != nullptr);
    CHECK(std::strstr(line, "dund=0") != nullptr);
    CHECK(std::strstr(line, "ddrop=0") != nullptr);
    CHECK(std::strstr(line, "drst=0") != nullptr);

    // Window 2: normal deltas + counter decrease (rollover) on underrun_callbacks.
    s.queued_frames = 1500;
    s.xruns = 13;                // +3
    s.underrun_callbacks = 2;    // decreased from 5 -> baseline reset to 2, delta 0
    s.dropped_input_frames = 42; // +42
    s.restart_attempts = 1;      // +0
    metrics.recordAudioSnapshot(s);

    s.queued_frames = 1600;
    s.underrun_callbacks = 6;    // +4 after rollover reset
    metrics.recordAudioSnapshot(s);

    CHECK(metrics.maybeCloseWindow(10u * kSec, r));
    CHECK(r.audio.queued_min_frames == 1500u);
    CHECK(r.audio.queued_max_frames == 1600u);
    CHECK(r.audio.xruns_delta.available && r.audio.xruns_delta.value == 3u);
    CHECK(r.audio.underrun_callbacks_delta.available && r.audio.underrun_callbacks_delta.value == 4u);
    CHECK(r.audio.dropped_input_frames_delta.available && r.audio.dropped_input_frames_delta.value == 42u);
    CHECK(r.audio.restart_attempts_delta.available && r.audio.restart_attempts_delta.value == 0u);

    // Window 3: unavailable XRun and new stream generation.
    s.stream_generation = 2;
    s.sample_rate_hz = 44100;
    s.frames_per_burst = 256;
    s.queued_frames = 900;
    s.xruns_supported = false;
    s.xruns = 0;
    s.underrun_callbacks = 0;
    s.dropped_input_frames = 0;
    s.restart_attempts = 2;
    metrics.recordAudioSnapshot(s);

    s.queued_frames = 1200;
    s.underrun_callbacks = 1;
    s.dropped_input_frames = 5;
    metrics.recordAudioSnapshot(s);

    CHECK(metrics.maybeCloseWindow(15u * kSec, r));
    CHECK(r.audio.stream_generation == 2u);
    CHECK(r.audio.sample_rate_hz == 44100u);
    CHECK(r.audio.frames_per_burst == 256u);
    CHECK(r.audio.queued_min_frames == 900u);
    CHECK(r.audio.queued_max_frames == 1200u);
    CHECK(!r.audio.xruns_delta.available);
    CHECK(r.audio.underrun_callbacks_delta.available && r.audio.underrun_callbacks_delta.value == 1u);
    CHECK(r.audio.dropped_input_frames_delta.available && r.audio.dropped_input_frames_delta.value == 5u);
    CHECK(r.audio.restart_attempts_delta.available && r.audio.restart_attempts_delta.value == 0u);

    recomp::RuntimeMetrics::formatReport(r, line, sizeof(line));
    CHECK(std::strstr(line, "dxrun=na") != nullptr);
    CHECK(std::strstr(line, "agen=2") != nullptr);

    // Emit a representative synthetic line for handoff inspection.
    std::printf("Sample line: %s\n", line);
}

} // namespace

int main() {
    testPercentiles1To100();
    testEmptyAndOverflow();
    testExactRolloverAndTransitions();
    testAudioDeltasRolloverUnavailableAndNewStream();
    std::printf("All runtime_metrics tests passed.\n");
    return 0;
}

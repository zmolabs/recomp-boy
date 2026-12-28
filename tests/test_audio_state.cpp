#include "audio_state.h"
#include "playback_state.h"

#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <thread>
#include <vector>

namespace {

int g_failures = 0;

#define CHECK(cond)                                                                      \
    do {                                                                                 \
        if (!(cond)) {                                                                   \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);         \
            ++g_failures;                                                                \
        }                                                                                \
    } while (0)

constexpr uint64_t ms(uint64_t value) {
    return value * 1'000'000ULL;
}

void test_output_filter() {
    recomp::AudioOutputFilter filter;
    CHECK(filter.process(10000) == 1750);
    CHECK(filter.process(0) == 3500);
    CHECK(filter.process(0) == 1750);
    CHECK(filter.process(0) == 0);
    for (int i = 0; i < 10; ++i) filter.process(-20000);
    CHECK(filter.process(-20000) == -14000);
    filter.process(30000);
    filter.process(-30000);
    CHECK(filter.process(30000) == 0);

    recomp::AudioRingResampler ring;
    ring.pushMixedSample(30000, -30000);
    ring.requestFlush();
    int16_t out[8] = {};
    CHECK(!ring.fillOutput(out, 4));
    for (int i = 0; i < 1500; ++i) ring.pushMixedSample(10000, 0);
    CHECK(!ring.fillOutput(out, 4));
    CHECK(out[0] == 1750 && out[1] == 0);
    CHECK(out[6] == 7000 && out[7] == 0);
}

void test_stalled_stream() {
    recomp::AudioProgressMonitor monitor;
    recomp::AudioRestartController controller;
    int opens = 0;
    auto open = [&] { ++opens; return true; };
    CHECK(controller.start(0, open));
    CHECK(!monitor.stalled(ms(0), 1, true));
    CHECK(!monitor.stalled(ms(100), 2, true));
    CHECK(!monitor.stalled(ms(219), 2, true));
    CHECK(!monitor.stalled(ms(220), 2, false)); // paused or below priming threshold
    CHECK(!monitor.stalled(ms(60000), 2, true));
    CHECK(!monitor.stalled(ms(60119), 2, true));
    if (monitor.stalled(ms(60120), 2, true)) controller.onError(-1);
    CHECK(controller.poll(ms(60120), false, open).action == recomp::AudioRestartAction::Restarted);
    CHECK(opens == 2);
    CHECK(!monitor.stalled(ms(60121), 3, true));
    CHECK(!monitor.stalled(ms(60370), 3, true));
    CHECK(monitor.stalled(ms(60371), 3, true));
    CHECK(!monitor.stalled(ms(60372), UINT32_MAX, true));
    CHECK(!monitor.stalled(ms(60373), 0, true)); // consumer advanced across wrap
    CHECK(monitor.stalled(ms(60493), 0, true));
}

void test_recover_without_error_callback() {
    recomp::AudioRingResampler ring;
    recomp::AudioProgressMonitor monitor;
    recomp::AudioRestartController controller;
    auto open = [&] { ring.resetAfterQuiesce(); return true; };
    CHECK(controller.start(0, open));
    // Model the Cube after unfreeze: the stream reports success, but no
    // callbacks run. Detect the stall before the 8,191-frame queue fills.
    for (int frame = 0; frame < 10; ++frame) {
        for (int i = 0; i < 738; ++i) ring.pushMixedSample(20000, 20000);
        const auto now = ms(17 * frame);
        const bool ready = ring.queuedFrames() >= ring.geometry().target_fill_frames / 2u;
        if (monitor.stalled(now, ring.readPosition(), ready)) controller.onError(-1);
        CHECK(ring.overrunCount() == 0);
        controller.poll(now, false, open);
    }
    CHECK(controller.restartAttempts() == 1);
    CHECK(ring.queuedFrames() == 0);
    for (int i = 0; i < 1500; ++i) ring.pushMixedSample(-10000, 0);
    int16_t out[8] = {};
    CHECK(!ring.fillOutput(out, 4));
    CHECK(out[0] == -1750 && out[1] == 0);
    CHECK(out[6] == -7000 && out[7] == 0);
}

void test_playback_lifecycle() {
    struct Audio {
        recomp::AudioRingResampler ring;
        void setPaused(bool value) { ring.setPaused(value); }
        void flush() { ring.requestFlush(); }
    } audio;
    recomp::PlaybackState state;
    for (bool pause_first : {false, true}) {
        state.reset(audio);
        CHECK(!state.setPaused(false, audio));
        CHECK(audio.ring.isPaused());
        if (pause_first) CHECK(state.setPaused(true, audio));
        state.firstPresentation(audio);
        CHECK(audio.ring.isPaused() == pause_first);
        if (!pause_first) CHECK(state.setPaused(true, audio));
        CHECK(audio.ring.isPaused());
        CHECK(state.setPaused(false, audio));
        CHECK(!audio.ring.isPaused());
    }

    recomp::PausedRedrawState redraw;
    recomp::FramePacer pacer;
    audio.ring.resetAfterQuiesce();
    CHECK(!recomp::finishRestore(false, audio, redraw, pacer));
    CHECK(!audio.ring.flushPending() && !audio.ring.isPaused());
    CHECK(!redraw.hasFrame() && !pacer.consumePendingRebase(1));
    CHECK(recomp::finishRestore(true, audio, redraw, pacer));
    CHECK(audio.ring.flushPending() && !audio.ring.isPaused());
    const auto plan = redraw.beginDraw(true);
    CHECK(plan.should_draw && plan.refresh_rgba);
    CHECK(pacer.consumePendingRebase(2) && !pacer.consumePendingRebase(3));
}

void test_geometry_matrix() {
    const int32_t rates[] = {44100, 48000, 96000};
    const int32_t bursts[] = {96, 192, 480, 1920};

    for (int32_t rate : rates) {
        for (int32_t burst : bursts) {
            const int32_t capacity = burst * 4;
            const auto g = recomp::computeAudioStreamGeometry(rate, burst, capacity);
            CHECK(g.output_sample_rate == static_cast<uint32_t>(rate));
            CHECK(g.frames_per_burst == static_cast<uint32_t>(burst));
            CHECK(g.desired_buffer_frames == burst * 2);
            CHECK(g.target_fill_frames >= 1024u);
            CHECK(g.target_fill_frames <= recomp::kAudioRingCapacityFrames - 1024u);
            const double expected_ratio = 44100.0 / static_cast<double>(rate);
            CHECK(std::abs(g.base_ratio - expected_ratio) < 1e-12);
        }
    }

    /* Fallback when rate/burst/capacity are invalid or zero. */
    const auto fallback = recomp::computeAudioStreamGeometry(0, 0, 0);
    CHECK(fallback.output_sample_rate == recomp::kAudioInputSampleRate);
    CHECK(fallback.frames_per_burst == 1u);
    CHECK(fallback.desired_buffer_frames == 1);
    CHECK(fallback.target_fill_frames >= 1024u);

    /* Capacity smaller than double burst clamps desired buffer to capacity. */
    const auto clamped = recomp::computeAudioStreamGeometry(48000, 480, 600);
    CHECK(clamped.desired_buffer_frames == 600);
}

void test_ordering_channel_isolation_and_priming() {
    const int32_t rates[] = {44100, 48000, 96000};
    const int32_t bursts[] = {96, 192, 480, 1920};

    for (int32_t rate : rates) {
        for (int32_t burst : bursts) {
            recomp::AudioRingResampler ring;
            const auto g = recomp::computeAudioStreamGeometry(rate, burst, burst * 4);
            ring.configure(g);
            ring.resetAfterQuiesce();

            const uint32_t half_target = g.target_fill_frames / 2u;
            std::vector<int16_t> out(static_cast<size_t>(burst) * 2u, 12345);

            /* Push one fewer than half_target: must stay silent and unprimed with 0 underruns. */
            for (uint32_t i = 0; i < half_target - 1u; ++i) {
                const int16_t l = static_cast<int16_t>(100 + static_cast<int32_t>(i));
                const int16_t r = static_cast<int16_t>(-100 - static_cast<int32_t>(i));
                ring.pushSample(l, r);
            }
            CHECK(!ring.fillOutput(out.data(), burst));
            CHECK(!ring.isPrimed());
            CHECK(ring.underrunCount() == 0u);
            for (int16_t s : out) {
                CHECK(s == 0);
            }

            /* Push the final sample to reach half_target, plus headroom for burst consumption. */
            const uint32_t extra = static_cast<uint32_t>(burst) * 2u + 8u;
            for (uint32_t i = half_target - 1u; i < half_target + extra; ++i) {
                if (ring.queuedFrames() >= recomp::kAudioRingCapacityFrames - 1u) {
                    break;
                }
                const int16_t l = static_cast<int16_t>(100 + static_cast<int32_t>(i));
                const int16_t r = static_cast<int16_t>(-100 - static_cast<int32_t>(i));
                ring.pushSample(l, r);
            }

            const bool underrun = ring.fillOutput(out.data(), burst);
            CHECK(ring.isPrimed());
            if (!underrun) {
                CHECK(ring.underrunCount() == 0u);
            }
            /* Channel isolation & monotonic tagged ramp direction. */
            CHECK(out[0] == 100);
            CHECK(out[1] == -100);
            if (!underrun && burst >= 4) {
                CHECK(out[(burst - 1) * 2] >= out[0]);
                CHECK(out[(burst - 1) * 2 + 1] <= out[1]);
            }
        }
    }
}

void test_full_ring_drops() {
    recomp::AudioRingResampler ring;
    ring.configure(recomp::computeAudioStreamGeometry(44100, 192, 768));
    ring.resetAfterQuiesce();

    const uint32_t max_queued = recomp::kAudioRingCapacityFrames - 1u;
    for (uint32_t i = 0; i < max_queued + 25u; ++i) {
        ring.pushSample(static_cast<int16_t>(i), static_cast<int16_t>(-static_cast<int32_t>(i)));
    }
    CHECK(ring.queuedFrames() == max_queued);
    CHECK(ring.overrunCount() == 25u);

    /* Confirm the earliest samples were preserved (not overwritten). */
    std::vector<int16_t> out(16u * 2u, 0);
    CHECK(!ring.fillOutput(out.data(), 16));
    CHECK(out[0] == 0);
    CHECK(out[1] == 0);
    CHECK(out[2] > 0);
    CHECK(out[3] < 0);
}

void test_uint32_wrap_around() {
    recomp::AudioRingResampler ring;
    const auto g = recomp::computeAudioStreamGeometry(44100, 192, 768);
    ring.configure(g);
    ring.resetAfterQuiesce();

    /* Position both indices 10 frames before UINT32_MAX wrap. */
    const uint32_t start_idx = UINT32_MAX - 10u;
    ring.setIndicesForTest(start_idx, start_idx);

    const uint32_t count = g.target_fill_frames;
    for (uint32_t i = 0; i < count; ++i) {
        const int16_t l = static_cast<int16_t>(1000 + static_cast<int32_t>(i));
        const int16_t r = static_cast<int16_t>(-1000 - static_cast<int32_t>(i));
        ring.pushSample(l, r);
    }
    CHECK(ring.queuedFrames() == count);
    CHECK(ring.overrunCount() == 0u);

    std::vector<int16_t> out(192u * 2u, 0);
    CHECK(!ring.fillOutput(out.data(), 192));
    CHECK(ring.isPrimed());
    CHECK(ring.underrunCount() == 0u);
    CHECK(out[0] == 1000);
    CHECK(out[1] == -1000);
    CHECK(out[191 * 2] >= 1190);
    CHECK(out[191 * 2 + 1] <= -1190);
}

void test_one_frame_tail_starvation_decay_and_reprime() {
    recomp::AudioRingResampler ring;
    const auto g = recomp::computeAudioStreamGeometry(44100, 96, 384);
    ring.configure(g);
    ring.resetAfterQuiesce();

    /* Prime with exactly half_target samples of a known constant value. */
    const uint32_t half_target = g.target_fill_frames / 2u;
    for (uint32_t i = 0; i < half_target; ++i) {
        ring.pushSample(1600, -1600);
    }

    std::vector<int16_t> out(256u * 2u, 0);
    /* Drain until 1 frame remains using small chunks. */
    while (ring.queuedFrames() > 1u) {
        const uint32_t q = ring.queuedFrames();
        const int32_t take = (q > 64u) ? 32 : static_cast<int32_t>(q - 1u);
        const bool ur = ring.fillOutput(out.data(), take);
        if (ur) {
            break;
        }
    }

    /* Reset cleanly to test an exact 1-frame tail in a single callback. */
    ring.resetAfterQuiesce();
    auto small_g = g;
    small_g.target_fill_frames = 2u; /* half_target = 1 for deterministic tail test */
    ring.configure(small_g);
    ring.pushSample(1600, -1600);
    CHECK(ring.queuedFrames() == 1u);

    std::vector<int16_t> tail(8u * 2u, 0);
    const bool had_underrun = ring.fillOutput(tail.data(), 8);
    CHECK(had_underrun);
    CHECK(ring.underrunCount() == 1u);
    CHECK(ring.queuedFrames() == 0u);
    CHECK(!ring.isPrimed()); /* Must re-prime after starvation. */

    /* Frame 0 consumes the 1-frame tail exactly. */
    CHECK(tail[0] == 1600);
    CHECK(tail[1] == -1600);
    /* Frame 1 decays by 15/16. */
    CHECK(tail[2] == 1500);
    CHECK(tail[3] == -1500);
    /* Subsequent frames keep decaying monotonically toward zero. */
    for (size_t i = 2; i < 8; ++i) {
        CHECK(std::abs(tail[i * 2]) <= std::abs(tail[(i - 1) * 2]));
        CHECK(std::abs(tail[i * 2 + 1]) <= std::abs(tail[(i - 1) * 2 + 1]));
    }

    /* Next callback while unprimed outputs silence and does NOT count another underrun. */
    ring.configure(g);
    for (uint32_t i = 0; i < 10u; ++i) {
        ring.pushSample(777, -777);
    }
    std::vector<int16_t> silent(64u * 2u, 999);
    CHECK(!ring.fillOutput(silent.data(), 64));
    CHECK(ring.underrunCount() == 1u);
    CHECK(!ring.isPrimed());
    for (int16_t s : silent) {
        CHECK(s == 0);
    }

    /* Supplying a full new priming burst recovers cleanly with the new marker. */
    for (uint32_t i = 0; i < half_target; ++i) {
        ring.pushSample(777, -777);
    }
    std::vector<int16_t> recovered(64u * 2u, 0);
    CHECK(!ring.fillOutput(recovered.data(), 64));
    CHECK(ring.isPrimed());
    CHECK(ring.underrunCount() == 1u);
    CHECK(recovered[0] == 777);
    CHECK(recovered[1] == -777);
}

void test_flush_and_pause_immediate_resume() {
    recomp::AudioRingResampler ring;
    const auto g = recomp::computeAudioStreamGeometry(48000, 192, 768);
    ring.configure(g);
    ring.resetAfterQuiesce();

    const uint32_t half_target = g.target_fill_frames / 2u;
    constexpr int16_t kOldMarkerL = 5555;
    constexpr int16_t kOldMarkerR = -5555;
    constexpr int16_t kNewMarkerL = 2222;
    constexpr int16_t kNewMarkerR = -2222;

    /* Fill with old marker and play one burst to advance phase/DRC/last output. */
    for (uint32_t i = 0; i < g.target_fill_frames; ++i) {
        ring.pushSample(kOldMarkerL, kOldMarkerR);
    }
    std::vector<int16_t> out(192u * 2u, 0);
    CHECK(!ring.fillOutput(out.data(), 192));
    CHECK(ring.isPrimed());
    CHECK(ring.lastLeft() == kOldMarkerL);
    CHECK(ring.fracPhase() > 0.0);

    /* Repeated flushes coalesce and discard all pre-flush samples & state. */
    ring.requestFlush();
    ring.requestFlush();
    CHECK(ring.flushPending());
    CHECK(!ring.fillOutput(out.data(), 192));
    CHECK(!ring.flushPending());
    CHECK(!ring.isPrimed());
    CHECK(ring.queuedFrames() == 0u);
    CHECK(ring.fracPhase() == 0.0);
    CHECK(ring.smoothedFillErr() == 0.0);
    CHECK(ring.lastLeft() == 0);
    CHECK(ring.lastRight() == 0);
    CHECK(ring.underrunCount() == 0u);
    for (int16_t s : out) {
        CHECK(s == 0);
    }

    /* Re-prime with new marker and verify no old marker appears. */
    for (uint32_t i = 0; i < half_target + 256u; ++i) {
        ring.pushSample(kNewMarkerL, kNewMarkerR);
    }
    CHECK(!ring.fillOutput(out.data(), 192));
    CHECK(ring.isPrimed());
    for (size_t i = 0; i < 192u; ++i) {
        CHECK(out[i * 2] == kNewMarkerL);
        CHECK(out[i * 2 + 1] == kNewMarkerR);
    }

    /* Pause then immediate resume before callback runs: flush must still discard old samples! */
    ring.setPaused(true);
    ring.pushSample(kOldMarkerL, kOldMarkerR); /* dropped while paused */
    CHECK(ring.isPaused());
    ring.setPaused(false);
    CHECK(!ring.isPaused());
    CHECK(ring.flushPending());
    CHECK(!ring.fillOutput(out.data(), 192));
    CHECK(!ring.isPrimed());
    CHECK(ring.queuedFrames() == 0u);
    CHECK(ring.underrunCount() == 0u);
    for (int16_t s : out) {
        CHECK(s == 0);
    }
}

void test_restart_controller_backoff_and_boundaries() {
    recomp::AudioRestartController ctrl;
    int open_calls = 0;
    auto always_fail = [&]() {
        ++open_calls;
        return false;
    };

    /* Initial start fails: schedules retry after 250 ms. */
    CHECK(!ctrl.start(ms(100), always_fail));
    CHECK(open_calls == 1);
    CHECK(ctrl.isActive());
    CHECK(!ctrl.isStreamOpen());
    CHECK(ctrl.isRestartPending());
    CHECK(ctrl.consecutiveFailures() == 1u);

    /* Exact deadline check: 249 ms after start must NOT retry (no busy loop). */
    auto r = ctrl.poll(ms(349), false, always_fail);
    CHECK(r.action == recomp::AudioRestartAction::WaitingBackoff);
    CHECK(open_calls == 1);

    /* At 250 ms: retry #1 runs and fails -> next delay 500 ms (deadline 850 ms). */
    r = ctrl.poll(ms(350), false, always_fail);
    CHECK(r.action == recomp::AudioRestartAction::RetryFailed);
    CHECK(r.next_retry_delay_ms == 500u);
    CHECK(open_calls == 2);
    CHECK(ctrl.restartAttempts() == 1u);

    /* Duplicate errors while waiting backoff must NOT bypass deadline. */
    ctrl.onError(-899);
    ctrl.onError(-899);
    r = ctrl.poll(ms(849), false, always_fail);
    CHECK(r.action == recomp::AudioRestartAction::WaitingBackoff);
    CHECK(r.saw_error);
    CHECK(open_calls == 2);

    /* At 850 ms: retry #2 runs and fails -> next delay 1000 ms (deadline 1850 ms). */
    r = ctrl.poll(ms(850), false, always_fail);
    CHECK(r.action == recomp::AudioRestartAction::RetryFailed);
    CHECK(r.next_retry_delay_ms == 1000u);
    CHECK(open_calls == 3);

    CHECK(ctrl.poll(ms(1849), false, always_fail).action == recomp::AudioRestartAction::WaitingBackoff);
    CHECK(open_calls == 3);

    /* At 1850 ms: retry #3 runs and fails -> next delay capped at 2000 ms (deadline 3850 ms). */
    r = ctrl.poll(ms(1850), false, always_fail);
    CHECK(r.action == recomp::AudioRestartAction::RetryFailed);
    CHECK(r.next_retry_delay_ms == 2000u);
    CHECK(open_calls == 4);

    CHECK(ctrl.poll(ms(3849), false, always_fail).action == recomp::AudioRestartAction::WaitingBackoff);
    CHECK(open_calls == 4);

    /* At 3850 ms: retry #4 runs and fails -> still capped at 2000 ms (deadline 5850 ms). */
    r = ctrl.poll(ms(3850), false, always_fail);
    CHECK(r.action == recomp::AudioRestartAction::RetryFailed);
    CHECK(r.next_retry_delay_ms == 2000u);
    CHECK(open_calls == 5);

    /* At 5850 ms: route change succeeds -> resets failure count and clears restart. */
    auto succeed = [&]() {
        ++open_calls;
        return true;
    };
    r = ctrl.poll(ms(5850), false, succeed);
    CHECK(r.action == recomp::AudioRestartAction::Restarted);
    CHECK(open_calls == 6);
    CHECK(ctrl.isStreamOpen());
    CHECK(!ctrl.isRestartPending());
    CHECK(ctrl.consecutiveFailures() == 0u);
    CHECK(ctrl.streamGeneration() == 1u);
}

void test_restart_controller_pause_reopen_error_and_stop() {
    recomp::AudioRestartController ctrl;
    int open_calls = 0;
    auto succeed = [&]() {
        ++open_calls;
        return true;
    };

    CHECK(ctrl.start(ms(0), succeed));
    CHECK(open_calls == 1);
    CHECK(ctrl.streamGeneration() == 1u);

    /* Duplicate errors while paused must be retained and deferred until resume. */
    ctrl.onError(-899);
    ctrl.onError(-895);
    auto r = ctrl.poll(ms(10), true, succeed);
    CHECK(r.action == recomp::AudioRestartAction::DeferredPaused);
    CHECK(r.saw_error);
    CHECK(r.error_code == -895);
    CHECK(open_calls == 1);
    CHECK(ctrl.isRestartPending());

    /* Staying paused keeps deferring without reopening. */
    r = ctrl.poll(ms(5000), true, succeed);
    CHECK(r.action == recomp::AudioRestartAction::DeferredPaused);
    CHECK(!r.saw_error);
    CHECK(open_calls == 1);

    /* Resume triggers reopen; simulate a new error arriving DURING reopen. */
    auto succeed_with_reopen_error = [&]() {
        ++open_calls;
        ctrl.onError(-888);
        return true;
    };
    r = ctrl.poll(ms(5010), false, succeed_with_reopen_error);
    CHECK(r.action == recomp::AudioRestartAction::RestartedWithPendingError);
    CHECK(r.saw_error);
    CHECK(r.error_code == -888);
    CHECK(open_calls == 2);
    CHECK(ctrl.isRestartPending());
    CHECK(ctrl.streamGeneration() == 2u);

    /* Next unpaused poll retries immediately and succeeds cleanly. */
    r = ctrl.poll(ms(5011), false, succeed);
    CHECK(r.action == recomp::AudioRestartAction::Restarted);
    CHECK(open_calls == 3);
    CHECK(!ctrl.isRestartPending());
    CHECK(ctrl.streamGeneration() == 3u);

    /* stop() with a retry pending cancels pending work; poll() must never reopen. */
    ctrl.onError(-899);
    ctrl.stop();
    CHECK(!ctrl.isActive());
    CHECK(!ctrl.isRestartPending());
    r = ctrl.poll(ms(10000), false, succeed);
    CHECK(r.action == recomp::AudioRestartAction::None);
    CHECK(open_calls == 3);
}

void test_concurrent_spsc_smoke() {
    recomp::AudioRingResampler ring;
    ring.configure(recomp::computeAudioStreamGeometry(48000, 192, 768));
    ring.resetAfterQuiesce();

    std::atomic<bool> done{false};
    std::thread producer([&]() {
        for (int i = 0; i < 20000; ++i) {
            ring.pushMixedSample(static_cast<int16_t>(i & 0x3fff), static_cast<int16_t>(-(i & 0x3fff)));
        }
        done.store(true, std::memory_order_release);
    });

    std::thread consumer([&]() {
        std::vector<int16_t> out(192u * 2u, 0);
        int rounds = 0;
        while (!done.load(std::memory_order_acquire) || rounds < 50) {
            ring.fillOutput(out.data(), 192);
            ++rounds;
        }
    });

    std::thread ui([&]() {
        for (int i = 0; i < 200; ++i) {
            if ((i % 20) == 0) {
                ring.setPaused(true);
                ring.setPaused(false);
            } else if ((i % 15) == 0) {
                ring.requestFlush();
            }
        }
    });

    producer.join();
    consumer.join();
    ui.join();

    /* Sanity check: state remains bounded and well-formed. */
    CHECK(ring.queuedFrames() < recomp::kAudioRingCapacityFrames);
}

void test_fast_forward_mute_and_recovery() {
    recomp::AudioRingResampler ring;
    ring.configure(recomp::computeAudioStreamGeometry(48000, 192, 768));
    ring.resetAfterQuiesce();

    // Prime at 1x with constant non-zero tone.
    for (int i = 0; i < 2000; ++i) {
        ring.pushMixedSample(16000, -16000);
    }
    std::vector<int16_t> out(192u * 2u, 0);
    CHECK(!ring.fillOutput(out.data(), 192));
    CHECK(ring.isPrimed());
    CHECK(ring.lastLeft() > 0 && ring.lastRight() < 0);

    // Enter FF mute: incoming bursts must not enqueue or count overruns, and
    // output decays smoothly to silence with zero underruns.
    ring.setFastForwardMode(true, 100u);
    CHECK(ring.isFastForwardMuted());
    for (int i = 0; i < 30000; ++i) {
        ring.pushMixedSample(20000, -20000);
    }
    CHECK(ring.overrunCount() == 0u);

    CHECK(!ring.fillOutput(out.data(), 192));
    CHECK(ring.underrunCount() == 0u);
    CHECK(!ring.isPrimed());
    // Smooth fade: final sample should have decayed cleanly to zero.
    CHECK(out[(192 - 1) * 2] == 0 && out[(192 - 1) * 2 + 1] == 0);
    CHECK(ring.queuedFrames() == 0u);

    // Subsequent FF-muted callbacks emit pure silence without underruns.
    CHECK(!ring.fillOutput(out.data(), 192));
    CHECK(ring.underrunCount() == 0u);
    for (int16_t sample : out) {
        CHECK(sample == 0);
    }

    // AudioProgressMonitor must not false-alarm while FF-muted.
    recomp::AudioProgressMonitor monitor;
    for (uint64_t t = 0; t <= 1000; t += 50) {
        const bool ready = !ring.isFastForwardMuted() &&
                           ring.queuedFrames() >= ring.geometry().target_fill_frames / 2u;
        CHECK(!monitor.stalled(ms(t), ring.readPosition(), ready));
    }

    // Exit FF mute back to 1x: flushes and re-primes cleanly.
    ring.setFastForwardMode(false, 100u);
    CHECK(!ring.isFastForwardMuted());
    CHECK(!ring.fillOutput(out.data(), 192)); // consumes flush, stays silent until re-primed
    for (int i = 0; i < 2000; ++i) {
        ring.pushMixedSample(12000, -12000);
    }
    CHECK(!ring.fillOutput(out.data(), 192));
    CHECK(ring.isPrimed());
    CHECK(ring.underrunCount() == 0u);
    CHECK(ring.overrunCount() == 0u);
    CHECK(out[(192 - 1) * 2] > 0 && out[(192 - 1) * 2 + 1] < 0);
}

void test_fast_forward_pitched_decimation() {
    const uint32_t speeds[] = {150u, 200u, 300u, 400u, 800u};
    for (uint32_t speed : speeds) {
        recomp::AudioRingResampler ring;
        ring.configure(recomp::computeAudioStreamGeometry(48000, 192, 768));
        ring.resetAfterQuiesce();
        ring.setFastForwardMode(false, speed);
        CHECK(!ring.isFastForwardMuted());
        CHECK(ring.fastForwardDecimationPercent() == speed);

        // Consume flush before simulating steady-state fast forward.
        std::vector<int16_t> out(192u * 2u, 0);
        CHECK(!ring.fillOutput(out.data(), 192));

        // Pre-fill target_fill_frames at the decimated rate (~1/20th of a second at speed).
        const uint32_t prime_input = (ring.geometry().target_fill_frames * speed) / 100u;
        for (uint32_t i = 0; i < prime_input; ++i) {
            ring.pushMixedSample(10000, -10000);
        }

        // Simulate 1.0 wall-clock second (250 callbacks of 192 frames @ 48 kHz = 48,000 out frames).
        // Input arrives at 44,100 * (speed / 100) samples/sec.
        const uint32_t total_in = (recomp::kAudioInputSampleRate * speed) / 100u;
        uint32_t pushed = 0;
        for (uint32_t cb = 1; cb <= 250u; ++cb) {
            const uint32_t target_pushed = (total_in * cb) / 250u;
            while (pushed < target_pushed) {
                ring.pushMixedSample(10000, -10000);
                ++pushed;
            }
            CHECK(!ring.fillOutput(out.data(), 192));
        }

        CHECK(ring.overrunCount() == 0u);
        CHECK(ring.underrunCount() == 0u);
        CHECK(ring.isPrimed());
        CHECK(out[(192 - 1) * 2] > 0 && out[(192 - 1) * 2 + 1] < 0);
    }
}

} // namespace

int main() {
    test_stalled_stream();
    test_recover_without_error_callback();
    test_output_filter();
    test_playback_lifecycle();
    test_geometry_matrix();
    test_ordering_channel_isolation_and_priming();
    test_full_ring_drops();
    test_uint32_wrap_around();
    test_one_frame_tail_starvation_decay_and_reprime();
    test_flush_and_pause_immediate_resume();
    test_restart_controller_backoff_and_boundaries();
    test_restart_controller_pause_reopen_error_and_stop();
    test_concurrent_spsc_smoke();
    test_fast_forward_mute_and_recovery();
    test_fast_forward_pitched_decimation();

    if (g_failures != 0) {
        std::fprintf(stderr, "audio_state tests FAILED (%d failures)\n", g_failures);
        return 1;
    }
    std::printf("audio_state tests PASSED\n");
    return 0;
}

#include "audio_oboe.h"

#include <android/log.h>
#include <ctime>

#define LOG_TAG "RecompAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace recomp {

AudioEngine::AudioEngine() = default;

AudioEngine::~AudioEngine() {
    stop();
}

uint64_t AudioEngine::monotonicNowNs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1'000'000'000ULL +
           static_cast<uint64_t>(ts.tv_nsec);
}

void AudioEngine::resetTelemetry() {
    telemetry_tick_ = 0;
    last_logged_xruns_ = 0;
    last_logged_underruns_ = 0;
    last_logged_overruns_ = 0;
}

void AudioEngine::teardownStream() {
    if (stream_) {
        AAudioStream_requestStop(stream_);
        /* AAudioStream_close waits for in-flight data/error callbacks to complete. */
        AAudioStream_close(stream_);
        stream_ = nullptr;
    }
    buffer_.resetAfterQuiesce();
    resetTelemetry();
}

bool AudioEngine::openAndStartStream() {
    teardownStream();

    AAudioStreamBuilder* builder = nullptr;
    aaudio_result_t res = AAudio_createStreamBuilder(&builder);
    if (res != AAUDIO_OK || !builder) {
        LOGE("AAudio_createStreamBuilder failed: %d", res);
        return false;
    }

    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    /* Let AAudio pick the device's native mixer sample rate (44.1/48/96 kHz, etc.)
     * to avoid OS resampling overhead and keep low-latency fast paths eligible. */
    AAudioStreamBuilder_setSampleRate(builder, AAUDIO_UNSPECIFIED);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setDataCallback(builder, &AudioEngine::onAudioReady, this);
    AAudioStreamBuilder_setErrorCallback(builder, &AudioEngine::onError, this);

    res = AAudioStreamBuilder_openStream(builder, &stream_);
    AAudioStreamBuilder_delete(builder);
    if (res != AAUDIO_OK || !stream_) {
        LOGE("AAudioStreamBuilder_openStream failed: %d", res);
        stream_ = nullptr;
        return false;
    }

    const AudioStreamGeometry geometry = computeAudioStreamGeometry(
        AAudioStream_getSampleRate(stream_),
        AAudioStream_getFramesPerBurst(stream_),
        AAudioStream_getBufferCapacityInFrames(stream_));
    /* Standard AAudio double-burst sizing balances low latency with XRun headroom
     * across devices with either small (96-192) or large (480-1920) HAL bursts. */
    AAudioStream_setBufferSizeInFrames(stream_, geometry.desired_buffer_frames);
    const int32_t actual_buf = AAudioStream_getBufferSizeInFrames(stream_);

    /* Safe to configure and reset directly before AAudioStream_requestStart(). */
    buffer_.configure(geometry);
    buffer_.resetAfterQuiesce();
    resetTelemetry();

    res = AAudioStream_requestStart(stream_);
    if (res != AAUDIO_OK) {
        LOGE("AAudioStream_requestStart failed: %d", res);
        teardownStream();
        return false;
    }

    LOGI("AAudio started (rate=%u Hz, ratio=%.6f, burst=%u, buf=%d/%d, targetFill=%u, sharing=%d, perf=%d)",
         geometry.output_sample_rate,
         geometry.base_ratio,
         geometry.frames_per_burst,
         actual_buf,
         AAudioStream_getBufferCapacityInFrames(stream_),
         geometry.target_fill_frames,
         AAudioStream_getSharingMode(stream_),
         AAudioStream_getPerformanceMode(stream_));
    return true;
}

bool AudioEngine::start() {
    const uint64_t now_ns = monotonicNowNs();
    const bool ok = restart_.start(now_ns, [this]() { return openAndStartStream(); });
    if (!ok) {
        LOGW("AAudio initial start failed; retry scheduled in %llu ms",
             static_cast<unsigned long long>(
                 computeAudioRestartBackoffNs(restart_.consecutiveFailures()) / 1'000'000ULL));
    }
    return ok;
}

void AudioEngine::stop() {
    restart_.stop();
    progress_ = {};
    teardownStream();
}

void AudioEngine::setPaused(bool paused) {
    buffer_.setPaused(paused);
}

void AudioEngine::setFastForwardMode(bool mute, uint32_t decimation_speed_percent) {
    buffer_.setFastForwardMode(mute, decimation_speed_percent);
}

void AudioEngine::flush() {
    buffer_.requestFlush();
}

void AudioEngine::pollRestart() {
    const uint64_t now_ns = monotonicNowNs();
    const bool paused = buffer_.isPaused();
    const bool ready = stream_ && !paused && !buffer_.isFastForwardMuted() &&
                       !restart_.isRestartPending() &&
                       buffer_.queuedFrames() >= buffer_.geometry().target_fill_frames / 2u;
    if (progress_.stalled(now_ns, buffer_.readPosition(), ready)) {
        LOGW("AAudio stopped consuming queued audio (state=%d, queued=%u)",
             AAudioStream_getState(stream_), buffer_.queuedFrames());
        restart_.onError(AAUDIO_ERROR_TIMEOUT);
    }
    const AudioRestartPollResult poll = restart_.poll(
        now_ns, paused, [this]() { return openAndStartStream(); });

    if (poll.saw_error) {
        LOGW("AAudio stream error (%d) observed; restart pending", poll.error_code);
    }

    switch (poll.action) {
        case AudioRestartAction::DeferredPaused:
            if (poll.saw_error) {
                LOGI("Deferring AAudio restart while paused");
            }
            return;
        case AudioRestartAction::WaitingBackoff:
            return;
        case AudioRestartAction::Restarted:
            LOGI("AAudio stream restarted (generation=%u)", restart_.streamGeneration());
            return;
        case AudioRestartAction::RestartedWithPendingError:
            LOGW("AAudio stream restarted (generation=%u) with pending error (%d)",
                 restart_.streamGeneration(), poll.error_code);
            return;
        case AudioRestartAction::RetryFailed:
            LOGW("AAudio restart failed (failures=%u); retrying in %llu ms",
                 poll.consecutive_failures,
                 static_cast<unsigned long long>(poll.next_retry_delay_ms));
            return;
        case AudioRestartAction::None:
            break;
    }

    /* Emit compact telemetry ~every 5 s (300 frames) only when counters advance. */
    if (!stream_ || ++telemetry_tick_ < 300u) {
        return;
    }
    telemetry_tick_ = 0;

    const int32_t xruns = AAudioStream_getXRunCount(stream_);
    const uint64_t underruns = buffer_.underrunCount();
    const uint64_t overruns = buffer_.overrunCount();
    if (xruns != last_logged_xruns_ ||
        underruns != last_logged_underruns_ ||
        overruns != last_logged_overruns_) {
        LOGW("Audio telemetry: xruns=%d (+%d) underruns=%llu (+%llu) overruns=%llu (+%llu)",
             xruns, xruns - last_logged_xruns_,
             static_cast<unsigned long long>(underruns),
             static_cast<unsigned long long>(underruns - last_logged_underruns_),
             static_cast<unsigned long long>(overruns),
             static_cast<unsigned long long>(overruns - last_logged_overruns_));
        last_logged_xruns_ = xruns;
        last_logged_underruns_ = underruns;
        last_logged_overruns_ = overruns;
    }
}

void AudioEngine::pushSample(int16_t left, int16_t right) {
    buffer_.pushMixedSample(left, right);
}

AudioMetricsSnapshot AudioEngine::snapshotMetrics() const {
    AudioMetricsSnapshot snap{};
    snap.stream_generation = restart_.streamGeneration();
    snap.stream_open = (stream_ != nullptr);
    if (stream_) {
        const AudioStreamGeometry& g = buffer_.geometry();
        snap.sample_rate_hz = g.output_sample_rate;
        snap.frames_per_burst = g.frames_per_burst;
        snap.target_fill_frames = g.target_fill_frames;
        const int32_t xruns = AAudioStream_getXRunCount(stream_);
        if (xruns >= 0) {
            snap.xruns_supported = true;
            snap.xruns = static_cast<uint64_t>(xruns);
        }
    }
    snap.queued_frames = buffer_.queuedFrames();
    snap.underrun_callbacks = buffer_.underrunCount();
    snap.dropped_input_frames = buffer_.overrunCount();
    snap.restart_attempts = restart_.restartAttempts();
    return snap;
}

aaudio_data_callback_result_t AudioEngine::onAudioReady(
    AAudioStream* /*stream*/, void* user_data, void* audio_data, int32_t num_frames) {
    auto* self = static_cast<AudioEngine*>(user_data);
    self->buffer_.fillOutput(static_cast<int16_t*>(audio_data), num_frames);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

void AudioEngine::onError(AAudioStream* /*stream*/, void* user_data, aaudio_result_t error) {
    auto* self = static_cast<AudioEngine*>(user_data);
    self->restart_.onError(static_cast<int32_t>(error));
}

} // namespace recomp

#pragma once

#include <aaudio/AAudio.h>
#include <cstdint>

#include "audio_state.h"
#include "runtime_metrics.h"

namespace recomp {

/*
 * Lock-free SPSC stereo ring buffer feeding a device-native Android AAudio stream.
 * Safe for emulation thread producer + real-time AAudio callback consumer.
 *
 * The upstream GB APU emits samples at exactly 44,100 Hz relative to the 4.194304 MHz
 * Game Boy clock. AAudio is opened at the device's native sample rate (e.g. 44.1/48/96 kHz)
 * with buffer and DRC parameters derived dynamically from the stream's reported rate and
 * framesPerBurst so behavior is consistent across heterogeneous Android devices.
 */
class AudioEngine {
public:
    static constexpr uint32_t kInputSampleRate = kAudioInputSampleRate;
    static constexpr uint32_t kRingCapacityFrames = kAudioRingCapacityFrames;
    static constexpr uint32_t kRingMask = kAudioRingMask;

    AudioEngine();
    ~AudioEngine();

    AudioEngine(const AudioEngine&) = delete;
    AudioEngine& operator=(const AudioEngine&) = delete;

    bool start();
    void stop();
    void setPaused(bool paused);
    void setFastForwardMode(bool mute, uint32_t decimation_speed_percent);
    void flush();

    /* Called from emulation thread to recover after AAudio route/disconnect errors. */
    void pollRestart();

    /* Called from emulation thread via GBPlatformCallbacks.on_audio_sample */
    void pushSample(int16_t left, int16_t right);

    /* Read-only snapshot for the owning emulation/producer thread. */
    AudioMetricsSnapshot snapshotMetrics() const;

private:
    static aaudio_data_callback_result_t onAudioReady(
        AAudioStream* stream, void* user_data, void* audio_data, int32_t num_frames);
    static void onError(AAudioStream* stream, void* user_data, aaudio_result_t error);
    static uint64_t monotonicNowNs();

    bool openAndStartStream();
    void teardownStream();
    void resetTelemetry();

    AAudioStream* stream_ = nullptr;
    AudioRingResampler buffer_{};
    AudioRestartController restart_{};
    AudioProgressMonitor progress_{};

    /* Lightweight telemetry tracking (logged off the real-time audio thread). */
    uint32_t telemetry_tick_ = 0;
    int32_t last_logged_xruns_ = 0;
    uint64_t last_logged_underruns_ = 0;
    uint64_t last_logged_overruns_ = 0;
};

} // namespace recomp

#pragma once

#include "frame_pacer.h"
#include <atomic>

namespace recomp {

// Serialize changes and their audio publication under the engine control lock.
// The emulation loop can sample pause without taking that lock.
class PlaybackState {
public:
    template<class Audio>
    void reset(Audio& audio) {
        presented_ = false;
        paused_.store(false);
        audio.setPaused(true);
    }

    template<class Audio>
    bool setPaused(bool paused, Audio& audio) {
        const bool changed = paused_.exchange(paused) != paused;
        audio.setPaused(paused || !presented_);
        return changed;
    }

    template<class Audio>
    void firstPresentation(Audio& audio) {
        presented_ = true;
        audio.setPaused(paused());
    }

    bool paused() const { return paused_.load(); }

private:
    bool presented_ = false;
    std::atomic<bool> paused_{false};
};

// Called under the context lock before the producer can enqueue restored samples.
template<class Audio>
bool finishRestore(bool accepted, Audio& audio, PausedRedrawState& redraw, FramePacer& pacer) {
    if (!accepted) return false;
    audio.flush();
    redraw.markFrameAvailable();
    redraw.invalidate(true);
    pacer.requestRebase();
    return true;
}

} // namespace recomp

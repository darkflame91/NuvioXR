// Per-frame timing samples of the render loop (bounded ring buffer, drained by Kotlin which aggregates them with
// com.nuvio.xr.runtime.diag.FrameStatsAggregator).
#pragma once

#include <cstdint>
#include <deque>
#include <mutex>
#include <vector>

namespace nuvioxr {

struct FrameSample {
    int64_t displayTimeNs = 0;  // predictedDisplayTime (XrTime, ns)
    int64_t periodNs = 0;       // predictedDisplayPeriod
    int64_t cpuNs = 0;          // xrWaitFrame return -> xrEndFrame return (app CPU work for the frame)
    int64_t waitNs = 0;         // time blocked in xrWaitFrame
    int64_t layers = 0;         // composition layers submitted
    int64_t flags = 0;          // FrameSample::kFlag* bits (P2.1)

    static constexpr int64_t kFlagShouldRender = 1;  // XrFrameState.shouldRender
    static constexpr int64_t kFlagFocused = 2;       // session FOCUSED during the frame
    static constexpr int64_t kFlagDiscarded = 4;     // xrBeginFrame returned XR_FRAME_DISCARDED
    static constexpr int64_t kFlagMultiview = 8;     // eye buffers rendered with multiview
};

class FrameStatsBuffer {
public:
    static constexpr size_t kCapacity = 16384;  // ~2 min at 120 Hz between drains

    void Push(const FrameSample& sample) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (samples_.size() >= kCapacity) samples_.pop_front();
        samples_.push_back(sample);
    }

    std::vector<FrameSample> Drain() {
        std::lock_guard<std::mutex> lock(mutex_);
        std::vector<FrameSample> out(samples_.begin(), samples_.end());
        samples_.clear();
        return out;
    }

private:
    std::mutex mutex_;
    std::deque<FrameSample> samples_;
};

}  // namespace nuvioxr

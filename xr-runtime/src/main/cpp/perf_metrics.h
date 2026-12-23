// HF20: XR_META_performance_metrics counters for the theater's device stats overlay (ARCHITECTURE.md §8
// "Device stats"). Nothing happens until SetEnabled(true): the runtime's collection stays off and no function pointer
// is resolved. Shared by the session's render thread (Attach / Detach, only when a session is created or destroyed)
// and the overlay's sampling thread (SetEnabled / Query, once a second); the render loop never takes the mutex.
#pragma once

#include <mutex>
#include <vector>

#include "xr_common.h"

namespace nuvioxr {

class PerfMetrics {
public:
    // Order of the values Query writes (com.nuvio.xr.runtime.XrPerfMetrics.Counter).
    static constexpr const char* kCounterPaths[] = {
            "/perfmetrics_meta/app/gpu_frametime",
            "/perfmetrics_meta/compositor/gpu_frametime",
            "/perfmetrics_meta/compositor/dropped_frame_count",
            "/perfmetrics_meta/device/cpu_utilization_average",
            "/perfmetrics_meta/device/cpu_utilization_worst",
            "/perfmetrics_meta/device/gpu_utilization",
    };
    static constexpr int kCounterCount = sizeof(kCounterPaths) / sizeof(kCounterPaths[0]);

    // Render thread: a session exists (only called when the extension is enabled on the instance).
    void Attach(XrInstance instance, XrSession session);
    // Render thread: the session is about to be destroyed.
    void Detach();

    // Any thread. Kept across a session recreation. XR_ERROR_EXTENSION_NOT_PRESENT without a session or extension.
    XrResult SetEnabled(bool enabled);
    // Any thread: kCounterCount values; NaN where the runtime has no valid value. False when not enabled.
    bool Query(float out[kCounterCount]);

private:
    XrResult ApplyLocked(bool enabled);
    bool LoadLocked();

    std::mutex mutex_;
    XrInstance instance_ = XR_NULL_HANDLE;
    XrSession session_ = XR_NULL_HANDLE;
    bool wanted_ = false;
    bool active_ = false;
    bool loggedValues_ = false;
    XrPath paths_[kCounterCount] = {};
    PFN_xrSetPerformanceMetricsStateMETA setState_ = nullptr;
    PFN_xrQueryPerformanceMetricsCounterMETA query_ = nullptr;
};

}  // namespace nuvioxr

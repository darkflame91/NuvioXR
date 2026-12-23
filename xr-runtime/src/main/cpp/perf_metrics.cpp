#include "perf_metrics.h"

#include <cmath>
#include <limits>
#include <string>

namespace nuvioxr {

void PerfMetrics::Attach(XrInstance instance, XrSession session) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (instance != instance_) {
        setState_ = nullptr;
        query_ = nullptr;
    }
    instance_ = instance;
    session_ = session;
    active_ = false;
    if (wanted_) ApplyLocked(true);
}

void PerfMetrics::Detach() {
    std::lock_guard<std::mutex> lock(mutex_);
    session_ = XR_NULL_HANDLE;
    active_ = false;
}

XrResult PerfMetrics::SetEnabled(bool enabled) {
    std::lock_guard<std::mutex> lock(mutex_);
    wanted_ = enabled;
    if (session_ == XR_NULL_HANDLE) return XR_ERROR_EXTENSION_NOT_PRESENT;
    return ApplyLocked(enabled);
}

XrResult PerfMetrics::ApplyLocked(bool enabled) {
    if (!enabled && !active_) return XR_SUCCESS;
    if (!LoadLocked()) return XR_ERROR_FUNCTION_UNSUPPORTED;
    XrPerformanceMetricsStateMETA state{XR_TYPE_PERFORMANCE_METRICS_STATE_META};
    state.enabled = enabled ? XR_TRUE : XR_FALSE;
    const XrResult r = setState_(session_, &state);
    active_ = enabled && XR_SUCCEEDED(r);
    loggedValues_ = false;
    XR_LOGI("performance metrics %s: result %d", enabled ? "on" : "off", static_cast<int>(r));
    return r;
}

bool PerfMetrics::LoadLocked() {
    if (setState_ != nullptr && query_ != nullptr) return true;
    PFN_xrEnumeratePerformanceMetricsCounterPathsMETA enumerate = nullptr;
    xrGetInstanceProcAddr(instance_, "xrEnumeratePerformanceMetricsCounterPathsMETA",
                          reinterpret_cast<PFN_xrVoidFunction*>(&enumerate));
    xrGetInstanceProcAddr(instance_, "xrSetPerformanceMetricsStateMETA",
                          reinterpret_cast<PFN_xrVoidFunction*>(&setState_));
    xrGetInstanceProcAddr(instance_, "xrQueryPerformanceMetricsCounterMETA",
                          reinterpret_cast<PFN_xrVoidFunction*>(&query_));
    if (enumerate == nullptr || setState_ == nullptr || query_ == nullptr) {
        setState_ = nullptr;
        query_ = nullptr;
        return false;
    }
    for (XrPath& path : paths_) path = XR_NULL_PATH;
    // Only counters the runtime lists are queried; the others stay XR_NULL_PATH (reported as NaN).
    uint32_t count = 0;
    enumerate(instance_, 0, &count, nullptr);
    std::vector<XrPath> offered(count);
    if (count > 0 && XR_FAILED(enumerate(instance_, count, &count, offered.data()))) count = 0;
    offered.resize(count);
    std::string names;
    for (XrPath path : offered) {
        char name[XR_MAX_PATH_LENGTH];
        uint32_t length = 0;
        if (XR_FAILED(xrPathToString(instance_, path, sizeof(name), &length, name))) continue;
        for (int i = 0; i < kCounterCount; ++i) {
            if (std::string(name) == kCounterPaths[i]) paths_[i] = path;
        }
        names += ' ';
        names += name;
    }
    XR_LOGI("performance metrics: %u counters:%s", count, names.c_str());
    return true;
}

bool PerfMetrics::Query(float out[kCounterCount]) {
    std::lock_guard<std::mutex> lock(mutex_);
    for (int i = 0; i < kCounterCount; ++i) out[i] = std::numeric_limits<float>::quiet_NaN();
    if (!active_ || session_ == XR_NULL_HANDLE) return false;
    for (int i = 0; i < kCounterCount; ++i) {
        if (paths_[i] == XR_NULL_PATH) continue;
        XrPerformanceMetricsCounterMETA counter{XR_TYPE_PERFORMANCE_METRICS_COUNTER_META};
        const XrResult r = query_(session_, paths_[i], &counter);
        if (XR_FAILED(r)) continue;
        if ((counter.counterFlags & XR_PERFORMANCE_METRICS_COUNTER_FLOAT_VALUE_VALID_BIT_META) != 0) {
            out[i] = counter.floatValue;
        } else if ((counter.counterFlags & XR_PERFORMANCE_METRICS_COUNTER_UINT_VALUE_VALID_BIT_META) != 0) {
            out[i] = static_cast<float>(counter.uintValue);
        }
        if (!loggedValues_ && !std::isnan(out[i])) {
            XR_LOGI("performance metric %s = %f (unit %d)", kCounterPaths[i], out[i],
                    static_cast<int>(counter.counterUnit));
        }
    }
    loggedValues_ = true;
    return true;
}

}  // namespace nuvioxr

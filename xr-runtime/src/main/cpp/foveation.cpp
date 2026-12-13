#include "foveation.h"

namespace nuvioxr {

namespace {

template <typename Fn>
bool LoadFn(XrInstance instance, const char* name, Fn* out) {
    XrResult r = xrGetInstanceProcAddr(instance, name, reinterpret_cast<PFN_xrVoidFunction*>(out));
    if (XR_FAILED(r) || *out == nullptr) {
        XR_LOGW("%s unavailable: %s", name, ResultName(r));
        *out = nullptr;
        return false;
    }
    return true;
}

}  // namespace

bool Foveation::Load(XrInstance instance) {
    const bool ok = LoadFn(instance, "xrCreateFoveationProfileFB", &createProfile_) &&
                    LoadFn(instance, "xrDestroyFoveationProfileFB", &destroyProfile_) &&
                    LoadFn(instance, "xrUpdateSwapchainFB", &updateSwapchain_);
    if (!ok) Reset();
    return ok;
}

XrResult Foveation::Apply(XrSession session, const std::vector<XrSwapchain>& swapchains, int32_t level,
                          float verticalOffsetDeg, bool dynamic) {
    if (!available()) return XR_ERROR_EXTENSION_NOT_PRESENT;
    if (level < XR_FOVEATION_LEVEL_NONE_FB || level > XR_FOVEATION_LEVEL_HIGH_FB) return XR_ERROR_VALIDATION_FAILURE;

    XrFoveationLevelProfileCreateInfoFB levelInfo{XR_TYPE_FOVEATION_LEVEL_PROFILE_CREATE_INFO_FB};
    levelInfo.level = static_cast<XrFoveationLevelFB>(level);
    levelInfo.verticalOffset = verticalOffsetDeg;
    levelInfo.dynamic = dynamic ? XR_FOVEATION_DYNAMIC_LEVEL_ENABLED_FB : XR_FOVEATION_DYNAMIC_DISABLED_FB;
    XrFoveationProfileCreateInfoFB profileInfo{XR_TYPE_FOVEATION_PROFILE_CREATE_INFO_FB};
    profileInfo.next = &levelInfo;
    XrFoveationProfileFB profile = XR_NULL_HANDLE;
    XrResult r = createProfile_(session, &profileInfo, &profile);
    if (XR_FAILED(r)) {
        XR_LOGE("xrCreateFoveationProfileFB(level %d) failed: %s", level, ResultName(r));
        return r;
    }
    XrResult result = XR_SUCCESS;
    for (XrSwapchain swapchain : swapchains) {
        XrSwapchainStateFoveationFB state{XR_TYPE_SWAPCHAIN_STATE_FOVEATION_FB};
        state.profile = profile;
        r = updateSwapchain_(swapchain, reinterpret_cast<const XrSwapchainStateBaseHeaderFB*>(&state));
        if (XR_FAILED(r)) {
            XR_LOGE("xrUpdateSwapchainFB(foveation) failed: %s", ResultName(r));
            if (XR_SUCCEEDED(result)) result = r;
        }
    }
    destroyProfile_(profile);
    XR_LOGI("foveation level %d (dynamic %d, offset %.1f deg) on %zu eye swapchain(s): %s", level, dynamic,
            verticalOffsetDeg, swapchains.size(), ResultName(result));
    return result;
}

}  // namespace nuvioxr

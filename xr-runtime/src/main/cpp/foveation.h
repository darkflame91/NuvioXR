// Fixed foveated rendering for the eye buffers (P2.1): XR_FB_foveation + XR_FB_foveation_configuration +
// XR_FB_swapchain_update_state (Quest). Eye swapchains are created foveatable (XrSwapchainCreateInfoFoveationFB chained
// by the runner) and get a level profile applied with xrUpdateSwapchainFB. Compositor quad-layer swapchains (video,
// subtitles, UI since P2.0) are never foveated: the compositor samples them in full. The level is chosen in Kotlin
// (com.nuvio.xr.runtime.XrFoveation: off by default, and off while the eye buffers hold video on the PROJECTION path).
// XR_META_foveation_eye_tracked (Quest Pro) is only detected; using it needs the eye-tracking permission (not
// requested). Render thread only.
#pragma once

#include <vector>

#include "xr_common.h"

namespace nuvioxr {

class Foveation {
public:
    // Loads the functions (the three extensions must be enabled on the instance).
    bool Load(XrInstance instance);
    bool available() const { return createProfile_ != nullptr; }
    void Reset() { createProfile_ = nullptr; destroyProfile_ = nullptr; updateSwapchain_ = nullptr; }

    // Applies `level` (XrFoveationLevelFB: 0 none .. 3 high) to every swapchain. Returns the first failure or
    // XR_SUCCESS. The swapchains keep the state; the profile is destroyed right after.
    XrResult Apply(XrSession session, const std::vector<XrSwapchain>& swapchains, int32_t level,
                   float verticalOffsetDeg, bool dynamic);

private:
    PFN_xrCreateFoveationProfileFB createProfile_ = nullptr;
    PFN_xrDestroyFoveationProfileFB destroyProfile_ = nullptr;
    PFN_xrUpdateSwapchainFB updateSwapchain_ = nullptr;
};

}  // namespace nuvioxr

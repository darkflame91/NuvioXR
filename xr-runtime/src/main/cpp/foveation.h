// Fixed foveated rendering for the eye buffers: XR_FB_foveation + XR_FB_foveation_configuration +
// XR_FB_swapchain_update_state (Quest). Eye swapchains are created foveatable (XrSwapchainCreateInfoFoveationFB) and
// get a level profile with xrUpdateSwapchainFB before their first frame. Compositor quad-layer swapchains (video,
// subtitles, UI) are never foveated: the compositor samples them in full.
//
// The level is chosen in Kotlin (com.nuvio.xr.runtime.XrFoveation: off by default, and off while the eye buffers hold
// video on the PROJECTION path). XR_META_foveation_eye_tracked is only detected; using it needs the eye-tracking
// permission (not requested). Render thread only.
#pragma once

#include <vector>

#include "xr_common.h"

namespace nuvioxr {

// What to do when the requested foveation (level, dynamic) is (re)evaluated. A profile is only applied to eye
// swapchains that have not been rendered yet; a level change on swapchains already in use recreates them. A late
// xrUpdateSwapchainFB (HIGH on a multiview GLES swapchain after many frames) crashes in xrEndFrame on Quest 2 (null
// dereference in libGLESv2_adreno). Mirrored in Kotlin by com.nuvio.xr.runtime.FoveationUpdateRule; keep both in sync.
enum class FoveationUpdate : int32_t {
    kNone = 0,        // nothing changed
    kRecordNone = 1,  // fresh swapchains and level 0: they start unfoveated, no call needed
    kApply = 2,       // apply the profile now (fresh swapchains, or extension unavailable: only logs/records)
    kRecreate = 3,    // level changed on swapchains already rendered: recreate them (they then get kApply)
};

inline FoveationUpdate DecideFoveationUpdate(bool freshSwapchains, bool available, int32_t level, bool dynamic,
                                             int32_t appliedLevel, bool appliedDynamic) {
    if (freshSwapchains) return level == 0 ? FoveationUpdate::kRecordNone : FoveationUpdate::kApply;
    if (level == appliedLevel && dynamic == appliedDynamic) return FoveationUpdate::kNone;
    return available ? FoveationUpdate::kRecreate : FoveationUpdate::kApply;
}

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

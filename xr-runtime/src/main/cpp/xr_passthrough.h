// XR_FB_passthrough (Meta Quest): full-screen reconstruction passthrough behind the projection layer. Created lazily
// on the first enable. Needs the manifest feature com.oculus.feature.PASSTHROUGH (otherwise the runtime does not
// even offer the extension). Seed of P2.8.
#pragma once

#include "xr_common.h"

namespace nuvioxr {

class Passthrough {
public:
    // Loads the extension functions (extension must have been enabled on the instance).
    bool Load(XrInstance instance);
    bool available() const { return createPassthrough_ != nullptr; }
    bool enabled() const { return enabled_; }

    // Starts or pauses passthrough (render thread). Returns the first failing XrResult or XR_SUCCESS.
    XrResult SetEnabled(XrSession session, bool enable);
    // Layer to submit *before* the projection layer while enabled().
    const XrCompositionLayerBaseHeader* Layer();
    void Destroy();

private:
    PFN_xrCreatePassthroughFB createPassthrough_ = nullptr;
    PFN_xrDestroyPassthroughFB destroyPassthrough_ = nullptr;
    PFN_xrPassthroughStartFB start_ = nullptr;
    PFN_xrPassthroughPauseFB pause_ = nullptr;
    PFN_xrCreatePassthroughLayerFB createLayer_ = nullptr;
    PFN_xrDestroyPassthroughLayerFB destroyLayer_ = nullptr;
    PFN_xrPassthroughLayerResumeFB resumeLayer_ = nullptr;
    PFN_xrPassthroughLayerPauseFB pauseLayer_ = nullptr;

    XrPassthroughFB passthrough_ = XR_NULL_HANDLE;
    XrPassthroughLayerFB layer_ = XR_NULL_HANDLE;
    XrCompositionLayerPassthroughFB compositionLayer_{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
    bool enabled_ = false;
};

}  // namespace nuvioxr

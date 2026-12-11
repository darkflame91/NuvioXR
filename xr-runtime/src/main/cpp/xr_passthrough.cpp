#include "xr_passthrough.h"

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

bool Passthrough::Load(XrInstance instance) {
    bool ok = LoadFn(instance, "xrCreatePassthroughFB", &createPassthrough_) &&
              LoadFn(instance, "xrDestroyPassthroughFB", &destroyPassthrough_) &&
              LoadFn(instance, "xrPassthroughStartFB", &start_) && LoadFn(instance, "xrPassthroughPauseFB", &pause_) &&
              LoadFn(instance, "xrCreatePassthroughLayerFB", &createLayer_) &&
              LoadFn(instance, "xrDestroyPassthroughLayerFB", &destroyLayer_) &&
              LoadFn(instance, "xrPassthroughLayerResumeFB", &resumeLayer_) &&
              LoadFn(instance, "xrPassthroughLayerPauseFB", &pauseLayer_);
    if (!ok) createPassthrough_ = nullptr;
    return ok;
}

XrResult Passthrough::SetEnabled(XrSession session, bool enable) {
    if (!available()) return XR_ERROR_EXTENSION_NOT_PRESENT;
    if (enable == enabled_) return XR_SUCCESS;
    XrResult r = XR_SUCCESS;
    if (enable) {
        if (passthrough_ == XR_NULL_HANDLE) {
            XrPassthroughCreateInfoFB info{XR_TYPE_PASSTHROUGH_CREATE_INFO_FB};
            if (XR_FAILED(r = createPassthrough_(session, &info, &passthrough_))) {
                XR_LOGE("xrCreatePassthroughFB failed: %s", ResultName(r));
                passthrough_ = XR_NULL_HANDLE;
                return r;
            }
            XrPassthroughLayerCreateInfoFB layerInfo{XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB};
            layerInfo.passthrough = passthrough_;
            layerInfo.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB;
            if (XR_FAILED(r = createLayer_(session, &layerInfo, &layer_))) {
                XR_LOGE("xrCreatePassthroughLayerFB failed: %s", ResultName(r));
                layer_ = XR_NULL_HANDLE;
                // Destroy the half-built pair so the next enable recreates both (otherwise passthrough_ stays set,
                // creation is skipped and start/resume run against a null layer).
                destroyPassthrough_(passthrough_);
                passthrough_ = XR_NULL_HANDLE;
                return r;
            }
        }
        if (XR_FAILED(r = start_(passthrough_))) {
            XR_LOGE("xrPassthroughStartFB failed: %s", ResultName(r));
            return r;
        }
        if (XR_FAILED(r = resumeLayer_(layer_))) {
            XR_LOGE("xrPassthroughLayerResumeFB failed: %s", ResultName(r));
            return r;
        }
        enabled_ = true;
    } else {
        if (layer_ != XR_NULL_HANDLE) r = pauseLayer_(layer_);
        if (passthrough_ != XR_NULL_HANDLE) {
            XrResult r2 = pause_(passthrough_);
            if (XR_SUCCEEDED(r)) r = r2;
        }
        enabled_ = false;
    }
    XR_LOGI("passthrough %s: %s", enable ? "on" : "off", ResultName(r));
    return r;
}

const XrCompositionLayerBaseHeader* Passthrough::Layer() {
    compositionLayer_ = {XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
    compositionLayer_.layerHandle = layer_;
    compositionLayer_.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
    compositionLayer_.space = XR_NULL_HANDLE;
    return reinterpret_cast<const XrCompositionLayerBaseHeader*>(&compositionLayer_);
}

void Passthrough::Destroy() {
    if (layer_ != XR_NULL_HANDLE && destroyLayer_ != nullptr) destroyLayer_(layer_);
    if (passthrough_ != XR_NULL_HANDLE && destroyPassthrough_ != nullptr) destroyPassthrough_(passthrough_);
    layer_ = XR_NULL_HANDLE;
    passthrough_ = XR_NULL_HANDLE;
    enabled_ = false;
}

}  // namespace nuvioxr

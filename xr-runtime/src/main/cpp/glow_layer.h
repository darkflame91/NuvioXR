// P7.2 back-glow (D99): one compositor layer below the film for both eyes, and the film's mean colour for the surroundings.
// QuadLayers calls OnFilmImage inside the film's copy pass and Frame once per display frame. All GL objects and the swapchain exist
// only while a glow shows (also while it fades out) or a scene asks for the colour. Render thread only.
#pragma once

#include <vector>

#include "glow_math.h"
#include "glow_renderer.h"
#include "quad_renderer.h"
#include "xr_common.h"

namespace nuvioxr {

class GlowLayer {
public:
    void Configure(XrSession session, XrSpace space, int64_t format, bool linearOutput, bool cylinderExt);
    void SetSpace(XrSpace space) { space_ = space; }
    // Frees everything; the glow starts from dark again.
    void Release();

    // The film did not change (paused), but its picture is needed: copy it again.
    bool NeedsFilmImage() const { return pictureWanted_ && lastCaptureNs_ == 0; }
    // The film's left (or only) image was drawn, its mips are made and it is not released yet.
    void OnFilmImage(GLuint image, int32_t width, int32_t height, int32_t border, int32_t mipLevels);

    // The layer to put right below the film, or null. quad: the film (its glow fields say what is wanted); shown: it is
    // visible now, as a flat or curved screen. When it is not, the glow fades out where it was.
    const XrCompositionLayerBaseHeader* Frame(const QuadDesc& quad, bool shown, bool hasFrame, XrResult& error);

    // A call with the glow failed, or xrEndFrame rejected a frame that held its layer: freed, and none until the next
    // Configure (session).
    void Fail(XrResult result);

    // Mean linear colour of the picture (QuadLayers::MeanPictureColor). Asking keeps it up to date, also with the glow off.
    bool MeanColor(float rgb[3]);

private:
    XrResult CreateSwapchain();
    void DestroySwapchain();
    XrResult Render(float level);
    const XrCompositionLayerBaseHeader* Build(const XrPosef& pose, const GlowPlacement& p);

    // Three images of 256 KB. Much smaller ones would show the noise that hides the 8-bit steps.
    static constexpr int32_t kWidth = 320;
    static constexpr int32_t kHeight = 200;
    static constexpr int64_t kCaptureEveryNs = 30'000'000;   // 30 pictures/s are enough for a slow light
    static constexpr int64_t kMeanWantedNs = 500'000'000;

    XrSession session_ = XR_NULL_HANDLE;
    XrSpace space_ = XR_NULL_HANDLE;
    int64_t format_ = 0;
    bool linearOutput_ = true;
    bool cylinderExt_ = false;

    GlowRenderer renderer_;
    bool failed_ = false;  // logged once; no glow in this session
    GlowAnalyzer analyzer_;
    GlowField field_;
    GlowFader fader_;
    std::vector<float> fieldPixels_;
    XrSwapchain swapchain_ = XR_NULL_HANDLE;
    std::vector<XrSwapchainImageOpenGLESKHR> images_;
    bool hasImage_ = false;

    bool pictureWanted_ = false;
    bool moving_ = false;  // the smoothed picture has not arrived yet
    int64_t lastFrameNs_ = 0;
    int64_t lastCaptureNs_ = 0;
    int64_t lastPictureNs_ = 0;
    int64_t lastAdvanceNs_ = 0;
    int64_t meanAskedNs_ = 0;
    XrPosef pose_{{0, 0, 0, 1}, {0, 0, 0}};
    GlowPlacement placement_;
    float drawnNeutral_ = -1.0f;
    float drawnLevel_ = -1.0f;
    XrCompositionLayerQuad quad_{XR_TYPE_COMPOSITION_LAYER_QUAD};
    XrCompositionLayerCylinderKHR cylinder_{XR_TYPE_COMPOSITION_LAYER_CYLINDER_KHR};
};

}  // namespace nuvioxr

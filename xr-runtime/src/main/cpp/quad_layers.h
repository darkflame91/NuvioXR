// P2.0 compositor-layer path: every content quad of the scene (video, UI panel, test pattern) is shown as its own
// OpenXR XrCompositionLayerQuad instead of being drawn into the projection layer.
//
// Per quad: one swapchain (the session's colour format, sRGB on Quest; size = content resolution,
// see FitLayerSize; mips see LayerMipLevels), filled by a copy pass through our shader (QuadRenderer::DrawFullscreen, highp UVs) only when the
// content changed (a new SurfaceTexture frame was latched, or the quad's content/colour changed), then glGenerateMipmap.
// Frames without a new source frame re-submit the swapchain's last released image (no acquire, no GPU work).
// P2.0a edge anti-aliasing: each swapchain has a transparent border (kEdgeBorderPx texels per side, layer_math.h), the
// content is copied into the inner rectangle and the quad layer is enlarged by the border so the content keeps its
// exact size; the layer blends by texture alpha so the compositor filters the quad edge. SetEdgeAa(false) is the A/B
// switch (no border, flags as before P2.0a).
// XR_FB_composition_layer_settings super-sampling / sharpening is chained per layer when the runtime has it.
// kSolid quads (cursor, laser) and quads whose swapchain could not be created are handed back to the caller, which
// draws them into the top projection layer.
//
// P2.2: the copy shader also does the colour pipeline of the texture (color_glsl.inc: PQ / HLG tone mapping, gamut
// mapping, optional GL_EXT_YUV_target sampling), once per new frame before the mips; a colour change re-copies.
// YUV diagnostic: for each external VIDEO texture (colour block flag kColorVideoIndex; never RGBA panels), at its 30th,
// 90th and 240th frame since the diagnostic was armed (first sample or last colour change), 8 x 8 points are sampled
// raw through the implicit conversion and (when available) through GL_EXT_YUV_target, read back (one GPU sync each) and kept for
// Kotlin (YuvSamples; classified by com.nuvio.xr.runtime.color.YuvConversionCheck).
// P3.1 frame-packed stereo (QuadDesc::stereo()): the quad gets a second swapchain (rightLayers_) and each eye's layer
// is copied from its own source region (QuadDesc::eyeSrcRect, DrawFullscreen srcUvRect) at that region's pixel size
// (EyeContentSize, 1:1), then submitted as two layers, eyeVisibility LEFT and RIGHT, with the same pose and size (two
// slots of the layer budget). Separate swapchains (not halves of one image) keep the mips of one eye free of the other
// eye's texels. Mono quads are unchanged (one layer, BOTH; a right-eye swapchain left from stereo is destroyed).
// P2.3: a quad with curveRadius > 0 is submitted as XrCompositionLayerCylinderKHR (XR_KHR_composition_layer_cylinder)
// with the same swapchain, border and settings handling (CylinderLayerFor in layer_math.h); without the extension it
// stays a flat quad layer (logged once).
// P5.1 VR video (QuadDesc::vr(), D88): with XR_KHR_composition_layer_equirect2 the quad becomes an equirectangular layer
// on an infinitely large sphere around the viewer, one per eye for stereo, from the same swapchain, copy and colour path.
// 360 / 180 pictures are copied as they are; fisheye, cubemap and EAC are redrawn as equirectangular by the copy pass
// (QuadRenderer::DrawReprojected). Size: SphereLayerSize; one mip level (the picture is hardly minified, and a mip chain
// would show the +-180 degree seam); a transparent border only at the left and right edge of less than 360 degrees.
// P3.6 depth strength (QuadDesc::ranged(), depth_range.h): one eye of the film, the reference, is copied as always; the other
// one is copied through a sideways shift per point, measured from the two views of the same picture right before. The
// reference is the left eye, or for frame-sequential stereo the eye that comes first (FlushEye): its small picture is taken
// while the texture still holds it. At full flatness (QuadDesc::flattened()) both eyes get the reference's layer.
// PQ3 picture sharpness (QuadDesc::sharpen, D115): the film's layer has no mip levels unless it is far away (SharpLayerKeepsMips)
// and the copy pass may sharpen (QuadRenderer, PictureSharpen).
// Render thread only, except Stats().
#pragma once

#include <atomic>
#include <cstdint>
#include <map>
#include <mutex>
#include <set>
#include <vector>

#include "depth_range.h"
#include "glow_layer.h"
#include "layer_math.h"
#include "quad_renderer.h"
#include "xr_common.h"

namespace nuvioxr {

// Diagnostics of one layer (also returned to Kotlin, see XrImmersiveSession.layerStats).
struct LayerStats {
    int32_t id = 0;
    int32_t width = 0;
    int32_t height = 0;
    int32_t mipLevels = 0;
    int32_t borderPx = 0;         // transparent border per side inside width x height (0 = edge AA off)
    uint64_t copies = 0;          // copy passes so far (one per new source frame)
    uint64_t frames = 0;          // HF16: display frames this layer was handed to the compositor
    float texelsPerPixel = 0.0f;  // top-mip texels per eye-buffer pixel across the quad, from the left eye
    float footprintPx = 0.0f;     // quad width in eye-buffer pixels
    float distanceM = 0.0f;       // left eye to quad centre
    float rangeGpuMs = -1.0f;     // P3.6: last GPU time of the depth strength passes for one picture; < 0 = none or unknown
    uint32_t settingsFlags = 0;   // XrCompositionLayerSettingsFlagsFB applied (0 without the extension)
    bool visible = false;
    bool cylinder = false;        // P2.3: submitted as XrCompositionLayerCylinderKHR
    bool sphere = false;          // P5.1: submitted as XrCompositionLayerEquirect2KHR
};

class QuadLayers {
public:
    struct Config {
        XrSession session = XR_NULL_HANDLE;
        XrSpace space = XR_NULL_HANDLE;
        int64_t format = 0;          // swapchain format (same as the eye swapchains)
        bool linearOutput = true;    // format is sRGB: shaders output linear, the hardware encodes
        int32_t maxWidth = 0;        // XrSystemGraphicsProperties.maxSwapchainImageWidth/Height (0 = no limit)
        int32_t maxHeight = 0;
        bool layerSettingsExt = false;  // XR_FB_composition_layer_settings enabled on the instance
        bool yuvTarget = false;         // GL_EXT_YUV_target offered by the driver (P2.2)
        bool cylinderExt = false;       // XR_KHR_composition_layer_cylinder enabled (P2.3)
        bool equirectExt = false;       // XR_KHR_composition_layer_equirect2 enabled (P5.1)
    };

    // Needs the GL context current. False if the copy shaders could not be built (the caller then keeps the
    // projection path).
    bool Init(const Config& config);
    bool ready() const { return ready_; }
    bool yuvTargetReady() const { return copy_.yuvTargetReady(); }
    // Destroys every layer swapchain and the GL objects.
    void Destroy();
    // Destroys the layer swapchains only (switch to the projection path).
    void DestroyLayers();
    // P2.1 session recreation (LOSS_PENDING): frees the swapchains of the old session (call before destroying it) and
    // targets the new session and space. GL objects are kept.
    void Rebind(XrSession session, XrSpace space);
    // The space the next frames' layers are placed in; keeps the swapchains.
    void SetSpace(XrSpace space) {
        config_.space = space;
        glow_.SetSpace(space);
    }
    size_t layerCount() const { return layers_.size(); }
    // Transparent edge border on/off (any thread, effective next frame; resizes the swapchains).
    void SetEdgeAa(bool enabled) { edgeAa_ = enabled; }
    bool edgeAa() const { return edgeAa_.load(); }

    // Per frame, after xrBeginFrame. quads: the whole scene in zOrder (hidden ones included, so their swapchains
    // survive a visibility toggle). Creates / resizes / destroys swapchains, copies changed content and appends one
    // composition layer per visible content quad to `out` (pointers stay valid until the next Update). At most
    // maxQuadLayers layers; quads beyond it, kSolid quads and quads without a swapchain go to projectionQuads.
    // eye: the left eye's located view (texel-ratio diagnostics), eyeWidthPx its image width. Returns XR_SUCCESS or
    // the failing XrResult of a swapchain acquire/wait/release (fatal for the frame loop, like an eye swapchain).
    XrResult Update(const std::vector<QuadDesc>& quads, const std::map<int32_t, ExternalTexture>& textures,
                    const XrView& eye, int32_t eyeWidthPx, uint32_t maxQuadLayers,
                    std::vector<const XrCompositionLayerBaseHeader*>& out, std::vector<QuadDesc>& projectionQuads);

    // P4.3 frame-sequential stereo: before a second buffer of the same texture is latched in this frame, copy the eye
    // the texture holds now (ExternalTexture::eye) into that eye's swapchain of every visible frame-sequential quad
    // showing textureId (creating the swapchain if needed). Update then copies the other eye from the second buffer.
    XrResult FlushEye(const std::vector<QuadDesc>& quads, const std::map<int32_t, ExternalTexture>& textures,
                      int32_t textureId);

    // P7.2, render thread: mean linear colour of the film's picture (0..1, smoothed, a few frames old); false if unknown.
    // Asking for it keeps it up to date for half a second, also while the glow is off.
    bool MeanPictureColor(float rgb[3]) { return glow_.MeanColor(rgb); }
    // Whether the last Update appended the glow layer; FailGlow takes it away for the session (GlowLayer::Fail).
    bool glowSubmitted() const { return glowSubmitted_; }
    void FailGlow(XrResult result) { glow_.Fail(result); }

    // Thread-safe snapshot of the current layers.
    std::vector<LayerStats> Stats() const;
    // Logs one line per layer (texel ratio, copies).
    void LogStats() const;
    // P2.2 YUV diagnostic samples of an external texture (thread-safe copy): per snapshot kYuvDiagPoints entries of
    // (implicit R, G, B, then Y, Cb, Cr through GL_EXT_YUV_target), each in [0, 1]; empty if none yet. The Y'CbCr half
    // is -1 when GL_EXT_YUV_target is unavailable.
    std::vector<float> YuvSamples(int32_t textureId) const;
    static constexpr int kYuvDiagGrid = 8;
    static constexpr int kYuvDiagPoints = kYuvDiagGrid * kYuvDiagGrid;

    // P3.5b depth capture (ARCHITECTURE-render-zipdepth.md ZD-3a), any thread: asks for one downscaled copy
    // (width x height, RGBA8, sRGB-encoded) of the next new frame of textureId that a synthesising (QuadDesc::synth)
    // visible quad copies. One-shot; a request while a capture is in flight waits for it. Drawn with the copy shader
    // (same colour pipeline), read back into a pixel-pack buffer behind a fence and mapped on a later frame once the
    // fence has signalled (the render thread never waits on the GPU). restart = the first request of a depth worker or
    // model: a picture captured before is not given out any more, and the frame on the screen may be captured once more,
    // so that a paused film gets its depth as well.
    void RequestDepthCapture(int32_t textureId, int32_t width, int32_t height, bool restart);
    // Any thread: copies the newest finished capture of textureId (rows top-down, 4 bytes per pixel) into out when its
    // sequence is newer than lastSeq. Returns that sequence (> 0), or 0 if there is none (out untouched).
    uint64_t TakeDepthCapture(int32_t textureId, uint64_t lastSeq, std::vector<uint8_t>& out, int32_t& width,
                              int32_t& height) const;

private:
    struct Layer {
        int32_t id = 0;
        XrSwapchain swapchain = XR_NULL_HANDLE;
        int32_t width = 0;
        int32_t height = 0;
        int32_t mipLevels = 1;
        int32_t border = 0;  // transparent texels per side; the content region is (border, border, width - 2 * border, ...)
        int32_t borderY = 0;  // the same at the top and bottom: border, or 0 for a sphere (P5.1)
        bool sphere = false;  // P5.1: sized and built for an equirectangular layer
        int32_t vrKind = 0;   // P5.1 projection of the released image
        float vrFisheyeFov = 0.0f;
        std::vector<XrSwapchainImageOpenGLESKHR> images;
        bool hasImage = false;  // an image was released at least once (only then may a layer reference it)
        // What the released image shows, to detect changes.
        QuadContent content = QuadContent::kChecker;
        int32_t textureId = 0;
        uint64_t sourceFrame = 0;
        uint64_t sourceColorGeneration = 0;
        bool sourceHadFrame = false;
        float color[4] = {1, 1, 1, 1};
        int32_t solidShape = 0;  // P2.12
        float solidState[2] = {0.0f, 0.0f};
        bool textureAlpha = false;  // P2.4
        float srcRect[4] = {0, 0, 1, 1};  // P3.1 source region of the released image
        float synthShift = 0.0f;            // P3.5 signed eye shift of the released image (0 = plain copy)
        float synthConvergence = 0.0f;
        uint64_t sourceDepthGeneration = 0;  // P3.5 ExternalTexture::depthGeneration of the released image
        DepthRangeParams range;              // P3.6 of the released image (default = plain copy)
        GLuint lastImage = 0;                // P3.6 GL texture of the released image
        bool noMips = false;                 // PQ3: made without mip levels (never set for a sphere, which has none anyway)
        bool sharpOn = false;                // PQ3 of the released image
        float sharpAmount = 0.0f;
        float sharpTexels = 0.0f;
        // Swapchain creation failed for this size: do not retry every frame (shown in the projection layer instead).
        bool failed = false;
        LayerStats stats;
    };

    // rim: texels at the edge that are transparent, for the number of mip levels (the border, or a shape's own rim).
    bool CreateSwapchain(Layer& layer, int32_t width, int32_t height, int32_t border, int32_t rim, bool sphere,
                         bool noMips);
    void DestroySwapchain(Layer& layer);
    XrResult Copy(Layer& layer, const QuadDesc& quad, const ExternalTexture* texture, const float srcRect[4],
                  int32_t contentWidth, int32_t contentHeight, int32_t synthEye = -1,
                  const RangeWarp& warp = {}, const PictureSharpen& sharpen = {});
    // PQ3 picture sharpness (QuadDesc::sharpen): what the layer of one eye's contentWidth x contentHeight picture needs.
    struct Sharpness {
        bool on = false;
        bool noMips = false;
        float texels = 0.0f;  // of the layer per pixel of the headset's screen, the larger direction
        PictureSharpen copy;
    };
    Sharpness SharpnessFor(const Layer& layer, const QuadDesc& quad, bool sphere, int32_t contentWidth, int32_t contentHeight,
                           const BorderedLayer& fit) const;
    // P3.6: the eye of the layers (0 LEFT, 1 RIGHT) that stays as filmed.
    int32_t RangeReference(const QuadDesc& quad) const { return quad.frameSequential != 0 ? rangeReference_ : 0; }
    // P3.6: called right before the layer of `eye` is copied from `texture`: takes the small pictures, measures and makes the
    // shift where that is due. A plain copy for the reference. again: not possible yet, copy again in the next frame.
    RangeWarp PrepareRange(const QuadDesc& quad, const ExternalTexture& texture, int32_t eye, int32_t contentWidth,
                           int32_t contentHeight, bool& again);
    // Outcome of preparing one eye's (or the mono) layer of a quad.
    enum class Prepared { kOk, kFallback, kError };
    // Sizes / (re)creates the swapchain and copies changed content (source region srcRect); fills the layer's fit.
    // layerEye (P4.3): -1 = copy from every new frame (mono / frame-packed); 0 / 1 = the LEFT / RIGHT layer of a
    // frame-sequential quad, copied only from frames tagged with its eye (QuadDesc::taggedEyeFor).
    Prepared PrepareLayer(Layer& layer, const QuadDesc& quad, const ExternalTexture* texture, const float srcRect[4],
                          int32_t contentWidth, int32_t contentHeight, bool edgeAa, bool diagnostics,
                          BorderedLayer& fit, XrResult& error, int32_t layerEye = -1, int32_t synthEye = -1);
    // Fills slot `slot` of the frame's struct storage for `layer` and returns the header to submit.
    const XrCompositionLayerBaseHeader* BuildLayer(size_t slot, const Layer& layer, const QuadDesc& quad,
                                                   const BorderedLayer& fit, XrEyeVisibility eye,
                                                   bool& cylinder);
    // P5.1: whether quad is shown as an equirectangular layer (else a VR quad is shown flat, logged once).
    bool SphereLayer(const QuadDesc& quad);
    uint32_t SettingsFlags(LayerFilter filter) const;
    // P2.2 YUV diagnostic (see the file comment); render thread, after a copy of an external texture.
    void MaybeSampleYuv(const ExternalTexture& texture);
    struct YuvDiag {
        bool armed = false;
        uint64_t colorGeneration = 0;
        uint64_t baseFrame = 0;  // frameCounter when armed / at the last colour change; snapshots count from here
        int snapshots = 0;
        std::vector<float> samples;  // guarded by statsMutex_
    };
    std::map<int32_t, YuvDiag> yuvDiag_;
    GLuint diagTexture_ = 0;

    // P3.5b depth capture (see RequestDepthCapture). Render thread, except the request / result under captureMutex_.
    void MaybeCaptureDepth(const QuadDesc& quad, const ExternalTexture& texture);
    void PollDepthCapture();
    void DestroyDepthCapture();
    struct DepthCapture {
        GLuint texture = 0;
        GLuint pbo = 0;
        int32_t width = 0;
        int32_t height = 0;
        GLsync fence = nullptr;      // in flight while non-null
        int32_t textureId = -1;      // texture of the capture in flight
        uint64_t lastFrame = 0;      // ExternalTexture::frameCounter of the last capture (once per frame and restart)
        uint32_t restarts = 0;       // captureRestarts_ when the capture was drawn
        bool failed = false;         // logged once
    } capture_;
    mutable std::mutex captureMutex_;
    int32_t captureRequestId_ = -1;  // guarded by captureMutex_ (-1 = none)
    int32_t captureRequestWidth_ = 0;
    int32_t captureRequestHeight_ = 0;
    uint32_t captureRestarts_ = 0;  // guarded by captureMutex_
    uint64_t captureSeq_ = 0;  // guarded by captureMutex_
    int32_t captureResultId_ = -1;
    int32_t captureResultWidth_ = 0;
    int32_t captureResultHeight_ = 0;
    std::vector<uint8_t> captureResult_;

    // P3.6 depth strength. What the renderer holds, so that a paused picture is only measured once.
    DepthRangeRenderer range_;
    int32_t rangeReference_ = 0;  // frame-sequential: layer eye of the eye that is flushed first
    struct RangeState {
        int32_t quadId = -1;
        int32_t textureId = -1;
        float rect[2][4] = {};
        uint64_t frame[2] = {0, 0};     // captured frame per eye (as Layer::sourceFrame), 0 = none
        uint64_t measured[2] = {0, 0};  // frames of the last measurement
        DepthRangeParams params;        // of the shift map
        bool shifted = false;           // the shift map belongs to `measured` and `params`
        uint64_t pictures = 0;
        uint64_t loggedPictures = 0;
        DepthRangeParams logged;
        bool errorsChecked = false;
    } rangeState_;

    XrVector3f eyePosition_{0.0f, 0.0f, 0.0f};  // PQ3: of the last Update
    float pixelsPerTangent_ = 0.0f;
    bool sharpChecked_ = false;

    GlowLayer glow_;  // P7.2
    bool glowSubmitted_ = false;
    Config config_;
    bool ready_ = false;
    QuadRenderer copy_;  // highp variant of the projection-path shaders
    GLuint framebuffer_ = 0;
    std::atomic<bool> edgeAa_{true};
    std::map<int32_t, Layer> layers_;       // mono quads, and the left eye of stereo quads
    std::map<int32_t, Layer> rightLayers_;  // P3.1: right eye of stereo quads
    std::vector<XrCompositionLayerQuad> quadStructs_;
    std::vector<XrCompositionLayerCylinderKHR> cylinderStructs_;  // P2.3, same slots as quadStructs_
    std::vector<XrCompositionLayerEquirect2KHR> equirectStructs_;  // P5.1, same slots as quadStructs_
    bool cylinderFallbackLogged_ = false;
    bool equirectFallbackLogged_ = false;
    std::set<int32_t> contentConflictsLogged_;  // HF16: quad ids already reported as used twice
    std::vector<XrCompositionLayerSettingsFB> settingsStructs_;
    mutable std::mutex statsMutex_;
    std::vector<LayerStats> stats_;
};

}  // namespace nuvioxr

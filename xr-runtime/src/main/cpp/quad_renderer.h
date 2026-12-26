// Draws quads: a procedural checker/grid test pattern, an external OES texture (video or UI panel fed through a
// SurfaceTexture), or a solid color (cursor). Two uses:
//  - world-space quads drawn into the eye swapchains of a projection layer (P0.6 path; since P2.0 only the cursor /
//    laser and, with RenderPath::kProjection, everything, for A/B comparison);
//  - the P2.0 copy pass (DrawFullscreen) that fills a compositor-layer swapchain from the content (quad_layers.h).
// P2.3: quads with curveRadius > 0 are drawn as a tessellated cylinder section (kCurveSegments strips).
#pragma once

#include <cstdint>
#include <map>
#include <mutex>
#include <vector>

#include "resource_counters.h"
#include "xr_common.h"
#include "xr_math.h"

namespace nuvioxr {

enum class QuadContent : int32_t {
    kChecker = 0,          // test pattern with colored corner markers (orientation check)
    kExternalTexture = 1,  // GL_TEXTURE_EXTERNAL_OES slot (see ExternalTexture)
    kSolid = 2,            // flat color (cursor, laser); drawn in the top projection layer above ALL compositor quad layers, so never use as a background/letterbox behind video on the layer path
};

// P2.12 QuadDesc::solidShape. Values match com.nuvio.xr.runtime.XrQuad.SolidShape.nativeValue.
enum class SolidShape : int32_t {
    kFlat = 0,
    kBeam = 1,    // the pointer's beam: local +Y leads away from the hand
    kCursor = 2,  // the pointer's dot and ring
};

// Layer filtering requested from XR_FB_composition_layer_settings (compositor-layer path only; ignored when the
// runtime lacks the extension). Values match com.nuvio.xr.runtime.XrQuad.LayerFilter.nativeValue.
enum class LayerFilter : int32_t {
    kNone = 0,
    kSuperSampling = 1,  // QUALITY_SUPER_SAMPLING: for minified content (video, text panels seen from afar)
    kSharpening = 2,     // QUALITY_SHARPENING: for content close to 1:1
    kBoth = 3,
};

// One quad of the scene, in the session's app space. The quad spans [-w/2, w/2] x [-h/2, h/2] in its local XY plane
// and faces +Z (towards a viewer at the origin when placed at (0, 0, -d) with identity orientation).
struct QuadDesc {
    int32_t id = 0;
    XrPosef pose{{0, 0, 0, 1}, {0, 0, 0}};
    float width = 1.0f;
    float height = 1.0f;
    QuadContent content = QuadContent::kChecker;
    int32_t textureId = 0;  // ExternalTexture id for kExternalTexture
    float color[4] = {1, 1, 1, 1};
    int32_t zOrder = 0;  // drawn in ascending order (no depth buffer)
    bool visible = true;
    // Compositor-layer path (P2.0): content resolution (sizes the layer swapchain; 0 = unknown, derived from the quad
    // aspect, see FitLayerSize) and the compositor filter. kSolid quads never become layers (cursor / laser stay in
    // the top projection layer).
    int32_t contentWidth = 0;
    int32_t contentHeight = 0;
    LayerFilter layerFilter = LayerFilter::kSuperSampling;
    // P2.3 screen rig: > 0 = the quad is a cylinder section of this radius (m). pose is then the section's front centre
    // (facing +Z), width its arc length, height along the axis (the pose's Y); the axis passes through
    // pose * (0, 0, curveRadius). Layer path: XrCompositionLayerCylinderKHR (flat quad when the extension is missing);
    // projection path: a tessellated curved mesh.
    float curveRadius = 0.0f;
    // P2.4 UI panels: the external texture carries PREMULTIPLIED alpha (a VirtualDisplay with transparent areas). The
    // shader keeps it (unpremultiply, colour handling, premultiply again) and the layer blends by it (LayerBlendMode).
    bool textureAlpha = false;
    // P3.1 frame-packed stereo: source region per eye (left, right) as (u0, v0, uScale, vScale) in content UV space
    // (v = 0 at the bottom, before the SurfaceTexture transform; com.nuvio.xr.runtime.math.StereoMath.eyeRects).
    // Both {0, 0, 1, 1} = mono (unchanged behaviour). Layer path: one layer per eye (eyeVisibility LEFT / RIGHT), each
    // with its own swapchain; projection path: each eye samples its region.
    float eyeSrcRect[2][4] = {{0, 0, 1, 1}, {0, 0, 1, 1}};
    // P4.3 frame-sequential stereo (MV-HEVC / MVC rewritten to alternating eye frames): 0 off, 1 on, 2 on with the
    // tagged eyes swapped. Each eye's layer is copied only from frames tagged with that eye (ExternalTexture::eye).
    int32_t frameSequential = 0;
    // P3.5 2D to 3D from estimated depth (ARCHITECTURE-render-zipdepth.md ZD-4/ZD-5): half the comfort parallax P/2 in
    // units of the eye image width (0 = off) and the convergence nearness c (depth on the screen plane). On (> 0) with a
    // depth map on the texture (ExternalTexture::depthName): the layer path copies two synthesised eye views (LEFT /
    // RIGHT swapchains, both from the whole frame). Never combined with frameSequential.
    float synthShift = 0.0f;
    float synthConvergence = 0.5f;
    bool synth() const { return synthShift > 0.0f && frameSequential == 0; }
    // P3.6 depth strength (depth_range.h, Kotlin DepthRange): 1 = as filmed, 0 = flat (both eyes see one eye's picture).
    float rangeGain = 1.0f;
    float rangeFar = 0.0f;
    float rangeNear = 0.0f;
    bool ranged() const { return rangeGain != 1.0f && rangeFar > 0.0f && !synth() && !vr() && stereo(); }
    bool flattened() const { return ranged() && rangeGain <= 0.0f; }
    // PQ3 picture sharpness (D115, XrQuad.sharpen): < 0 = off (the film as before), 0 = only the better scaling down (no mip
    // levels), more = the copy pass also gives back the contrast that scaling takes. Video on a flat or curved layer only.
    float sharpen = -1.0f;
    // P5.1 VR video (D88, layer_math.h VrKind; 0 = a flat quad): each eye's picture surrounds the viewer. Layer path with
    // XR_KHR_composition_layer_equirect2: pose and size are ignored, the picture's centre is vrYaw (rad, + = left) from
    // straight ahead. Otherwise the quad is shown flat.
    int32_t vrKind = 0;
    float vrCoverage = 0.0f;    // horizontal angle of the layer picture, rad
    float vrFisheyeFov = 0.0f;  // rad, fisheye only
    float vrYaw = 0.0f;
    bool vr() const { return vrKind != 0; }
    // P2.12: a kSolid quad drawn as a soft shape instead of a flat rectangle (SolidShape), premultiplied; the shape fades to
    // nothing kSolidShapeRimPx texels before the edge. solidState: how far it looks "over something clickable" and "pressed", 0..1.
    int32_t solidShape = 0;
    float solidState[2] = {0.0f, 0.0f};
    // BL21 subtitle depth: the eyes see the quad at different places (left, right). Mono content is
    // still copied once; both eyes' layers show the same swapchain.
    bool eyePoses = false;
    XrPosef eyePose[2] = {{{0, 0, 0, 1}, {0, 0, 0}}, {{0, 0, 0, 1}, {0, 0, 0}}};
    const XrPosef& poseFor(int32_t eye) const { return eyePoses ? eyePose[eye == 1 ? 1 : 0] : pose; }
    // P7.2 back-glow (glow_layer.h). film: this quad is the film; the glow and the scene's light come from it.
    bool film = false;
    int32_t glowMode = 0;       // GlowMode
    float glowStrength = 0.0f;  // light at the picture's edge for a white picture, linear, 1 = as bright as the screen
    float glowGap = 0.05f;      // metres behind the film
    // Texture eye tag shown by the layer with eyeVisibility LEFT (0) or RIGHT (1).
    int32_t taggedEyeFor(int32_t layerEye) const { return frameSequential == 2 ? 1 - layerEye : layerEye; }
    bool stereo() const {
        if (frameSequential != 0 || synth()) return true;
        for (int i = 0; i < 4; ++i) {
            if (eyeSrcRect[0][i] != eyeSrcRect[1][i]) return true;
        }
        return false;
    }
};

// P2.2 colour parameters per external texture: the uniform block of color_glsl.inc, computed in Kotlin
// (com.nuvio.xr.runtime.color.ColorMath.uniforms): [0..3] mode (transfer, tone map, gamut, YUV sampling), [4..7] uTone0,
// [8..11] uTone1, [10] BT.2020 source, [11] video source (1 = YUV video texture; gates GL_EXT_YUV_target and the
// YUV diagnostic, never set for panels), [12..14] uYuvOffset, [15..23] uYuvMatrix (column-major). All zero = SDR, unchanged P2.0 behaviour.
constexpr int kColorParamCount = 24;
constexpr int kColorYuvIndex = 3;
constexpr int kColorVideoIndex = 11;

// HF12: ExternalTexture::eye while the texture holds a frame-sequential frame that is not shown yet (Kotlin twin:
// XrExternalTexture.EYE_HELD).
constexpr int32_t kEyeHeld = 2;

// A GL_TEXTURE_EXTERNAL_OES texture backing a Kotlin SurfaceTexture. Only touched on the render thread.
struct ExternalTexture {
    int32_t id = 0;
    GLuint name = 0;
    float transform[16];  // SurfaceTexture.getTransformMatrix (column-major)
    int64_t timestampNs = 0;
    bool hasFrame = false;
    uint64_t frameCounter = 0;  // incremented per frame released for display; the layer path copies once per new value
    // P4.3: eye tag of the frame now in the texture (-1 untagged, 0 left, 1 right) and per-eye frame counters (a tagged
    // frame bumps its eye, an untagged one both); frame-sequential quads copy each eye from its own frames.
    // kEyeHeld (HF12): the texture holds a frame that is not shown yet; no eye may copy it (counters unchanged).
    int32_t eye = -1;
    uint64_t eyeFrame[2] = {0, 0};
    float color[kColorParamCount] = {};  // P2.2, see kColorParamCount
    uint64_t colorGeneration = 0;        // incremented when color changes (forces a re-copy of a paused frame)
    // P3.5: GL_R8 nearness map (0 far .. 1 near, row 0 = picture bottom) for QuadDesc::synth; 0 = none.
    GLuint depthName = 0;
    int32_t depthWidth = 0;        // size of the allocated depth map (glTexSubImage2D when unchanged)
    int32_t depthHeight = 0;
    uint64_t depthGeneration = 0;  // incremented per upload (forces a re-copy of a paused frame)
};

// Thread-safe quad registry: Kotlin (any thread) updates it, the render thread snapshots it once per frame.
class Scene {
public:
    void SetQuad(const QuadDesc& quad);
    void RemoveQuad(int32_t id);
    // Quads sorted by zOrder, then id; hidden ones only with includeHidden (the layer path keeps their swapchains).
    std::vector<QuadDesc> Snapshot(bool includeHidden = false) const;

private:
    mutable std::mutex mutex_;
    std::map<int32_t, QuadDesc> quads_;
};

// P3.6: DepthRangeRenderer::shift() for the eye being copied, and the width of the video texture in texels (0 = unknown: no
// compensation of the softness that a shift by parts of a pixel brings).
struct RangeWarp {
    GLuint shift = 0;
    float textureWidth = 0.0f;
};

// PQ3: one copy pass's sharpening. step: distance of the neighbours, halfTexel: half a source texel, both as shares of the
// eye's picture (across, up). amount 0 = none.
struct PictureSharpen {
    float amount = 0.0f;
    float limit = 1.0f;
    float step[2] = {0.0f, 0.0f};
    float halfTexel[2] = {0.0f, 0.0f};
};

class QuadRenderer {
public:
    // Needs a current GLES3 context. linearOutput: true when the framebuffer is sRGB (shaders then output linear
    // values and the hardware encodes them; texture/pattern colors are treated as sRGB-encoded and decoded first).
    // highPrecision: fragment shaders use highp (fp32 UVs). The P0.6 projection path keeps mediump (unchanged for the
    // A/B comparison); the P2.0 copy pass uses highp so UVs near 1.0 do not snap to fp16 steps at 4K.
    // multiview: build the GL_OVR_multiview2 variant (P2.1, projection layer into a 2-layer array image; draw with
    // DrawMultiview only). Needs the extension (the caller checks it).
    // yuvTarget: also build the GL_EXT_YUV_target variant (the caller checks the extension); used for textures whose
    // colour asks for it (P2.2), else the implicit-conversion shader.
    bool Init(bool linearOutput, bool highPrecision = false, bool multiview = false, bool yuvTarget = false);
    void Destroy();
    bool ready() const { return vao_ != 0 && checker_.program != 0; }
    // Draws one quad. externalTexture may be null for non-texture content (an external quad without a frame yet is
    // drawn dark grey). eye (0 = left, 1 = right) picks the quad's source region (P3.1 stereo).
    void Draw(const Mat4& viewProjection, const QuadDesc& quad, const ExternalTexture* externalTexture, int eye = 0);
    // Multiview variant: draws the quad into both views of the bound multiview framebuffer in one call (each view
    // samples its eye's source region, uSrcRect[gl_ViewID_OVR]).
    void DrawMultiview(const Mat4 viewProjection[2], const QuadDesc& quad, const ExternalTexture* externalTexture);
    bool multiview() const { return multiview_; }
    bool yuvTargetReady() const { return externalYuv_.program != 0; }
    // Copy pass: fills the whole current viewport with the quad's content (pose and size ignored). srcUvRect
    // (u0, v0, uScale, vScale, in content UV space before the SurfaceTexture transform) selects the source region:
    // {0, 0, 1, 1} = whole frame; stereo layouts (Phase 3) copy one region per eye.
    // synthEye (P3.5): 0 / 1 = synthesise that eye's view from the texture's depth map (QuadDesc::synth), -1 = plain.
    // range (P3.6): shift 0 = plain.
    void DrawFullscreen(const QuadDesc& quad, const ExternalTexture* externalTexture, const float srcUvRect[4],
                        int synthEye = -1, const RangeWarp& range = {}, const PictureSharpen& sharpen = {});
    // P5.1 copy pass of a fisheye / cubemap / EAC picture (QuadDesc::vrKind >= kFisheye): fills the viewport with its
    // equirectangular redraw (projection_glsl.inc). eyeWidth x eyeHeight = source pixels of srcUvRect. The shaders are
    // built on first use. False if that failed (nothing is drawn).
    bool DrawReprojected(const QuadDesc& quad, const ExternalTexture& texture, const float srcUvRect[4], int32_t eyeWidth,
                         int32_t eyeHeight);
    // P2.2 YUV diagnostic: fills the viewport with the raw sample (implicit R'G'B', or the Y'CbCr codes through
    // GL_EXT_YUV_target), no colour processing. Single-view renderers only.
    void DrawRaw(const ExternalTexture& externalTexture, bool yuvTarget);

private:
    struct Program {
        GLuint program = 0;
        GLint mvp = -1;
        GLint texTransform = -1;
        GLint color = -1;
        GLint linearOut = -1;
        GLint sampler = -1;
        GLint srcRect = -1;
        GLint raw = -1;
        GLint colorMode = -1;
        GLint tone0 = -1;
        GLint tone1 = -1;
        GLint yuvOffset = -1;
        GLint yuvMatrix = -1;
        GLint curve = -1;
        GLint texAlpha = -1;
        GLint synth = -1;     // P3.5 uSynth
        GLint synthDir = -1;  // P3.5 uSynthDir
        GLint depth = -1;     // P3.5 uDepth
        GLint proj = -1;      // P5.1 projection_glsl.inc
        GLint eyeU = -1;
        GLint eyeV = -1;
        GLint eyeO = -1;
        GLint eyeTexel = -1;
        GLint shape = -1;  // P2.12
        GLint dither = -1;  // PQ2
        GLint sharp = -1;   // PQ3
        GLint sharpStep = -1;
        GLint sharpEdge = -1;
    };
    // reproject: the P5.1 variant (NUVIO_REPROJECT).
    // sharpen: the PQ3 variant (NUVIO_SHARPEN).
    bool Build(Program& p, const char* fragmentSource, bool reproject = false, bool sharpen = false);
    const Program* Sharpened(bool yuv);  // PQ3, built on first use; null if that failed
    // Colour uniforms and the texture binding of an external program (shared by DrawWith and DrawReprojected).
    void SetExternalUniforms(const Program& p, const ExternalTexture& texture, bool texAlpha);
    bool InitReprojection();
    bool InitShape();
    // mvp: mvpCount column-major 4x4 matrices (1, or 2 for multiview); srcUvRect: mvpCount source rects (4 floats each).
    // curveAngle: central angle (rad) of a curved quad drawn with the curve mesh, 0 = flat 4-vertex quad.
    void DrawWith(const float* mvp, int mvpCount, const QuadDesc& quad, const ExternalTexture* externalTexture,
                  const float* srcUvRect, bool blendAllowed, float curveAngle = 0.0f, int synthEye = -1,
                  const RangeWarp& range = {}, const PictureSharpen& sharpen = {});

    static constexpr int kCurveSegments = 64;
    bool linearOutput_ = true;
    bool highPrecision_ = false;
    bool multiview_ = false;
    GLuint vao_ = 0;
    GLuint vbo_ = 0;
    GLuint curveVao_ = 0;  // P2.3: (kCurveSegments + 1) * 2 vertex strip over x in [-0.5, 0.5]
    GLuint curveVbo_ = 0;
    Program checker_;
    Program external_;
    Program externalYuv_;  // GL_EXT_YUV_target variant (P2.2), 0 when unavailable
    Program solid_;
    Program shape_;  // P2.12, copy pass: built by Init; projection path: on first use
    bool shapeTried_ = false;
    Program sharp_;  // PQ3
    Program sharpYuv_;
    bool sharpTried_ = false;
    bool sharpYuvTried_ = false;
    // P5.1, built on first use: reprojection variants of external_ / externalYuv_ and their vertex grid.
    static constexpr int kGridColumns = 128;
    static constexpr int kGridRows = 64;
    bool reprojectTried_ = false;
    Program reproject_;
    Program reprojectYuv_;
    GLuint gridVao_ = 0;
    GLuint gridVbo_ = 0;
    GLuint gridIbo_ = 0;
};

}  // namespace nuvioxr

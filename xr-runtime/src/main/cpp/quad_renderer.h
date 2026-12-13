// Draws quads: a procedural checker/grid test pattern, an external OES texture (video or UI panel fed through a
// SurfaceTexture), or a solid color (cursor). Two uses:
//  - world-space quads drawn into the eye swapchains of a projection layer (P0.6 path; since P2.0 only the cursor /
//    laser and, with RenderPath::kProjection, everything, for A/B comparison);
//  - the P2.0 copy pass (DrawFullscreen) that fills a compositor-layer swapchain from the content (quad_layers.h).
// Flat quads only; curved meshes / cylinder layers come with the P2.3 screen rig.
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
};

// A GL_TEXTURE_EXTERNAL_OES texture backing a Kotlin SurfaceTexture. Only touched on the render thread.
struct ExternalTexture {
    int32_t id = 0;
    GLuint name = 0;
    float transform[16];  // SurfaceTexture.getTransformMatrix (column-major)
    int64_t timestampNs = 0;
    bool hasFrame = false;
    uint64_t frameCounter = 0;  // incremented per latched frame; the layer path copies once per new value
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

class QuadRenderer {
public:
    // Needs a current GLES3 context. linearOutput: true when the framebuffer is sRGB (shaders then output linear
    // values and the hardware encodes them; texture/pattern colors are treated as sRGB-encoded and decoded first).
    // highPrecision: fragment shaders use highp (fp32 UVs). The P0.6 projection path keeps mediump (unchanged for the
    // A/B comparison); the P2.0 copy pass uses highp so UVs near 1.0 do not snap to fp16 steps at 4K.
    // multiview: build the GL_OVR_multiview2 variant (P2.1, projection layer into a 2-layer array image; draw with
    // DrawMultiview only). Needs the extension (the caller checks it).
    bool Init(bool linearOutput, bool highPrecision = false, bool multiview = false);
    void Destroy();
    bool ready() const { return vao_ != 0 && checker_.program != 0; }
    // Draws one quad. externalTexture may be null for non-texture content (an external quad without a frame yet is
    // drawn dark grey).
    void Draw(const Mat4& viewProjection, const QuadDesc& quad, const ExternalTexture* externalTexture);
    // Multiview variant: draws the quad into both views of the bound multiview framebuffer in one call.
    void DrawMultiview(const Mat4 viewProjection[2], const QuadDesc& quad, const ExternalTexture* externalTexture);
    bool multiview() const { return multiview_; }
    // Copy pass: fills the whole current viewport with the quad's content (pose and size ignored). srcUvRect
    // (u0, v0, uScale, vScale, in content UV space before the SurfaceTexture transform) selects the source region:
    // {0, 0, 1, 1} = whole frame; stereo layouts (Phase 3) copy one region per eye.
    void DrawFullscreen(const QuadDesc& quad, const ExternalTexture* externalTexture, const float srcUvRect[4]);

private:
    struct Program {
        GLuint program = 0;
        GLint mvp = -1;
        GLint texTransform = -1;
        GLint color = -1;
        GLint linearOut = -1;
        GLint sampler = -1;
        GLint srcRect = -1;
    };
    bool Build(Program& p, const char* fragmentSource);
    // mvp: mvpCount column-major 4x4 matrices (1, or 2 for multiview).
    void DrawWith(const float* mvp, int mvpCount, const QuadDesc& quad, const ExternalTexture* externalTexture,
                  const float srcUvRect[4], bool blendAllowed);

    bool linearOutput_ = true;
    bool highPrecision_ = false;
    bool multiview_ = false;
    GLuint vao_ = 0;
    GLuint vbo_ = 0;
    Program checker_;
    Program external_;
    Program solid_;
};

}  // namespace nuvioxr

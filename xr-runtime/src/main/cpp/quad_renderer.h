// Draws world-space quads into the eye swapchains: a procedural checker/grid test pattern, an external OES
// texture (video or UI panel fed through a SurfaceTexture), or a solid color (cursor). Used by the probes (P0.6)
// and the seed of the P2.1/P2.3 screen rig (flat quads only; curved meshes come later).
#pragma once

#include <cstdint>
#include <map>
#include <mutex>
#include <vector>

#include "xr_common.h"
#include "xr_math.h"

namespace nuvioxr {

enum class QuadContent : int32_t {
    kChecker = 0,          // test pattern with colored corner markers (orientation check)
    kExternalTexture = 1,  // GL_TEXTURE_EXTERNAL_OES slot (see ExternalTexture)
    kSolid = 2,            // flat color (cursor, backgrounds)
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
};

// A GL_TEXTURE_EXTERNAL_OES texture backing a Kotlin SurfaceTexture. Only touched on the render thread.
struct ExternalTexture {
    int32_t id = 0;
    GLuint name = 0;
    float transform[16];  // SurfaceTexture.getTransformMatrix (column-major)
    int64_t timestampNs = 0;
    bool hasFrame = false;
};

// Thread-safe quad registry: Kotlin (any thread) updates it, the render thread snapshots it once per frame.
class Scene {
public:
    void SetQuad(const QuadDesc& quad);
    void RemoveQuad(int32_t id);
    // Visible quads sorted by zOrder, then id.
    std::vector<QuadDesc> Snapshot() const;

private:
    mutable std::mutex mutex_;
    std::map<int32_t, QuadDesc> quads_;
};

class QuadRenderer {
public:
    // Needs a current GLES3 context. linearOutput: true when the framebuffer is sRGB (shaders then output linear
    // values and the hardware encodes them; texture/pattern colors are treated as sRGB-encoded and decoded first).
    bool Init(bool linearOutput);
    void Destroy();
    bool ready() const { return vao_ != 0 && checker_.program != 0; }
    // Draws one quad. externalTexture may be null for non-texture content (an external quad without a frame yet is
    // drawn dark grey).
    void Draw(const Mat4& viewProjection, const QuadDesc& quad, const ExternalTexture* externalTexture);

private:
    struct Program {
        GLuint program = 0;
        GLint mvp = -1;
        GLint texTransform = -1;
        GLint color = -1;
        GLint linearOut = -1;
        GLint sampler = -1;
    };
    bool Build(Program& p, const char* fragmentSource);

    bool linearOutput_ = true;
    GLuint vao_ = 0;
    GLuint vbo_ = 0;
    Program checker_;
    Program external_;
    Program solid_;
};

}  // namespace nuvioxr

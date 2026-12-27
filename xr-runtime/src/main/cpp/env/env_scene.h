// P7.1 surroundings: the interface between the framework (EnvRenderer: projection layer, loading, fade, freeing) and one
// scene (MeshScene for the baked theaters, CampScene, ...). No OpenXR or Android types here on purpose: the same scene
// code is compiled on the Mac by xr-scripts/envpreview (desktop OpenGL 4.1, offscreen) to judge looks without a headset.
//
// Scene space: metres, right-handed, +Y up, -Z towards the screen, origin = the seated viewer's eyes (between them),
// yaw = the viewer's forward direction at the last recenter. The framework puts recenter into EnvViews; a scene never
// sees it. The floor is at a negative y chosen by the scene.
//
// Threads: Load runs on a worker with its own GL context that SHARES objects with the render context. Textures, buffers
// and programs are shared; vertex arrays and framebuffers are NOT, so create those in Prepare. Everything else runs on
// the render thread. Load may take seconds; nothing on the render thread may block (no file reads, no glGet*, no
// glReadPixels, no shader compiles in Update/Draw).
#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace nuvioxr {
namespace env {

// The film as shown now (already fitted into the scene's screen area), in scene space. The compositor draws it on top of
// the scene, so scene geometry in front of it is never visible: keep everything behind or outside the screen area.
struct EnvScreen {
    float center[3] = {0, 0, -6};
    float width = 4;             // along the arc when curved
    float height = 2.25f;
    float curveRadius = 0;       // 0 = flat; else the radius of a vertical cylinder, axis on the viewer's side
    float tiltDeg = 0;           // > 0: top edge towards the viewer
    bool visible = false;        // false: no picture yet (loading, prompts only)
};

struct EnvFrame {
    double timeS = 0;            // seconds since the scene was shown (monotonic, also while paused)
    float dtS = 0;               // since the previous frame, clamped to 0..0.1
    float paused = 0;            // eased: 0 = film playing .. 1 = paused/ended (TheaterHouseLights on the Kotlin side)
    float screenLight[3] = {0, 0, 0};  // linear mean colour of the picture, 0..1 (SDR white = 1), smoothed; 0 if unknown
    EnvScreen screen;            // the film
};

// One draw pass. Multiview (headset): count = 2, one Draw call for both eyes. Without multiview, and in the preview
// tool: count = 1 and Draw is called once per eye with [0] filled in.
struct EnvViews {
    int count = 2;
    float viewProj[2][16];       // column-major, scene space -> clip
    float eyePos[2][3];          // scene space
    float cullViewProj[16];      // one frustum that contains both eyes (for culling)
};

// Reads packaged files. Paths are relative to the scene's folder ("scene.vert", "trees.astc").
class EnvAssets {
public:
    virtual ~EnvAssets() = default;
    virtual bool Read(const char* path, std::vector<uint8_t>& out) = 0;
};

class EnvScene {
public:
    virtual ~EnvScene() = default;
    // Worker thread, shared context current. Reads files, compiles programs (BuildEnvProgram in env_gl.h), uploads
    // buffers and textures. False = failed (one log line with the reason); the framework then calls Destroy and shows
    // black. `cancelled` turns true when the user already left the scene: return false soon.
    virtual bool Load(EnvAssets& assets, const volatile bool& cancelled) = 0;
    // Render thread, once after a successful Load: vertex arrays. Must be quick (< 1 ms).
    virtual bool Prepare() = 0;
    // Render thread, once per displayed frame, before Draw. CPU only plus small glBufferSubData / uniform work.
    virtual void Update(const EnvFrame& frame) = 0;
    // Render thread. The framebuffer is bound and cleared (black, depth 1), viewport set, depth test LESS and depth
    // writes on, back faces culled (counter-clockwise front), blending off. Leave this state as you found it. Write
    // LINEAR colour; the target converts to sRGB. Alpha is ignored. The framework does the fade in and out.
    virtual void Draw(const EnvViews& views) = 0;
    // Render thread. Frees every GL object; must also work after a failed or partial Load.
    virtual void Destroy() = 0;
    // GPU bytes of textures (with mips) and buffers, for the log. Any thread after Load.
    virtual size_t GpuBytes() const = 0;
    // Foveation (XrFoveationLevelFB) for a scene with fine detail beside and above the film; 0 = the default. Known after
    // Load. A level set by hand or by the guard against missed frames goes first.
    virtual int Foveation() const { return 0; }
    // Triangles submitted in the last Draw (one eye), for the log.
    virtual uint32_t LastTriangles() const { return 0; }
};

// By scene folder name: "camp" -> CampScene (when env/camp_scene.h exists), anything else -> MeshScene. env_factory.cpp.
std::unique_ptr<EnvScene> CreateEnvScene(const std::string& name);

}  // namespace env
}  // namespace nuvioxr

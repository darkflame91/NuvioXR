// P7.1 surroundings (D98): shows one scene (env/env_scene.h) behind everything else, as a projection layer at the bottom
// of the layer list. The film and the controls stay their own compositor layers on top, so their path is unchanged and
// as sharp as before; a scene can therefore never cover the film.
//
// - Its own swapchain (2-layer array, GL_OVR_multiview2, 4x MSAA resolved in tile memory, slightly below the recommended
//   resolution, fixed foveation), created when a scene is ready and freed when it is off. Without multiview there are
//   no scenes (every target headset has it).
// - Loading: a worker thread with its own GL context that shares objects with the render context; the frame loop only
//   polls a flag. The scene fades in from black, and out before it is freed.
// - Any failure: one log line, OnSceneChanged(name, kFailed), black.
// - The part of the picture that the film covers is masked first (black, nearest depth), so nothing is shaded there.
// Render thread only, except SetState.
#pragma once

#include <EGL/egl.h>
#include <android/asset_manager.h>

#include <atomic>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "env/env_gl.h"
#include "env/env_scene.h"
#include "foveation.h"
#include "xr_common.h"

namespace nuvioxr {

class XrEnvironment {
public:
    enum Status : int32_t { kFailed = -1, kOff = 0, kReady = 1 };
    using Changed = std::function<void(const std::string& name, Status status, size_t gpuBytes)>;

    // What Kotlin decides per frame (any thread).
    struct State {
        float yawRad = 0;      // recenter: the scene's -Z in the app space (+ = left)
        float paused = 0;      // already eased, 0..1
        env::EnvScreen screen;
        bool filmCovers = false;  // the film is visible in `screen` (not in the small window of the end page)
    };

    // Debug tuning (samples 1, 2 or 4; scale of the recommended resolution; XrFoveationLevelFB). Applies to a new swapchain.
    struct Quality {
        int samples = 4;
        float scale = 0.9f;
        int foveation = 2;
    };

    void Init(EGLDisplay display, EGLConfig config, EGLContext renderContext, AAssetManager* assets, Changed changed);
    // Per session; also after a session recreation. multiview: glFramebufferTextureMultiviewOVR or null.
    void Bind(XrSession session, int64_t format, uint32_t width, uint32_t height, Foveation* foveation,
              PFNGLFRAMEBUFFERTEXTUREMULTIVIEWOVRPROC multiview);
    // Before the session goes: frees the swapchain, keeps the scene.
    void Unbind();
    // "" = no scene. Loads, fades and frees over the next frames.
    void SetScene(const std::string& name);
    void SetQuality(const Quality& quality);
    void SetState(const State& state);
    // Whether the scene uses the film's mean colour now.
    bool active() const { return scene_ != nullptr; }
    // Every rendered frame. Returns the layer to submit first, or null. False in *ok: an OpenXR call failed (*result).
    const XrCompositionLayerBaseHeader* Render(XrSpace space, const std::vector<XrView>& views, XrTime displayTime,
                                               const float screenLight[3], XrResult* result);
    // xrEndFrame rejected a frame that held this layer: the scene fails like any other error here (log line, black).
    void Reject(XrResult result);
    // Teardown: waits for a running load (it is told to stop), frees everything. The context must be current.
    void Destroy();

private:
    struct Job {
        std::string name;
        std::unique_ptr<env::EnvScene> scene;
        env::EnvProgram fade, mask;
        volatile bool cancelled = false;
        std::atomic<int32_t> done{0};  // 1 = loaded, -1 = failed
        std::thread thread;
        EGLContext context = EGL_NO_CONTEXT;
        EGLSurface surface = EGL_NO_SURFACE;
    };

    void StepLoading();
    void StartJob(const std::string& name);
    void FinishJob();
    void RunJob(Job* job);
    void FreeScene();
    XrResult CreateSwapchain();
    void DestroySwapchain();
    void Fail(const char* reason);
    void Views(const std::vector<XrView>& views, float yaw, env::EnvViews& out) const;

    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext renderContext_ = EGL_NO_CONTEXT;
    AAssetManager* assets_ = nullptr;
    Changed changed_;
    XrSession session_ = XR_NULL_HANDLE;
    int64_t format_ = 0;
    uint32_t fullWidth_ = 0, fullHeight_ = 0;
    Foveation* foveation_ = nullptr;
    PFNGLFRAMEBUFFERTEXTUREMULTIVIEWOVRPROC multiview_ = nullptr;
    PFNGLFRAMEBUFFERTEXTUREMULTISAMPLEMULTIVIEWOVRPROC multisampleMultiview_ = nullptr;
    Quality quality_;
    bool qualitySet_ = false;  // by hand (debug) or LoadGuard: then the scene's own foveation level does not count

    std::string wanted_;   // requested scene
    std::string failed_;   // last scene that failed: not tried again until another request
    std::unique_ptr<Job> job_;
    std::string name_;     // scene shown
    std::unique_ptr<env::EnvScene> scene_;
    env::EnvProgram fadeProgram_, maskProgram_;
    GLint fadeUniform_ = -1, maskCenter_ = -1, maskSize_ = -1;
    GLuint emptyVertexArray_ = 0;
    float fade_ = 0;
    XrTime lastTime_ = 0;
    double sceneTime_ = 0;
    float light_[3] = {0, 0, 0};
    uint64_t frames_ = 0;

    XrSwapchain swapchain_ = XR_NULL_HANDLE;
    int32_t width_ = 0, height_ = 0;
    size_t swapchainBytes_ = 0;
    int samples_ = 1;  // what the framebuffers really have
    bool announced_ = false;  // kReady was sent for this scene
    std::vector<GLuint> framebuffers_;
    GLuint depth_ = 0;

    std::mutex stateMutex_;
    State state_;
    XrCompositionLayerProjectionView layerViews_[2];
    XrCompositionLayerProjection layer_{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
};

}  // namespace nuvioxr

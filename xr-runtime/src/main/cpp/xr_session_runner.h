// OpenXR session for an immersive activity: instance, HMD system, EGL/GLES3 binding, session state machine,
// per-eye swapchains and a frame loop. P0.6 added: quads + external (SurfaceTexture) textures, controller aim/trigger,
// XR_FB_display_refresh_rate, XR_FB_passthrough, per-frame timing samples and a per-frame callback into Kotlin.
// P2.0: layer stack per frame (RenderPath::kCompositorLayers, the default):
//   passthrough (when on) -> one XrCompositionLayerQuad per content quad in zOrder (video, subtitle, UI; quad_layers.h)
//   -> a top projection layer (alpha) with the cursor/laser (kSolid quads), submitted only when it has something.
// RenderPath::kProjection keeps the P0.6 path (every quad drawn into the projection layer) for A/B comparison.
// P2.1 (render core) grows this further.
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "egl_context.h"
#include "frame_stats.h"
#include "quad_layers.h"
#include "quad_renderer.h"
#include "xr_common.h"
#include "xr_input.h"
#include "xr_passthrough.h"

namespace nuvioxr {

// Per-frame data handed to SessionCallbacks::OnFrame (after xrWaitFrame, before rendering).
struct FrameInfo {
    uint64_t frameIndex = 0;
    XrTime predictedDisplayTime = 0;
    // predictedDisplayTime on CLOCK_MONOTONIC (System.nanoTime() / SurfaceTexture timestamps): converted with
    // XR_KHR_convert_timespec_time when available, else the XrTime itself (equal on Android runtimes seen so far).
    int64_t predictedDisplayMonotonicNs = 0;
    int64_t displayPeriodNs = 0;
    bool shouldRender = false;
    bool focused = false;
    HandState hands[ControllerInput::kHands];
};

// Receives callbacks on the render thread (which is attached to the JVM and has the GL context current).
class SessionCallbacks {
public:
    virtual ~SessionCallbacks() = default;
    virtual void OnStateChanged(XrSessionState state) = 0;
    // Called once when the loop ends, before teardown. result is the last failing XrResult or XR_SUCCESS.
    virtual void OnSessionEnded(XrResult result, const char* reason) = 0;
    // Every frame while the session runs. The callee may latch SurfaceTextures (GL context is current) and update
    // quads / texture frames; changes apply to this frame.
    virtual void OnFrame(const FrameInfo& /*frame*/) {}
    // An external texture requested with CreateExternalTexture exists (GL_TEXTURE_EXTERNAL_OES name).
    virtual void OnExternalTextureCreated(int32_t /*id*/, uint32_t /*glName*/) {}
    // XR_FB_display_refresh_rate: result of a request, and the runtime's change event.
    virtual void OnRefreshRateRequested(float /*hz*/, XrResult /*result*/) {}
    virtual void OnRefreshRateChanged(float /*fromHz*/, float /*toHz*/) {}
    virtual void OnPassthroughChanged(bool /*requested*/, bool /*enabled*/, XrResult /*result*/) {}
    virtual void OnInteractionProfileChanged(const std::string& /*left*/, const std::string& /*right*/) {}
};

// How scene quads reach the compositor. Values match com.nuvio.xr.runtime.XrImmersiveSession.RenderPath.nativeValue.
enum class RenderPath : int32_t {
    kCompositorLayers = 0,  // P2.0 default: one compositor quad layer per content quad
    kProjection = 1,        // P0.6: everything drawn into the projection layer (A/B comparison only)
};

class XrSessionRunner {
public:
    // activity: the immersive activity (JNI global ref owned by the caller, valid until Join() returns).
    // appContext: process-lifetime global ref used to initialize the loader.
    XrSessionRunner(JavaVM* vm, jobject activity, jobject appContext, SessionCallbacks* callbacks);
    ~XrSessionRunner();
    XrSessionRunner(const XrSessionRunner&) = delete;
    XrSessionRunner& operator=(const XrSessionRunner&) = delete;

    // Starts the render thread. Returns false if a thread is already running.
    bool Start();
    // Asks the session to exit (xrRequestExitSession when running). Non-blocking.
    void RequestExit();
    // Waits for the render thread to finish. Safe to call more than once.
    void Join();

    // --- Scene and features (thread-safe; commands run on the render thread at the start of the next loop) ---
    Scene& scene() { return scene_; }
    // Creates a GL_TEXTURE_EXTERNAL_OES texture; SessionCallbacks::OnExternalTextureCreated follows.
    void CreateExternalTexture(int32_t id);
    // Render thread only (from OnFrame / OnExternalTextureCreated): new frame latched into texture id.
    void SetExternalTextureFrame(int32_t id, const float transform[16], int64_t timestampNs);
    void RequestRefreshRate(float hz);
    void SetPassthrough(bool enable);
    // [current, supported...] (empty without XR_FB_display_refresh_rate or before the session exists).
    std::vector<float> RefreshRates() const;
    // Frame timing samples since the last drain.
    std::vector<FrameSample> DrainFrameSamples() { return frameStats_.Drain(); }
    // Bit 0: refresh rate ext, 1: passthrough ext, 2: convert timespec, 3: controller input ready,
    // 4: XR_FB_composition_layer_settings, 5: compositor-layer path ready.
    int32_t Features() const { return features_.load(); }
    // Takes effect on the next frame; switching to kProjection frees the layer swapchains.
    void SetRenderPath(RenderPath path) { renderPath_ = static_cast<int32_t>(path); }
    RenderPath GetRenderPath() const { return static_cast<RenderPath>(renderPath_.load()); }
    // Current compositor layers (empty on the projection path).
    std::vector<LayerStats> LayerStatsSnapshot() const { return layers_.Stats(); }

private:
    struct EyeSwapchain {
        XrSwapchain handle = XR_NULL_HANDLE;
        int32_t width = 0;
        int32_t height = 0;
        std::vector<XrSwapchainImageOpenGLESKHR> images;
    };

    void ThreadMain();
    bool CreateInstance();
    bool GetSystem();
    bool CreateSession();
    bool CreateSwapchains();
    void PollEvents();
    void HandleStateChange(XrSessionState state);
    bool RenderFrame();
    bool RenderEye(EyeSwapchain& eye, const XrView& view, const std::vector<QuadDesc>& quads, bool transparentClear);
    // Renders both eyes with quads and fills layer_ (the projection layer). False on a swapchain failure.
    bool RenderProjection(const std::vector<QuadDesc>& quads, uint32_t viewCount, bool transparent);
    void Teardown();
    void Post(std::function<void()> command);
    void RunCommands();
    int64_t ToMonotonicNs(XrTime time);
    void ReportInteractionProfiles();

    JavaVM* vm_;
    jobject activity_;
    jobject appContext_;
    SessionCallbacks* callbacks_;
    std::thread thread_;
    std::atomic<bool> exitRequested_{false};
    std::atomic<bool> threadRunning_{false};

    EglContext egl_;
    XrInstance instance_ = XR_NULL_HANDLE;
    XrSystemId systemId_ = XR_NULL_SYSTEM_ID;
    XrSession session_ = XR_NULL_HANDLE;
    XrSpace appSpace_ = XR_NULL_HANDLE;
    XrSessionState state_ = XR_SESSION_STATE_UNKNOWN;
    bool sessionRunning_ = false;
    bool exitLoop_ = false;
    bool exitSessionRequested_ = false;
    XrResult lastResult_ = XR_SUCCESS;
    const char* endReason_ = "exit requested";
    GLuint framebuffer_ = 0;
    std::vector<XrViewConfigurationView> configViews_;
    std::vector<EyeSwapchain> eyes_;
    std::vector<XrView> views_;
    std::vector<XrCompositionLayerProjectionView> projectionViews_;
    XrCompositionLayerProjection projectionLayer_{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    std::vector<const XrCompositionLayerBaseHeader*> frameLayers_;
    std::vector<QuadDesc> projectionQuads_;
    int64_t swapchainFormat_ = 0;
    XrEnvironmentBlendMode blendMode_ = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    uint64_t frameCount_ = 0;

    // P0.6 additions.
    Scene scene_;
    QuadRenderer quads_;
    std::map<int32_t, ExternalTexture> textures_;  // render thread only
    ControllerInput input_;
    Passthrough passthrough_;
    FrameStatsBuffer frameStats_;
    std::mutex commandMutex_;
    std::vector<std::function<void()>> commands_;
    bool hasRefreshRateExt_ = false;
    bool hasPassthroughExt_ = false;
    bool hasTimespecExt_ = false;
    bool hasLayerSettingsExt_ = false;
    // P2.0 compositor layers.
    QuadLayers layers_;
    std::atomic<int32_t> renderPath_{static_cast<int32_t>(RenderPath::kCompositorLayers)};
    int32_t lastLoggedPath_ = -1;
    uint32_t maxLayerCount_ = 16;   // XrSystemGraphicsProperties.maxLayerCount
    int32_t maxSwapchainWidth_ = 0;
    int32_t maxSwapchainHeight_ = 0;
    std::atomic<int32_t> features_{0};
    PFN_xrEnumerateDisplayRefreshRatesFB enumerateRefreshRates_ = nullptr;
    PFN_xrGetDisplayRefreshRateFB getRefreshRate_ = nullptr;
    PFN_xrRequestDisplayRefreshRateFB requestRefreshRate_ = nullptr;
    PFN_xrConvertTimeToTimespecTimeKHR convertTimeToTimespec_ = nullptr;
    mutable std::mutex ratesMutex_;
    std::vector<float> refreshRates_;  // [current, supported...]
    XrTime lastDisplayTime_ = 0;
};

}  // namespace nuvioxr

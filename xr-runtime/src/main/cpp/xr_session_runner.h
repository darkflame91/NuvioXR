// OpenXR session for an immersive activity: instance, HMD system, EGL/GLES3 binding, session state machine,
// per-eye swapchains and a frame loop that submits one projection layer (black, or transparent over passthrough)
// with the scene's quads drawn into it. P0.6 added: quads + external (SurfaceTexture) textures, controller aim/trigger,
// XR_FB_display_refresh_rate, XR_FB_passthrough, per-frame timing samples and a per-frame callback into Kotlin.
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
    // Bit 0: refresh rate ext, 1: passthrough ext, 2: convert timespec, 3: controller input ready.
    int32_t Features() const { return features_.load(); }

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

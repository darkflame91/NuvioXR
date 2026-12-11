// Minimal OpenXR session for an immersive activity: instance, HMD system, EGL/GLES3 binding, session state
// machine, per-eye swapchains and a frame loop that submits one projection layer cleared to black.
// P2.1 (render core) extends this; keep it a clean skeleton.
#pragma once

#include <atomic>
#include <thread>
#include <vector>

#include "egl_context.h"
#include "xr_common.h"

namespace nuvioxr {

// Receives callbacks on the render thread (which is attached to the JVM).
class SessionCallbacks {
public:
    virtual ~SessionCallbacks() = default;
    virtual void OnStateChanged(XrSessionState state) = 0;
    // Called once when the loop ends, before teardown. result is the last failing XrResult or XR_SUCCESS.
    virtual void OnSessionEnded(XrResult result, const char* reason) = 0;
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
    bool RenderEye(EyeSwapchain& eye);
    void Teardown();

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
};

}  // namespace nuvioxr

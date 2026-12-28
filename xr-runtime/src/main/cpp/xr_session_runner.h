// OpenXR session for an immersive activity: instance, HMD system, EGL/GLES3 binding, session state machine,
// eye swapchains and a frame loop. P0.6 added: quads + external (SurfaceTexture) textures, controller aim/trigger,
// XR_FB_display_refresh_rate, XR_FB_passthrough, per-frame timing samples and a per-frame callback into Kotlin.
// P2.0: layer stack per frame (RenderPath::kCompositorLayers, the default):
//   passthrough (when on) -> one XrCompositionLayerQuad per content quad in zOrder (video, subtitle, UI; quad_layers.h)
//   -> a top projection layer (alpha) with the cursor/laser (kSolid quads), submitted only when it has something.
// RenderPath::kProjection keeps the P0.6 path (every quad drawn into the projection layer) for A/B comparison.
// P2.1 (render core):
//  - Lifecycle: every session state change asks SessionCallbacks::OnStateChanged for the actions to take (the Kotlin
//    XrSessionLifecycle is the JVM-tested source of truth; DefaultLifecycleActions is the same table, used when the
//    callback does not answer). Headset sleep / app in background = STOPPING -> end -> IDLE, later READY -> begin again
//    with every resource kept. LOSS_PENDING (or XR_ERROR_SESSION_LOST) recreates the session (bounded); instance loss
//    ends the loop. Reference-space changes (recenter) and XR_EXT_user_presence changes are forwarded.
//  - Teardown never blocks the caller: ReleaseAsync hands the runner to its render thread, which tears down and frees
//    it (and the JNI glue) as its last action. A process-wide gate makes a new session wait (on its own render thread)
//    until the previous session's XrInstance is destroyed (Quest allows one instance per process).
//  - Eye buffers: one 2-layer array swapchain rendered with GL_OVR_multiview2 when available (fallback: one swapchain
//    per eye), foveatable via XR_FB_foveation (level set from Kotlin, off by default). Quad-layer swapchains are never
//    foveated.
//  - Frame pacing: xrWaitFrame -> OnFrame -> xrBeginFrame -> render -> xrEndFrame(predictedDisplayTime) every loop
//    while the session runs; per-frame samples carry shouldRender / focused / discarded flags. The render thread is
//    registered with XR_KHR_android_thread_settings (RENDERER_MAIN) where offered.
//  - Instance gate: if exit is requested (release / close) while the render thread still waits for the previous
//    session's instance, setup is abandoned before xrCreateInstance (the activity may be gone): no slot is taken and
//    the end reason is "exit requested before setup"; Teardown/cleanup and the released callback still run.
//  - Multiview framebuffer completeness is verified after every multiview swapchain creation (initial, recreation,
//    ReconcileMultiview); if incomplete multiview is disabled for the session and per-eye swapchains are used.
#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "egl_context.h"
#include "foveation.h"
#include "frame_stats.h"
#include "perf_metrics.h"
#include "quad_layers.h"
#include "quad_renderer.h"
#include "xr_common.h"
#include "xr_environment.h"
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
    // P2.5b: head pose in the app space (mean of the eye views, orientation of the first), as located for the previous
    // rendered frame (views are located after this callback); headValid false until a frame located both.
    bool headValid = false;
    XrPosef head{{0, 0, 0, 1}, {0, 0, 0}};
    float eyeDistance = 0.0f;  // P2.12: metres between the two eye views; 0 = unknown
};

// What the loop does after a session state change. Bit values match com.nuvio.xr.runtime.XrSessionLifecycle.Action.
enum LifecycleAction : int32_t {
    kActionNone = 0,
    kActionBeginSession = 1,     // xrBeginSession (READY)
    kActionEndSession = 2,       // xrEndSession (STOPPING)
    kActionExitLoop = 4,         // leave the loop and tear down (EXITING, unrecoverable loss, exit before begin)
    kActionRecreateSession = 8,  // destroy and recreate the session (LOSS_PENDING)
};

// The built-in lifecycle table (same as XrSessionLifecycle.decide in Kotlin): READY -> begin (exit if an exit was
// requested), STOPPING -> end, EXITING -> exit, LOSS_PENDING -> recreate while allowed, else exit; others: nothing.
int32_t DefaultLifecycleActions(XrSessionState state, bool exitRequested, bool canRecreate);

// Receives callbacks on the render thread (which is attached to the JVM and has the GL context current).
class SessionCallbacks {
public:
    virtual ~SessionCallbacks() = default;
    // Returns the LifecycleAction bits to execute, or a negative value to use DefaultLifecycleActions.
    virtual int32_t OnStateChanged(XrSessionState state, bool exitRequested, bool canRecreate) = 0;
    // Called once when the loop ends, before teardown. result is the last failing XrResult or XR_SUCCESS.
    virtual void OnSessionEnded(XrResult result, const char* reason) = 0;
    // Every frame while the session runs. The callee may latch SurfaceTextures (GL context is current) and update
    // quads / texture frames; changes apply to this frame.
    virtual void OnFrame(const FrameInfo& /*frame*/) {}
    // P2.6c: at every idle poll while the session is not running (no frame loop) and external textures exist. The
    // callee drains (acquires and drops) queued SurfaceTexture buffers (GL context is current) so producers do not
    // stall; returns true if it drained any (the loop then polls every kIdlePollDrain).
    virtual bool OnIdle() { return false; }
    // An external texture requested with CreateExternalTexture exists (GL_TEXTURE_EXTERNAL_OES name).
    virtual void OnExternalTextureCreated(int32_t /*id*/, uint32_t /*glName*/) {}
    // XR_FB_display_refresh_rate: result of a request, and the runtime's change event.
    virtual void OnRefreshRateRequested(float /*hz*/, XrResult /*result*/) {}
    virtual void OnRefreshRateChanged(float /*fromHz*/, float /*toHz*/) {}
    virtual void OnPassthroughChanged(bool /*requested*/, bool /*enabled*/, XrResult /*result*/) {}
    // OH4: which of the offered OpenXR or GL extensions the session may know about (a debug test hides some).
    virtual std::vector<std::string> OnExtensions(const std::vector<std::string>& offered) { return offered; }
    // OH3: the bindings to suggest, see ControllerInput::Init. Asked once per instance.
    virtual std::vector<std::string> OnInteractionProfiles(const std::vector<std::string>& /*enabled*/, bool /*api11*/) {
        return {};
    }
    virtual void OnInteractionProfileChanged(const std::string& /*left*/, const std::string& /*right*/) {}
    // P2.1: XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING (recenter etc.). changeTime: when it takes effect.
    virtual void OnReferenceSpaceChange(XrReferenceSpaceType /*type*/, XrTime /*changeTime*/, bool /*poseValid*/) {}
    // P2.1: XR_EXT_user_presence (headset put on / taken off), when the runtime supports it.
    virtual void OnUserPresenceChanged(bool /*present*/) {}
    // P2.1: a LOSS_PENDING recreation finished (attempt 1..n).
    virtual void OnSessionRecreated(int32_t /*attempt*/, XrResult /*result*/) {}
    // P7.1: a scene is shown (kReady), was freed (kOff) or could not be shown (kFailed: black instead).
    virtual void OnSceneChanged(const std::string& /*name*/, int32_t /*status*/, int64_t /*gpuBytes*/) {}
    // P2.1: a foveation level was applied to the eye swapchains (or failed).
    virtual void OnFoveationApplied(int32_t /*level*/, XrResult /*result*/) {}
};

// How scene quads reach the compositor. Values match com.nuvio.xr.runtime.XrImmersiveSession.RenderPath.nativeValue.
enum class RenderPath : int32_t {
    kCompositorLayers = 0,  // P2.0 default: one compositor quad layer per content quad
    kProjection = 1,        // P0.6: everything drawn into the projection layer (A/B comparison only)
};

// Snapshot of the eye-buffer setup (XrImmersiveSession.renderInfo).
struct RenderInfo {
    bool multiviewActive = false;
    int32_t eyeWidth = 0;
    int32_t eyeHeight = 0;
    int32_t eyeSwapchains = 0;
    int32_t foveationLevel = 0;  // applied level (XrFoveationLevelFB)
    int32_t foveationResult = 0; // XrResult of the last apply (0 = success or never applied)
    int32_t recoveries = 0;      // session recreations so far
    // P2.2 XR_FB_color_space (XrColorSpaceFB values; -1 = unknown / not set): the HMD's native colour space, the
    // source colour space set with xrSetColorSpaceFB (-1 = runtime default) and that call's XrResult.
    int32_t colorSpaceNative = -1;
    int32_t colorSpaceSet = -1;
    int32_t colorSpaceResult = 0;
};

class XrSessionRunner {
public:
    // activity: the immersive activity (JNI global ref owned by the caller, valid until the release cleanup runs).
    // appContext: process-lifetime global ref used to initialize the loader.
    XrSessionRunner(JavaVM* vm, jobject activity, jobject appContext, SessionCallbacks* callbacks);
    ~XrSessionRunner();
    XrSessionRunner(const XrSessionRunner&) = delete;
    XrSessionRunner& operator=(const XrSessionRunner&) = delete;

    // Starts the render thread. Returns false if a thread is already running.
    bool Start();
    // Asks the session to exit (xrRequestExitSession when running). Non-blocking.
    void RequestExit();
    // Non-blocking end of life (P2.1): requests exit and hands `cleanup` to the render thread, which runs it as its
    // very last action after teardown (cleanup may delete this runner). If the thread already finished, or never
    // started, the (finished) thread is joined - which returns at once - and cleanup runs here with callerEnv.
    // Call at most once; do not touch the runner afterwards.
    void ReleaseAsync(std::function<void(JNIEnv*)> cleanup, JNIEnv* callerEnv);

    // --- Scene and features (thread-safe; commands run on the render thread at the start of the next loop) ---
    Scene& scene() { return scene_; }
    // Creates a GL_TEXTURE_EXTERNAL_OES texture; SessionCallbacks::OnExternalTextureCreated follows.
    void CreateExternalTexture(int32_t id);
    // Render thread only (from OnFrame / OnExternalTextureCreated): new frame latched into texture id.
    // eye (P4.3): -1 untagged, 0 left, 1 right (ExternalTexture::eye).
    void SetExternalTextureFrame(int32_t id, const float transform[16], int64_t timestampNs, int32_t eye = -1);
    // P4.3, render thread only (from OnFrame): copies the tagged eye now in texture id into the matching swapchain of
    // every frame-sequential quad (layer path only), so the next buffer can be latched in the same frame.
    void FlushExternalTextureEye(int32_t id);
    // P2.2, render thread only (from OnFrame): colour parameters of texture id (ExternalTexture::color); a change
    // bumps its colorGeneration so a paused frame is re-copied with the new settings.
    void SetExternalTextureColor(int32_t id, const float color[kColorParamCount]);
    // P3.5, any thread: nearness map of texture id (8-bit, width x height, row 0 = picture bottom) for QuadDesc::synth;
    // empty = remove. Uploaded on the render thread (GL_R8, linear, clamp); bumps ExternalTexture::depthGeneration.
    void SetExternalTextureDepth(int32_t id, int32_t width, int32_t height, std::vector<uint8_t> nearness);
    // P2.2 YUV diagnostic samples (QuadLayers::YuvSamples). Any thread.
    std::vector<float> YuvSamples(int32_t textureId) const { return layers_.YuvSamples(textureId); }
    // P3.5b depth capture (QuadLayers::RequestDepthCapture / TakeDepthCapture). Any thread.
    void RequestDepthCapture(int32_t textureId, int32_t width, int32_t height, bool restart) {
        layers_.RequestDepthCapture(textureId, width, height, restart);
    }
    uint64_t TakeDepthCapture(int32_t textureId, uint64_t lastSeq, std::vector<uint8_t>& out, int32_t& width,
                              int32_t& height) const {
        return layers_.TakeDepthCapture(textureId, lastSeq, out, width, height);
    }
    // P2.2: source colour space for xrSetColorSpaceFB (XrColorSpaceFB value; -1 = runtime default, the default).
    // Any thread; applied now if the session exists and after every session creation.
    void SetColorSpace(int32_t colorSpace);
    // Render thread only (from OnFrame, after the Kotlin side released its SurfaceTexture): frees the GL texture.
    void DeleteExternalTexture(int32_t id);
    void RequestRefreshRate(float hz);
    void SetPassthrough(bool enable);
    // P7.1 (D98) surroundings: scene folder in assets/env ("" = none); the outcome arrives in OnSceneChanged.
    void SetScene(const std::string& name);
    // Any thread; read when the next frame is drawn.
    void SetSceneState(const XrEnvironment::State& state) { environment_.SetState(state); }
    void SetSceneQuality(const XrEnvironment::Quality& quality);
    // P2.1: multiview eye buffers on/off (default on; falls back to per-eye swapchains when unsupported). Before
    // Start() it only sets the preference; later it recreates the eye swapchains if the active mode changes.
    void SetMultiview(bool enabled);
    // P2.1: XR_FB_foveation level (0 none .. 3 high) for the eye buffers; re-applied after swapchain recreation.
    void SetFoveation(int32_t level, bool dynamic, float verticalOffsetDeg);
    // XR_EXT_performance_settings, CPU domain only (XrPerfSettingsLevelEXT value); ignored without the extension.
    void SetCpuPerfLevel(int32_t level);
    // [current, supported...] (empty without XR_FB_display_refresh_rate or before the session exists).
    std::vector<float> RefreshRates() const;
    // Frame timing samples since the last drain.
    std::vector<FrameSample> DrainFrameSamples() { return frameStats_.Drain(); }
    // HF20: XR_META_performance_metrics; shared so a reader can outlive this runner. Off until PerfMetrics::SetEnabled.
    std::shared_ptr<PerfMetrics> perfMetrics() const { return perfMetrics_; }
    // Bit 0: refresh rate ext, 1: passthrough ext, 2: convert timespec, 3: controller input ready,
    // 4: XR_FB_composition_layer_settings, 5: compositor-layer path ready, 6: multiview supported (GL_OVR_multiview2
    // + shaders), 7: XR_FB_foveation ready, 8: XR_META_foveation_eye_tracked offered (not used), 9: render thread
    // registered (XR_KHR_android_thread_settings), 10: XR_EXT_user_presence supported, 11 (P2.2): GL_EXT_YUV_target
    // copy shader ready, 12: XR_FB_color_space (xrSetColorSpaceFB) ready.
    int32_t Features() const { return features_.load(); }
    // Takes effect on the next frame; switching to kProjection frees the layer swapchains.
    void SetRenderPath(RenderPath path) { renderPath_ = static_cast<int32_t>(path); }
    RenderPath GetRenderPath() const { return static_cast<RenderPath>(renderPath_.load()); }
    // P2.0a: transparent border around the layer content for smooth quad edges (default on; off = A/B). Any thread.
    void SetEdgeAa(bool enabled) { layers_.SetEdgeAa(enabled); }
    // Current compositor layers (empty on the projection path).
    std::vector<LayerStats> LayerStatsSnapshot() const { return layers_.Stats(); }
    RenderInfo GetRenderInfo() const;

private:
    struct EyeSwapchain {
        XrSwapchain handle = XR_NULL_HANDLE;
        int32_t width = 0;
        int32_t height = 0;
        uint32_t arraySize = 1;  // 2 for the multiview swapchain (one layer per eye)
        std::vector<XrSwapchainImageOpenGLESKHR> images;
        // P2.1a: one framebuffer per image, attached once at creation and kept attached until the swapchain is
        // destroyed (the Meta OpenXR GLES sample pattern), instead of one shared framebuffer re-attached per frame.
        std::vector<GLuint> framebuffers;
    };

    void ThreadMain();
    bool CreateInstance();
    bool GetSystem();
    bool CreateSession();
    bool SelectSwapchainFormat();
    bool CreateEyeSwapchains();
    bool CreateEyeSwapchain(EyeSwapchain& eye, uint32_t width, uint32_t height, uint32_t arraySize);
    void DestroyEyeSwapchains();
    static void DestroyEyeSwapchain(EyeSwapchain& eye);
    bool MultiviewFramebufferComplete();
    void ReconcileMultiview();
    void ApplyFoveation();
    void ApplyCpuPerfLevel();
    void BindEnvironment();
    void DestroySessionObjects();
    bool RecreateSession();
    void PollEvents();
    void HandleStateChange(XrSessionState state);
    void HandlePassthroughState(XrPassthroughStateChangedFlagsFB flags);
    // False only on a fatal failure (the loop ends); XR_ERROR_SESSION_LOST schedules a recreation instead.
    bool RenderFrame();
    bool FrameCallOk(XrResult result, const char* what);
    // eye: view index (0 = left, 1 = right); selects each quad's per-eye source region (P3.1 stereo).
    bool RenderEye(EyeSwapchain& eye, int eyeIndex, const XrView& view, const std::vector<QuadDesc>& quads,
                   bool transparentClear);
    bool RenderEyesMultiview(const std::vector<QuadDesc>& quads, uint32_t viewCount, bool transparentClear);
    // The space of a frame without a head orientation, fixed to the head as last seen (head_fallback.h); sets views_ to match.
    XrSpace LockToHead(uint32_t viewCount);
    void UnlockFromHead();
    float ScreenHeading() const;
    // Renders both eyes with quads and fills projectionLayer_. False on a swapchain failure.
    bool RenderProjection(const std::vector<QuadDesc>& quads, uint32_t viewCount, bool transparent);
    uint32_t EyeViewCount() const;
    void Teardown();
    void Post(std::function<void()> command);
    void RunCommands();
    int64_t ToMonotonicNs(XrTime time);
    void ReportInteractionProfiles();
    void PublishRenderInfo();

    JavaVM* vm_;
    jobject activity_;
    jobject appContext_;
    SessionCallbacks* callbacks_;
    std::thread thread_;
    std::atomic<bool> exitRequested_{false};
    std::atomic<bool> threadRunning_{false};
    // ReleaseAsync hand-over (see there).
    std::mutex releaseMutex_;
    bool threadFinished_ = false;
    std::function<void(JNIEnv*)> releaseCleanup_;

    EglContext egl_;
    XrInstance instance_ = XR_NULL_HANDLE;
    bool instanceSlotHeld_ = false;
    XrSystemId systemId_ = XR_NULL_SYSTEM_ID;
    XrSession session_ = XR_NULL_HANDLE;
    XrSpace appSpace_ = XR_NULL_HANDLE;
    XrSessionState state_ = XR_SESSION_STATE_UNKNOWN;
    bool sessionRunning_ = false;
    std::chrono::steady_clock::time_point lastIdleDrain_{};  // last OnIdle that drained a buffer (P2.6c)
    bool exitLoop_ = false;
    bool exitSessionRequested_ = false;
    bool recreatePending_ = false;
    int32_t recoveries_ = 0;
    std::chrono::steady_clock::time_point lastStateChange_ = std::chrono::steady_clock::now();
    XrResult lastResult_ = XR_SUCCESS;
    const char* endReason_ = "exit requested";
    std::vector<XrViewConfigurationView> configViews_;
    std::vector<EyeSwapchain> eyes_;  // multiview: one 2-layer swapchain; otherwise one per view
    bool multiviewActive_ = false;
    uint32_t eyeGeneration_ = 0;      // bumped whenever the eye swapchains are recreated
    std::vector<XrView> views_;
    // P2.5b: head pose of the last located views (FrameInfo::head).
    bool headValid_ = false;
    // The last views with an orientation; empty = none since the session began. LockToHead uses them.
    std::vector<XrView> seenViews_;
    XrSpace lockedSpace_ = XR_NULL_HANDLE;  // while the head's orientation is unknown
    int64_t lockedSinceNs_ = 0;
    float lockedYaw_ = 0.0f;  // where the default views look, while seenViews_ is empty
    uint32_t headLosses_ = 0;  // logged ones
    bool headLossLogged_ = false;
    XrSpace frameSpace_ = XR_NULL_HANDLE;  // appSpace_ or lockedSpace_: what this frame's layers are placed in
    int64_t hideHeadUntilNs_ = 0;          // OH4 test: act as if the orientation were unknown until then
    bool hideHead_ = false;
    XrPosef head_{{0, 0, 0, 1}, {0, 0, 0}};
    float eyeDistance_ = 0.0f;  // P2.12
    std::vector<XrCompositionLayerProjectionView> projectionViews_;
    XrCompositionLayerProjection projectionLayer_{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    std::vector<const XrCompositionLayerBaseHeader*> frameLayers_;
    std::vector<QuadDesc> projectionQuads_;
    int64_t swapchainFormat_ = 0;
    XrEnvironmentBlendMode blendMode_ = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    uint64_t frameCount_ = 0;

    // P0.6 additions.
    Scene scene_;
    QuadRenderer quads_;    // per-eye projection drawing (mediump, P0.6)
    QuadRenderer quadsMv_;  // P2.1: GL_OVR_multiview2 variant of quads_
    std::map<int32_t, ExternalTexture> textures_;  // render thread only
    ControllerInput input_;
    std::vector<std::string> inputSuggestions_;  // OH3
    Passthrough passthrough_;
    bool passthroughDesired_ = false;  // render thread; re-applied after a session recreation / reinit
    XrEnvironment environment_;  // P7.1
    jobject assetManager_ = nullptr;  // global ref while the environment may load
    FrameStatsBuffer frameStats_;
    const std::shared_ptr<PerfMetrics> perfMetrics_ = std::make_shared<PerfMetrics>();
    std::mutex commandMutex_;
    std::vector<std::function<void()>> commands_;
    bool hasRefreshRateExt_ = false;
    bool hasPassthroughExt_ = false;
    bool hasTimespecExt_ = false;
    bool hasPerfMetricsExt_ = false;  // XR_META_performance_metrics (HF20)
    bool hasLayerSettingsExt_ = false;
    // P2.1 extensions.
    bool hasFoveationExt_ = false;      // XR_FB_foveation + _configuration + XR_FB_swapchain_update_state
    bool hasEyeTrackedFoveationExt_ = false;
    bool hasThreadSettingsExt_ = false;
    bool hasPerfSettingsExt_ = false;
    PFN_xrPerfSettingsSetPerformanceLevelEXT setPerfLevel_ = nullptr;
    std::atomic<int32_t> cpuPerfLevel_{-1};  // -1 = never asked: the runtime's default stays
    bool perfLevelNew_ = false;  // this session was not given a level yet (render thread)
    bool hasUserPresenceExt_ = false;
    bool userPresenceSupported_ = false;
    // P2.2 colour space.
    bool hasColorSpaceExt_ = false;
    bool hasCylinderExt_ = false;  // XR_KHR_composition_layer_cylinder (P2.3)
    bool hasEquirectExt_ = false;  // XR_KHR_composition_layer_equirect2 (P5.1)
    PFN_xrSetColorSpaceFB setColorSpace_ = nullptr;
    std::atomic<int32_t> colorSpaceRequested_{-1};
    void ApplyColorSpace();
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
    PFN_xrSetAndroidApplicationThreadKHR setAndroidThread_ = nullptr;
    mutable std::mutex ratesMutex_;
    std::vector<float> refreshRates_;  // [current, supported...]
    float desiredRefreshHz_ = 0.0f;    // render thread; last explicit request, re-applied after begin / recreation
    XrTime lastDisplayTime_ = 0;
    // P2.1 multiview + foveation.
    PFNGLFRAMEBUFFERTEXTUREMULTIVIEWOVRPROC framebufferTextureMultiview_ = nullptr;
    bool multiviewSupported_ = false;  // GL_OVR_multiview2 + multiview shaders built
    std::atomic<bool> multiviewRequested_{true};
    Foveation foveation_;
    std::atomic<int32_t> foveationLevel_{0};
    std::atomic<bool> foveationDynamic_{false};
    std::atomic<float> foveationOffsetDeg_{0.0f};
    int32_t appliedFoveationLevel_ = 0;
    bool appliedFoveationDynamic_ = false;
    uint32_t foveationGeneration_ = 0;  // eyeGeneration_ the current level was applied to
    // Published for GetRenderInfo (any thread).
    mutable std::mutex infoMutex_;
    RenderInfo info_;
};

}  // namespace nuvioxr

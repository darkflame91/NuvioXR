#include "xr_session_runner.h"

#include <sys/prctl.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <mutex>

#include <android/asset_manager_jni.h>
#include <openxr/openxr_reflection.h>

#include "head_fallback.h"
#include "resource_counters.h"

namespace nuvioxr {

namespace {

constexpr XrViewConfigurationType kViewConfig = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
// Bounded shutdown: after RequestExit the runtime normally walks STOPPING -> IDLE -> EXITING quickly. If it does
// not (e.g. the session never became READY), the loop gives up after this long and tears down anyway.
constexpr auto kExitTimeout = std::chrono::seconds(3);
// The runtime can report XR_ERROR_FORM_FACTOR_UNAVAILABLE briefly (headset not ready); retry for a while.
constexpr auto kGetSystemTimeout = std::chrono::seconds(5);
// A new session waits this long for the previous session's XrInstance to be destroyed (one instance per process on
// Quest), then tries anyway.
constexpr auto kInstanceSlotTimeout = std::chrono::seconds(5);
// LOSS_PENDING / XR_ERROR_SESSION_LOST: session recreations allowed per runner before the loop gives up.
constexpr int32_t kMaxRecoveries = 2;
// While the session is not running (IDLE: headset asleep, app in the background) events are polled every
// kIdlePollFast for a short while after a state change, then every kIdlePollSlow.
constexpr auto kIdlePollFast = std::chrono::milliseconds(5);
constexpr auto kIdlePollSlow = std::chrono::milliseconds(50);
constexpr auto kIdleFastWindow = std::chrono::seconds(2);
// P2.6c: while OnIdle keeps draining texture buffers (a producer still queues frames), poll every kIdlePollDrain for
// kIdleDrainWindow after the last drained buffer, so a 60 fps producer never fills its queue.
constexpr auto kIdlePollDrain = std::chrono::milliseconds(8);
constexpr auto kIdleDrainWindow = std::chrono::seconds(1);
// GL internal formats (GLES3 headers have both, named here for clarity).
constexpr int64_t kFormatSrgba8 = GL_SRGB8_ALPHA8;
constexpr int64_t kFormatRgba8 = GL_RGBA8;
constexpr float kNearZ = 0.05f;
constexpr float kFarZ = 100.0f;
// OH4 (com.nuvio.xr.runtime.XrMissing.HEAD_POSE): a new session acts as if the runtime did not know the head's direction yet.
constexpr const char* kTestNoHeadPose = "NUVIOXR_test_no_head_pose";
constexpr int64_t kTestNoHeadPoseNs = 20'000'000'000;
constexpr int64_t kHeadLossLogNs = 100'000'000;

bool HasExtension(const std::vector<XrExtensionProperties>& extensions, const char* name) {
    for (const auto& ext : extensions) {
        if (strcmp(ext.extensionName, name) == 0) return true;
    }
    return false;
}

bool HasGlExtension(const char* name) {
    GLint count = 0;
    glGetIntegerv(GL_NUM_EXTENSIONS, &count);
    for (GLint i = 0; i < count; ++i) {
        const char* ext = reinterpret_cast<const char*>(glGetStringi(GL_EXTENSIONS, static_cast<GLuint>(i)));
        if (ext != nullptr && strcmp(ext, name) == 0) return true;
    }
    return false;
}

// OH4: `offered` without what a debug test hides.
std::vector<std::string> Known(SessionCallbacks* callbacks, const std::vector<std::string>& offered) {
    return callbacks != nullptr ? callbacks->OnExtensions(offered) : offered;
}

int64_t NowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch())
            .count();
}

std::mutex gLoaderMutex;
bool gLoaderInitialized = false;

// One XrInstance per process (Quest): live session instances, counted across runners.
std::mutex gInstanceMutex;
std::condition_variable gInstanceCv;
int gLiveInstances = 0;

}  // namespace

const char* ResultName(XrResult result) {
#define NUVIO_XR_RESULT_CASE(name, value) \
    case name:                            \
        return #name;
    switch (result) {
        XR_LIST_ENUM_XrResult(NUVIO_XR_RESULT_CASE)
        default:
            return "XR_RESULT_UNKNOWN";
    }
#undef NUVIO_XR_RESULT_CASE
}

const char* SessionStateName(XrSessionState state) {
    switch (state) {
        case XR_SESSION_STATE_UNKNOWN: return "UNKNOWN";
        case XR_SESSION_STATE_IDLE: return "IDLE";
        case XR_SESSION_STATE_READY: return "READY";
        case XR_SESSION_STATE_SYNCHRONIZED: return "SYNCHRONIZED";
        case XR_SESSION_STATE_VISIBLE: return "VISIBLE";
        case XR_SESSION_STATE_FOCUSED: return "FOCUSED";
        case XR_SESSION_STATE_STOPPING: return "STOPPING";
        case XR_SESSION_STATE_LOSS_PENDING: return "LOSS_PENDING";
        case XR_SESSION_STATE_EXITING: return "EXITING";
        default: return "INVALID";
    }
}

int32_t DefaultLifecycleActions(XrSessionState state, bool exitRequested, bool canRecreate) {
    switch (state) {
        case XR_SESSION_STATE_READY: return exitRequested ? kActionExitLoop : kActionBeginSession;
        case XR_SESSION_STATE_STOPPING: return kActionEndSession;
        case XR_SESSION_STATE_EXITING: return kActionExitLoop;
        case XR_SESSION_STATE_LOSS_PENDING:
            return canRecreate && !exitRequested ? kActionRecreateSession : kActionExitLoop;
        default: return kActionNone;
    }
}

XrResult InitializeLoader(JavaVM* vm, jobject applicationContext) {
    std::lock_guard<std::mutex> lock(gLoaderMutex);
    if (gLoaderInitialized) return XR_SUCCESS;
    PFN_xrInitializeLoaderKHR initializeLoader = nullptr;
    XrResult result = xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR",
                                            reinterpret_cast<PFN_xrVoidFunction*>(&initializeLoader));
    if (XR_FAILED(result) || initializeLoader == nullptr) {
        XR_LOGE("xrInitializeLoaderKHR not available: %s", ResultName(result));
        return XR_FAILED(result) ? result : XR_ERROR_FUNCTION_UNSUPPORTED;
    }
    XrLoaderInitInfoAndroidKHR info{XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
    info.applicationVM = vm;
    info.applicationContext = applicationContext;
    result = initializeLoader(reinterpret_cast<const XrLoaderInitInfoBaseHeaderKHR*>(&info));
    if (XR_FAILED(result)) {
        XR_LOGE("xrInitializeLoaderKHR failed: %s", ResultName(result));
        return result;
    }
    gLoaderInitialized = true;
    XR_LOGI("OpenXR loader initialized (headers %d.%d.%d)", XR_VERSION_MAJOR(XR_CURRENT_API_VERSION),
            XR_VERSION_MINOR(XR_CURRENT_API_VERSION), XR_VERSION_PATCH(XR_CURRENT_API_VERSION));
    return XR_SUCCESS;
}

XrSessionRunner::XrSessionRunner(JavaVM* vm, jobject activity, jobject appContext, SessionCallbacks* callbacks)
    : vm_(vm), activity_(activity), appContext_(appContext), callbacks_(callbacks) {}

XrSessionRunner::~XrSessionRunner() {
    // Normally the thread is gone (ReleaseAsync joined it or detached it and this runs on it as its last action).
    RequestExit();
    if (thread_.joinable() && thread_.get_id() != std::this_thread::get_id()) thread_.join();
}

bool XrSessionRunner::Start() {
    if (thread_.joinable()) return false;
    exitRequested_ = false;
    threadRunning_ = true;
    {
        std::lock_guard<std::mutex> lock(releaseMutex_);
        threadFinished_ = false;
    }
    thread_ = std::thread(&XrSessionRunner::ThreadMain, this);
    return true;
}

void XrSessionRunner::RequestExit() { exitRequested_ = true; }

void XrSessionRunner::ReleaseAsync(std::function<void(JNIEnv*)> cleanup, JNIEnv* callerEnv) {
    RequestExit();
    {
        std::lock_guard<std::mutex> lock(releaseMutex_);
        if (thread_.joinable() && !threadFinished_) {
            // The render thread tears down and runs cleanup itself; the caller (main thread) returns at once.
            releaseCleanup_ = std::move(cleanup);
            thread_.detach();
            return;
        }
    }
    // Finished (only DetachCurrentThread left, so this join returns at once) or never started.
    if (thread_.joinable()) thread_.join();
    if (cleanup) cleanup(callerEnv);
}

void XrSessionRunner::ThreadMain() {
    prctl(PR_SET_NAME, "NuvioXR-render", 0, 0, 0);
    JavaVM* const vm = vm_;  // `this` may be deleted by the release cleanup at the very end
    JNIEnv* env = nullptr;
    JavaVMAttachArgs attachArgs{JNI_VERSION_1_6, "NuvioXR-render", nullptr};
    if (vm->AttachCurrentThread(&env, &attachArgs) != JNI_OK) {
        // Practically unreachable. Nothing was created; ReleaseAsync (later) joins and cleans up on its caller. If it
        // already handed the cleanup over, the JNI glue leaks: it cannot run without a JNIEnv.
        XR_LOGE("AttachCurrentThread failed");
        threadRunning_ = false;
        std::lock_guard<std::mutex> lock(releaseMutex_);
        threadFinished_ = true;
        return;
    }

    lastResult_ = InitializeLoader(vm_, appContext_);
    bool ok = XR_SUCCEEDED(lastResult_) && CreateInstance() && GetSystem() && egl_.Create();
    if (ok) {
        // Multiview (GL_OVR_multiview2) for the projection layer's eye buffers: needs the GL extension, the entry
        // point and the multiview shader variants; otherwise one swapchain per eye.
        if (HasGlExtension("GL_OVR_multiview2") && !Known(callbacks_, {"GL_OVR_multiview2"}).empty()) {
            framebufferTextureMultiview_ = reinterpret_cast<PFNGLFRAMEBUFFERTEXTUREMULTIVIEWOVRPROC>(
                    eglGetProcAddress("glFramebufferTextureMultiviewOVR"));
        }
        XR_LOGI("GL_OVR_multiview2 %s", framebufferTextureMultiview_ != nullptr ? "available" : "unavailable");
    }
    ok = ok && CreateSession() && SelectSwapchainFormat();
    if (ok) {
        const bool linear = swapchainFormat_ == kFormatSrgba8;
        if (!quads_.Init(linear)) XR_LOGW("quad renderer unavailable; frames stay black");
        if (framebufferTextureMultiview_ != nullptr) {
            multiviewSupported_ = quadsMv_.Init(linear, /*highPrecision=*/false, /*multiview=*/true);
            if (!multiviewSupported_) {
                quadsMv_.Destroy();
                XR_LOGW("multiview shaders unavailable; per-eye swapchains");
            } else {
                features_ |= 64;
            }
        }
        ok = CreateEyeSwapchains();
    }
    if (ok) {
        QuadLayers::Config layerConfig;
        layerConfig.session = session_;
        layerConfig.space = appSpace_;
        layerConfig.format = swapchainFormat_;
        layerConfig.linearOutput = swapchainFormat_ == kFormatSrgba8;
        layerConfig.maxWidth = maxSwapchainWidth_;
        layerConfig.maxHeight = maxSwapchainHeight_;
        layerConfig.layerSettingsExt = hasLayerSettingsExt_;
        layerConfig.cylinderExt = hasCylinderExt_;
        layerConfig.equirectExt = hasEquirectExt_;
        layerConfig.yuvTarget =
                HasGlExtension("GL_EXT_YUV_target") && !Known(callbacks_, {"GL_EXT_YUV_target"}).empty();
        if (layers_.Init(layerConfig)) {
            features_ |= 32;
            if (layers_.yuvTargetReady()) features_ |= 2048;
        } else {
            XR_LOGW("compositor-layer path unavailable; quads are drawn into the projection layer");
        }
    }
    if (ok) {  // P7.1
        jclass contextClass = env->GetObjectClass(appContext_);
        jmethodID getAssets = env->GetMethodID(contextClass, "getAssets", "()Landroid/content/res/AssetManager;");
        jobject assets = getAssets != nullptr ? env->CallObjectMethod(appContext_, getAssets) : nullptr;
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (assets != nullptr) {
            assetManager_ = env->NewGlobalRef(assets);
            env->DeleteLocalRef(assets);
        }
        env->DeleteLocalRef(contextClass);
        environment_.Init(egl_.display(), egl_.config(), egl_.context(),
                          assetManager_ != nullptr ? AAssetManager_fromJava(env, assetManager_) : nullptr,
                          [this](const std::string& name, XrEnvironment::Status status, size_t bytes) {
                              if (callbacks_ != nullptr) {
                                  callbacks_->OnSceneChanged(name, status, static_cast<int64_t>(bytes));
                              }
                          });
        BindEnvironment();
    }
    if (!ok) {
        // CreateInstance keeps its own reason when exit was requested before setup started.
        if (strcmp(endReason_, "exit requested before setup") != 0) endReason_ = "setup failed";
        if (XR_SUCCEEDED(lastResult_)) lastResult_ = XR_ERROR_RUNTIME_FAILURE;  // EGL failure
    }

    auto exitDeadline = std::chrono::steady_clock::time_point::max();
    while (ok && !exitLoop_) {
        if (exitRequested_ && !exitSessionRequested_) {
            exitSessionRequested_ = true;
            exitDeadline = std::chrono::steady_clock::now() + kExitTimeout;
            if (sessionRunning_) {
                XrResult r = xrRequestExitSession(session_);
                XR_LOGI("xrRequestExitSession: %s", ResultName(r));
                if (XR_FAILED(r)) break;
            } else {
                // Not running (IDLE: asleep / in the background, or never begun): nothing to hand back to the runtime.
                XR_LOGI("exit requested while session not running (state %s)", SessionStateName(state_));
                break;
            }
        }
        if (exitSessionRequested_ && std::chrono::steady_clock::now() > exitDeadline) {
            XR_LOGW("session did not reach EXITING within the timeout (state %s); tearing down", SessionStateName(state_));
            break;
        }

        PollEvents();
        if (exitLoop_) break;
        if (recreatePending_) {
            recreatePending_ = false;
            if (!RecreateSession()) {
                endReason_ = "session recreation failed";
                break;
            }
            continue;
        }
        RunCommands();
        if (exitLoop_) break;

        if (!sessionRunning_) {
            // IDLE/READY-before-begin/EXITING: nothing to render. Poll fast right after a state change, then slowly
            // (hours of headset sleep should not wake the CPU 200 times a second). P2.6c: external textures are
            // drained meanwhile (no frame loop latches them), faster while a producer still queues buffers.
            if (callbacks_ != nullptr && !textures_.empty() && callbacks_->OnIdle()) {
                lastIdleDrain_ = std::chrono::steady_clock::now();
            }
            const auto now = std::chrono::steady_clock::now();
            const bool draining = now - lastIdleDrain_ < kIdleDrainWindow;
            const bool recent = now - lastStateChange_ < kIdleFastWindow;
            std::this_thread::sleep_for(draining ? kIdlePollDrain : recent ? kIdlePollFast : kIdlePollSlow);
            continue;
        }
        if (!RenderFrame()) {
            endReason_ = "frame loop failed";
            break;
        }
    }

    XR_LOGI("session loop ended: %s (%s), %llu frames", endReason_, ResultName(lastResult_),
            static_cast<unsigned long long>(frameCount_));
    if (callbacks_ != nullptr) callbacks_->OnSessionEnded(lastResult_, endReason_);
    Teardown();
    if (assetManager_ != nullptr) env->DeleteGlobalRef(assetManager_);
    assetManager_ = nullptr;
    threadRunning_ = false;

    std::function<void(JNIEnv*)> cleanup;
    {
        std::lock_guard<std::mutex> lock(releaseMutex_);
        threadFinished_ = true;
        cleanup = std::move(releaseCleanup_);
    }
    // ReleaseAsync already handed the runner over: free it (and the JNI glue) here. Nothing may touch `this` after.
    if (cleanup) cleanup(env);
    vm->DetachCurrentThread();
}

bool XrSessionRunner::CreateInstance() {
    uint32_t extensionCount = 0;
    XR_CHECK(xrEnumerateInstanceExtensionProperties(nullptr, 0, &extensionCount, nullptr));
    std::vector<XrExtensionProperties> extensions(extensionCount, {XR_TYPE_EXTENSION_PROPERTIES});
    XR_CHECK(xrEnumerateInstanceExtensionProperties(nullptr, extensionCount, &extensionCount, extensions.data()));
    {
        std::vector<std::string> names;
        for (const auto& ext : extensions) names.emplace_back(ext.extensionName);
        names = Known(callbacks_, names);
        hideHead_ = std::find(names.begin(), names.end(), kTestNoHeadPose) != names.end();
        extensions.erase(std::remove_if(extensions.begin(), extensions.end(),
                                        [&names](const XrExtensionProperties& ext) {
                                            return std::find(names.begin(), names.end(), ext.extensionName) == names.end();
                                        }),
                         extensions.end());
    }
    bool hasGles = false;
    bool hasAndroidCreate = false;
    for (const auto& ext : extensions) {
        if (strcmp(ext.extensionName, XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME) == 0) hasGles = true;
        if (strcmp(ext.extensionName, XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME) == 0) hasAndroidCreate = true;
    }
    XR_LOGI("runtime offers %u instance extensions (opengl_es_enable=%d, android_create_instance=%d)", extensionCount,
            hasGles, hasAndroidCreate);
    if (!hasGles || !hasAndroidCreate) {
        lastResult_ = XR_ERROR_EXTENSION_NOT_PRESENT;
        XR_LOGE("required instance extensions missing");
        return false;
    }

    // Optional: refresh rate control, passthrough (offered on Quest only with the PASSTHROUGH manifest feature) and
    // XrTime <-> CLOCK_MONOTONIC conversion (to compare display times with SurfaceTexture timestamps).
    hasRefreshRateExt_ = HasExtension(extensions, XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME);
    hasPassthroughExt_ = HasExtension(extensions, XR_FB_PASSTHROUGH_EXTENSION_NAME);
    hasTimespecExt_ = HasExtension(extensions, XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME);
    // P2.0: per-layer super-sampling / sharpening for the compositor quad layers (Quest).
    hasLayerSettingsExt_ = HasExtension(extensions, XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME);
    // P2.1: fixed foveation of the eye buffers, render-thread registration, user presence (diagnostics).
    hasFoveationExt_ = HasExtension(extensions, XR_FB_FOVEATION_EXTENSION_NAME) &&
                       HasExtension(extensions, XR_FB_FOVEATION_CONFIGURATION_EXTENSION_NAME) &&
                       HasExtension(extensions, XR_FB_SWAPCHAIN_UPDATE_STATE_EXTENSION_NAME);
    hasEyeTrackedFoveationExt_ = HasExtension(extensions, XR_META_FOVEATION_EYE_TRACKED_EXTENSION_NAME);
    hasThreadSettingsExt_ = HasExtension(extensions, XR_KHR_ANDROID_THREAD_SETTINGS_EXTENSION_NAME);
    hasUserPresenceExt_ = HasExtension(extensions, XR_EXT_USER_PRESENCE_EXTENSION_NAME);
    // P2.2: the HMD's native colour space (diagnostics) and an optional explicit source colour space (A/B switch).
    hasColorSpaceExt_ = HasExtension(extensions, XR_FB_COLOR_SPACE_EXTENSION_NAME);
    // P2.3: curved screens as cylinder layers (else flat quad layers, logged by QuadLayers).
    hasCylinderExt_ = HasExtension(extensions, XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME);
    // P5.1: VR video on a sphere around the viewer (else flat).
    hasEquirectExt_ = HasExtension(extensions, XR_KHR_COMPOSITION_LAYER_EQUIRECT2_EXTENSION_NAME);
    // HF20: device stats overlay; collects nothing until PerfMetrics::SetEnabled(true).
    hasPerfMetricsExt_ = HasExtension(extensions, XR_META_PERFORMANCE_METRICS_EXTENSION_NAME);
    // CPU level hint while 2D to 3D runs its model.
    hasPerfSettingsExt_ = HasExtension(extensions, XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME);
    std::vector<const char*> enabledExtensions = {XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME,
                                                  XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME};
    if (hasRefreshRateExt_) enabledExtensions.push_back(XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME);
    if (hasPassthroughExt_) enabledExtensions.push_back(XR_FB_PASSTHROUGH_EXTENSION_NAME);
    if (hasTimespecExt_) enabledExtensions.push_back(XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME);
    if (hasLayerSettingsExt_) enabledExtensions.push_back(XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME);
    if (hasFoveationExt_) {
        enabledExtensions.push_back(XR_FB_FOVEATION_EXTENSION_NAME);
        enabledExtensions.push_back(XR_FB_FOVEATION_CONFIGURATION_EXTENSION_NAME);
        enabledExtensions.push_back(XR_FB_SWAPCHAIN_UPDATE_STATE_EXTENSION_NAME);
    }
    if (hasThreadSettingsExt_) enabledExtensions.push_back(XR_KHR_ANDROID_THREAD_SETTINGS_EXTENSION_NAME);
    if (hasUserPresenceExt_) enabledExtensions.push_back(XR_EXT_USER_PRESENCE_EXTENSION_NAME);
    if (hasColorSpaceExt_) enabledExtensions.push_back(XR_FB_COLOR_SPACE_EXTENSION_NAME);
    if (hasPerfMetricsExt_) enabledExtensions.push_back(XR_META_PERFORMANCE_METRICS_EXTENSION_NAME);
    if (hasPerfSettingsExt_) enabledExtensions.push_back(XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME);
    // OH3: hands, Pico and HTC controllers.
    for (const char* name : {XR_EXT_HAND_INTERACTION_EXTENSION_NAME, XR_BD_CONTROLLER_INTERACTION_EXTENSION_NAME,
                             XR_BD_ULTRA_CONTROLLER_INTERACTION_EXTENSION_NAME,
                             XR_HTC_VIVE_FOCUS3_CONTROLLER_INTERACTION_EXTENSION_NAME}) {
        if (HasExtension(extensions, name)) enabledExtensions.push_back(name);
    }
    if (hasCylinderExt_) {
        enabledExtensions.push_back(XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME);
        features_ |= 8192;
    }
    if (hasEquirectExt_) {
        enabledExtensions.push_back(XR_KHR_COMPOSITION_LAYER_EQUIRECT2_EXTENSION_NAME);
        features_ |= 16384;
    }
    if (hasEyeTrackedFoveationExt_) features_ |= 256;  // detected only (needs the eye-tracking permission)
    XR_LOGI("optional extensions: display_refresh_rate=%d passthrough=%d convert_timespec=%d "
            "composition_layer_settings=%d foveation=%d eye_tracked_foveation=%d (not enabled) thread_settings=%d "
            "user_presence=%d color_space=%d composition_layer_cylinder=%d composition_layer_equirect2=%d "
            "performance_settings=%d",
            hasRefreshRateExt_, hasPassthroughExt_, hasTimespecExt_, hasLayerSettingsExt_, hasFoveationExt_,
            hasEyeTrackedFoveationExt_, hasThreadSettingsExt_, hasUserPresenceExt_, hasColorSpaceExt_, hasCylinderExt_,
            hasEquirectExt_, hasPerfSettingsExt_);
    XrInstanceCreateInfoAndroidKHR androidInfo{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
    androidInfo.applicationVM = vm_;
    androidInfo.applicationActivity = activity_;

    XrInstanceCreateInfo createInfo{XR_TYPE_INSTANCE_CREATE_INFO};
    createInfo.next = &androidInfo;
    createInfo.enabledExtensionCount = static_cast<uint32_t>(enabledExtensions.size());
    createInfo.enabledExtensionNames = enabledExtensions.data();
    strncpy(createInfo.applicationInfo.applicationName, "NuvioXR", XR_MAX_APPLICATION_NAME_SIZE - 1);
    createInfo.applicationInfo.applicationVersion = 1;
    strncpy(createInfo.applicationInfo.engineName, "NuvioXR", XR_MAX_ENGINE_NAME_SIZE - 1);
    createInfo.applicationInfo.engineVersion = 1;

    // One XrInstance per process (Quest): wait - here, on the render thread - until a previous session (released
    // asynchronously, see ReleaseAsync) has destroyed its instance.
    {
        std::unique_lock<std::mutex> lock(gInstanceMutex);
        const auto deadline = std::chrono::steady_clock::now() + kInstanceSlotTimeout;
        bool waited = false;
        while (gLiveInstances > 0 && !exitRequested_ && std::chrono::steady_clock::now() < deadline) {
            waited = true;
            gInstanceCv.wait_for(lock, std::chrono::milliseconds(100));
        }
        if (exitRequested_) {
            // Released/closed while waiting for the slot: the activity may already be destroyed, so do not touch the
            // runtime at all. No slot was taken (Teardown only decrements when instanceSlotHeld_), instance_ stays null.
            endReason_ = "exit requested before setup";
            XR_LOGI("exit requested while waiting for the instance slot; skipping setup");
            return false;
        }
        if (gLiveInstances > 0) {
            XR_LOGW("%d previous session instance(s) still alive; creating the instance anyway", gLiveInstances);
        } else if (waited) {
            XR_LOGI("previous session's instance released; continuing");
        }
        ++gLiveInstances;
        instanceSlotHeld_ = true;
    }

    // Prefer OpenXR 1.1; fall back to 1.0 for runtimes that do not support it yet.
    createInfo.applicationInfo.apiVersion = XR_API_VERSION_1_1;
    XrResult result = xrCreateInstance(&createInfo, &instance_);
    if (result == XR_ERROR_API_VERSION_UNSUPPORTED) {
        XR_LOGW("OpenXR 1.1 unsupported by the runtime, retrying with 1.0");
        createInfo.applicationInfo.apiVersion = XR_API_VERSION_1_0;
        result = xrCreateInstance(&createInfo, &instance_);
    }
    XR_CHECK(result);
    Resources().xrInstances++;

    XrInstanceProperties props{XR_TYPE_INSTANCE_PROPERTIES};
    XR_CHECK(xrGetInstanceProperties(instance_, &props));
    XR_LOGI("instance created: runtime \"%s\" %u.%u.%u, api %u.%u", props.runtimeName,
            XR_VERSION_MAJOR(props.runtimeVersion), XR_VERSION_MINOR(props.runtimeVersion),
            XR_VERSION_PATCH(props.runtimeVersion), XR_VERSION_MAJOR(createInfo.applicationInfo.apiVersion),
            XR_VERSION_MINOR(createInfo.applicationInfo.apiVersion));
    if (callbacks_ != nullptr) {
        inputSuggestions_ = callbacks_->OnInteractionProfiles({enabledExtensions.begin(), enabledExtensions.end()},
                                                              createInfo.applicationInfo.apiVersion >= XR_API_VERSION_1_1);
    }
    return true;
}

bool XrSessionRunner::GetSystem() {
    XrSystemGetInfo getInfo{XR_TYPE_SYSTEM_GET_INFO};
    getInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
    const auto deadline = std::chrono::steady_clock::now() + kGetSystemTimeout;
    XrResult result;
    while ((result = xrGetSystem(instance_, &getInfo, &systemId_)) == XR_ERROR_FORM_FACTOR_UNAVAILABLE &&
           !exitRequested_ && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    XR_CHECK(result);

    XrSystemProperties props{XR_TYPE_SYSTEM_PROPERTIES};
    XrSystemUserPresencePropertiesEXT presence{XR_TYPE_SYSTEM_USER_PRESENCE_PROPERTIES_EXT};
    XrSystemColorSpacePropertiesFB colorSpace{XR_TYPE_SYSTEM_COLOR_SPACE_PROPERTIES_FB};
    colorSpace.colorSpace = XR_COLOR_SPACE_MAX_ENUM_FB;
    if (hasColorSpaceExt_) {
        colorSpace.next = props.next;
        props.next = &colorSpace;
    }
    if (hasUserPresenceExt_) {
        presence.next = props.next;
        props.next = &presence;
    }
    XR_CHECK(xrGetSystemProperties(instance_, systemId_, &props));
    if (hasColorSpaceExt_ && colorSpace.colorSpace != XR_COLOR_SPACE_MAX_ENUM_FB) {
        std::lock_guard<std::mutex> lock(infoMutex_);
        info_.colorSpaceNative = static_cast<int32_t>(colorSpace.colorSpace);
        XR_LOGI("HMD native colour space %d (XrColorSpaceFB)", info_.colorSpaceNative);
    }
    XR_LOGI("HMD system \"%s\" (vendor 0x%x), max swapchain %ux%u, orientation/position tracking %d/%d",
            props.systemName, props.vendorId, props.graphicsProperties.maxSwapchainImageWidth,
            props.graphicsProperties.maxSwapchainImageHeight, props.trackingProperties.orientationTracking,
            props.trackingProperties.positionTracking);
    maxLayerCount_ = props.graphicsProperties.maxLayerCount;
    maxSwapchainWidth_ = static_cast<int32_t>(props.graphicsProperties.maxSwapchainImageWidth);
    maxSwapchainHeight_ = static_cast<int32_t>(props.graphicsProperties.maxSwapchainImageHeight);
    userPresenceSupported_ = hasUserPresenceExt_ && presence.supportsUserPresence == XR_TRUE;
    if (userPresenceSupported_) features_ |= 1024;
    XR_LOGI("max composition layers %u, user presence %d", maxLayerCount_, userPresenceSupported_);

    uint32_t viewCount = 0;
    XR_CHECK(xrEnumerateViewConfigurationViews(instance_, systemId_, kViewConfig, 0, &viewCount, nullptr));
    configViews_.assign(viewCount, {XR_TYPE_VIEW_CONFIGURATION_VIEW});
    XR_CHECK(xrEnumerateViewConfigurationViews(instance_, systemId_, kViewConfig, viewCount, &viewCount,
                                               configViews_.data()));
    for (uint32_t i = 0; i < viewCount; ++i) {
        XR_LOGI("view %u: recommended %ux%u (max %ux%u), samples %u", i, configViews_[i].recommendedImageRectWidth,
                configViews_[i].recommendedImageRectHeight, configViews_[i].maxImageRectWidth,
                configViews_[i].maxImageRectHeight, configViews_[i].recommendedSwapchainSampleCount);
    }

    // Required by XR_KHR_opengl_es_enable before xrCreateSession.
    PFN_xrGetOpenGLESGraphicsRequirementsKHR getRequirements = nullptr;
    XR_CHECK(xrGetInstanceProcAddr(instance_, "xrGetOpenGLESGraphicsRequirementsKHR",
                                   reinterpret_cast<PFN_xrVoidFunction*>(&getRequirements)));
    XrGraphicsRequirementsOpenGLESKHR requirements{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
    XR_CHECK(getRequirements(instance_, systemId_, &requirements));
    XR_LOGI("GLES requirements: min %u.%u, max %u.%u", XR_VERSION_MAJOR(requirements.minApiVersionSupported),
            XR_VERSION_MINOR(requirements.minApiVersionSupported),
            XR_VERSION_MAJOR(requirements.maxApiVersionSupported),
            XR_VERSION_MINOR(requirements.maxApiVersionSupported));
    return true;
}

bool XrSessionRunner::CreateSession() {
    XrGraphicsBindingOpenGLESAndroidKHR binding{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
    binding.display = egl_.display();
    binding.config = egl_.config();
    binding.context = egl_.context();

    XrSessionCreateInfo createInfo{XR_TYPE_SESSION_CREATE_INFO};
    createInfo.next = &binding;
    createInfo.systemId = systemId_;
    XR_CHECK(xrCreateSession(instance_, &createInfo, &session_));
    Resources().xrSessions++;
    XR_LOGI("session created");
    hideHeadUntilNs_ = hideHead_ ? NowNs() + kTestNoHeadPoseNs : 0;
    state_ = XR_SESSION_STATE_UNKNOWN;
    lastStateChange_ = std::chrono::steady_clock::now();

    // LOCAL space: origin at the head position when the session started; a recenter (system gesture) moves it, and
    // with it every quad (the screen comes back in front of the user). Reference-space change events are forwarded.
    XrReferenceSpaceCreateInfo spaceInfo{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
    spaceInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
    spaceInfo.poseInReferenceSpace.orientation.w = 1.0f;
    XR_CHECK(xrCreateReferenceSpace(session_, &spaceInfo, &appSpace_));
    Resources().xrSpaces++;

    uint32_t blendCount = 0;
    XR_CHECK(xrEnumerateEnvironmentBlendModes(instance_, systemId_, kViewConfig, 0, &blendCount, nullptr));
    std::vector<XrEnvironmentBlendMode> blendModes(blendCount);
    XR_CHECK(xrEnumerateEnvironmentBlendModes(instance_, systemId_, kViewConfig, blendCount, &blendCount,
                                              blendModes.data()));
    bool hasOpaque = false;
    for (auto mode : blendModes) hasOpaque |= mode == XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    blendMode_ = hasOpaque || blendModes.empty() ? XR_ENVIRONMENT_BLEND_MODE_OPAQUE : blendModes[0];
    XR_LOGI("%u blend modes, using %d", blendCount, blendMode_);

    int32_t features = hasLayerSettingsExt_ ? 16 : 0;
    if (hasRefreshRateExt_ &&
        XR_SUCCEEDED(xrGetInstanceProcAddr(instance_, "xrEnumerateDisplayRefreshRatesFB",
                                           reinterpret_cast<PFN_xrVoidFunction*>(&enumerateRefreshRates_))) &&
        XR_SUCCEEDED(xrGetInstanceProcAddr(instance_, "xrGetDisplayRefreshRateFB",
                                           reinterpret_cast<PFN_xrVoidFunction*>(&getRefreshRate_))) &&
        XR_SUCCEEDED(xrGetInstanceProcAddr(instance_, "xrRequestDisplayRefreshRateFB",
                                           reinterpret_cast<PFN_xrVoidFunction*>(&requestRefreshRate_)))) {
        uint32_t rateCount = 0;
        std::vector<float> rates;
        if (XR_SUCCEEDED(enumerateRefreshRates_(session_, 0, &rateCount, nullptr)) && rateCount > 0) {
            rates.resize(rateCount);
            enumerateRefreshRates_(session_, rateCount, &rateCount, rates.data());
        }
        float current = 0.0f;
        getRefreshRate_(session_, &current);
        std::lock_guard<std::mutex> lock(ratesMutex_);
        refreshRates_.clear();
        refreshRates_.push_back(current);
        refreshRates_.insert(refreshRates_.end(), rates.begin(), rates.end());
        features |= 1;
        XR_LOGI("display refresh rate %.1f Hz, %u rates supported", current, rateCount);
    } else {
        requestRefreshRate_ = nullptr;
    }
    if (hasPassthroughExt_ && passthrough_.Load(instance_)) features |= 2;
    if (hasTimespecExt_ &&
        XR_SUCCEEDED(xrGetInstanceProcAddr(instance_, "xrConvertTimeToTimespecTimeKHR",
                                           reinterpret_cast<PFN_xrVoidFunction*>(&convertTimeToTimespec_)))) {
        features |= 4;
    } else {
        convertTimeToTimespec_ = nullptr;
    }
    if (input_.Init(instance_, session_, inputSuggestions_)) features |= 8;
    if (hasFoveationExt_ && foveation_.Load(instance_)) features |= 128;
    // Frame pacing: tell the runtime which thread renders (it schedules / boosts it accordingly on Quest).
    if (hasThreadSettingsExt_ &&
        XR_SUCCEEDED(xrGetInstanceProcAddr(instance_, "xrSetAndroidApplicationThreadKHR",
                                           reinterpret_cast<PFN_xrVoidFunction*>(&setAndroidThread_))) &&
        setAndroidThread_ != nullptr) {
        const XrResult r =
                setAndroidThread_(session_, XR_ANDROID_THREAD_TYPE_RENDERER_MAIN_KHR, static_cast<uint32_t>(gettid()));
        XR_LOGI("xrSetAndroidApplicationThreadKHR(RENDERER_MAIN, tid %d): %s", static_cast<int>(gettid()),
                ResultName(r));
        if (XR_SUCCEEDED(r)) features |= 512;
    }
    if (hasColorSpaceExt_ &&
        XR_SUCCEEDED(xrGetInstanceProcAddr(instance_, "xrSetColorSpaceFB",
                                           reinterpret_cast<PFN_xrVoidFunction*>(&setColorSpace_))) &&
        setColorSpace_ != nullptr) {
        features |= 4096;
        ApplyColorSpace();
    } else {
        setColorSpace_ = nullptr;
    }
    if (hasPerfMetricsExt_) perfMetrics_->Attach(instance_, session_);
    if (hasPerfSettingsExt_ &&
        XR_SUCCEEDED(xrGetInstanceProcAddr(instance_, "xrPerfSettingsSetPerformanceLevelEXT",
                                           reinterpret_cast<PFN_xrVoidFunction*>(&setPerfLevel_))) &&
        setPerfLevel_ != nullptr) {
        features |= 32768;
        perfLevelNew_ = true;  // a new session starts at the default; asked for once it has begun
    } else {
        setPerfLevel_ = nullptr;
    }
    features_ |= features;
    return true;
}

void XrSessionRunner::SetColorSpace(int32_t colorSpace) {
    colorSpaceRequested_ = colorSpace;
    Post([this]() { ApplyColorSpace(); });
}

void XrSessionRunner::ApplyColorSpace() {
    const int32_t requested = colorSpaceRequested_.load();
    // -1 = keep the runtime's default (nothing is called; a value set earlier in this session stays until the next
    // session). Applied after every session creation.
    if (requested < 0 || setColorSpace_ == nullptr || session_ == XR_NULL_HANDLE) return;
    const XrResult r = setColorSpace_(session_, static_cast<XrColorSpaceFB>(requested));
    XR_LOGI("xrSetColorSpaceFB(%d): %s", requested, ResultName(r));
    std::lock_guard<std::mutex> lock(infoMutex_);
    info_.colorSpaceSet = XR_SUCCEEDED(r) ? requested : -1;
    info_.colorSpaceResult = static_cast<int32_t>(r);
}

void XrSessionRunner::SetCpuPerfLevel(int32_t level) {
    cpuPerfLevel_ = level;
    Post([this]() { ApplyCpuPerfLevel(); });
}

void XrSessionRunner::ApplyCpuPerfLevel() {
    const int32_t level = cpuPerfLevel_.load();
    if (level < 0 || session_ == XR_NULL_HANDLE) return;
    if (setPerfLevel_ != nullptr && !sessionRunning_) return;  // applied by HandleStateChange after xrBeginSession
    if (setPerfLevel_ == nullptr) {
        XR_LOGI("CPU performance level %d asked, but XR_EXT_performance_settings is unavailable", level);
        return;
    }
    // The Quest runtime ignores a level equal to the last one this process asked for (and answers XR_SUCCESS), also when
    // that was in an earlier session whose level ended with it. So a new session asks for another level first.
    static std::atomic<int32_t> processLevel{-1};
    if (perfLevelNew_ && processLevel == level) {
        const XrPerfSettingsLevelEXT other = level == XR_PERF_SETTINGS_LEVEL_SUSTAINED_LOW_EXT
                                                     ? XR_PERF_SETTINGS_LEVEL_SUSTAINED_HIGH_EXT
                                                     : XR_PERF_SETTINGS_LEVEL_SUSTAINED_LOW_EXT;
        const XrResult first = setPerfLevel_(session_, XR_PERF_SETTINGS_DOMAIN_CPU_EXT, other);
        XR_LOGI("new session, CPU level %d first: %s", other, ResultName(first));
    }
    const XrResult r = setPerfLevel_(session_, XR_PERF_SETTINGS_DOMAIN_CPU_EXT,
                                     static_cast<XrPerfSettingsLevelEXT>(level));
    if (XR_SUCCEEDED(r)) {
        processLevel = level;
        perfLevelNew_ = false;
    }
    XR_LOGI("xrPerfSettingsSetPerformanceLevelEXT(CPU, %d): %s", level, ResultName(r));
}

void XrSessionRunner::SetExternalTextureColor(int32_t id, const float color[kColorParamCount]) {
    auto it = textures_.find(id);
    if (it == textures_.end()) return;
    if (std::memcmp(it->second.color, color, sizeof(it->second.color)) == 0) return;
    std::memcpy(it->second.color, color, sizeof(it->second.color));
    it->second.colorGeneration++;
}

void XrSessionRunner::SetExternalTextureDepth(int32_t id, int32_t width, int32_t height,
                                              std::vector<uint8_t> nearness) {
    Post([this, id, width, height, data = std::move(nearness)]() {
        auto it = textures_.find(id);
        if (it == textures_.end()) return;
        ExternalTexture& texture = it->second;
        const bool remove = width <= 0 || height <= 0 || data.size() < static_cast<size_t>(width) * height;
        if (remove) {
            if (texture.depthName != 0) {
                glDeleteTextures(1, &texture.depthName);
                Resources().glTextures--;
                texture.depthName = 0;
                texture.depthWidth = texture.depthHeight = 0;
                texture.depthGeneration++;
            }
            return;
        }
        if (texture.depthName == 0) {
            glGenTextures(1, &texture.depthName);
            Resources().glTextures++;
        }
        glBindTexture(GL_TEXTURE_2D, texture.depthName);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        if (texture.depthWidth == width && texture.depthHeight == height) {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RED, GL_UNSIGNED_BYTE, data.data());
        } else {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, width, height, 0, GL_RED, GL_UNSIGNED_BYTE, data.data());
            texture.depthWidth = width;
            texture.depthHeight = height;
        }
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glBindTexture(GL_TEXTURE_2D, 0);
        texture.depthGeneration++;
    });
}

bool XrSessionRunner::SelectSwapchainFormat() {
    uint32_t formatCount = 0;
    XR_CHECK(xrEnumerateSwapchainFormats(session_, 0, &formatCount, nullptr));
    std::vector<int64_t> formats(formatCount);
    XR_CHECK(xrEnumerateSwapchainFormats(session_, formatCount, &formatCount, formats.data()));
    swapchainFormat_ = formats.empty() ? 0 : formats[0];
    for (int64_t preferred : {kFormatSrgba8, kFormatRgba8}) {
        bool found = false;
        for (int64_t f : formats) found |= f == preferred;
        if (found) {
            swapchainFormat_ = preferred;
            break;
        }
    }
    if (swapchainFormat_ == 0) {
        lastResult_ = XR_ERROR_SWAPCHAIN_FORMAT_UNSUPPORTED;
        XR_LOGE("runtime offers no swapchain formats");
        return false;
    }
    XR_LOGI("%u swapchain formats, using 0x%llx", formatCount, static_cast<unsigned long long>(swapchainFormat_));
    return true;
}

bool XrSessionRunner::CreateEyeSwapchain(EyeSwapchain& eye, uint32_t width, uint32_t height, uint32_t arraySize) {
    XrSwapchainCreateInfo info{XR_TYPE_SWAPCHAIN_CREATE_INFO};
    info.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
    info.format = swapchainFormat_;
    info.sampleCount = 1;
    info.width = width;
    info.height = height;
    info.faceCount = 1;
    info.arraySize = arraySize;
    info.mipCount = 1;
    // Foveatable eye buffers (the level is applied later with xrUpdateSwapchainFB; none by default). GLES: no flags.
    XrSwapchainCreateInfoFoveationFB foveationInfo{XR_TYPE_SWAPCHAIN_CREATE_INFO_FOVEATION_FB};
    if (foveation_.available()) info.next = &foveationInfo;
    XrResult r = xrCreateSwapchain(session_, &info, &eye.handle);
    if (XR_FAILED(r)) {
        XR_LOGE("eye swapchain %ux%u (array %u) failed: %s", width, height, arraySize, ResultName(r));
        eye.handle = XR_NULL_HANDLE;
        lastResult_ = r;
        return false;
    }
    Resources().xrSwapchains++;
    eye.width = static_cast<int32_t>(width);
    eye.height = static_cast<int32_t>(height);
    eye.arraySize = arraySize;
    uint32_t imageCount = 0;
    r = xrEnumerateSwapchainImages(eye.handle, 0, &imageCount, nullptr);
    if (XR_SUCCEEDED(r)) {
        eye.images.assign(imageCount, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
        r = xrEnumerateSwapchainImages(eye.handle, imageCount, &imageCount,
                                       reinterpret_cast<XrSwapchainImageBaseHeader*>(eye.images.data()));
    }
    if (XR_FAILED(r)) {
        XR_LOGE("xrEnumerateSwapchainImages (eye) failed: %s", ResultName(r));
        xrDestroySwapchain(eye.handle);
        Resources().xrSwapchains--;
        eye.handle = XR_NULL_HANDLE;
        eye.images.clear();
        lastResult_ = r;
        return false;
    }
    // P2.1a: one framebuffer per image, attached now (before any foveation profile and the first frame) and kept
    // attached until the swapchain is destroyed, as in Meta's OpenXR GLES samples.
    if (arraySize > 1 && framebufferTextureMultiview_ == nullptr) {
        XR_LOGE("eye swapchain array %u without glFramebufferTextureMultiviewOVR", arraySize);
        DestroyEyeSwapchain(eye);
        return false;
    }
    eye.framebuffers.assign(imageCount, 0);
    glGenFramebuffers(static_cast<GLsizei>(imageCount), eye.framebuffers.data());
    Resources().glFramebuffers += static_cast<int32_t>(imageCount);
    for (uint32_t i = 0; i < imageCount; ++i) {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, eye.framebuffers[i]);
        if (arraySize > 1) {
            framebufferTextureMultiview_(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, eye.images[i].image, 0, 0,
                                         static_cast<GLsizei>(arraySize));
        } else {
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, eye.images[i].image, 0);
        }
    }
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
    XR_LOGI("eye swapchain %dx%d, array %u, %u images%s", eye.width, eye.height, arraySize, imageCount,
            foveation_.available() ? ", foveatable" : "");
    return true;
}

bool XrSessionRunner::CreateEyeSwapchains() {
    DestroyEyeSwapchains();
    const uint32_t viewCount = static_cast<uint32_t>(configViews_.size());
    bool sameSize = viewCount == 2;
    for (uint32_t i = 1; i < viewCount; ++i) {
        sameSize &= configViews_[i].recommendedImageRectWidth == configViews_[0].recommendedImageRectWidth &&
                    configViews_[i].recommendedImageRectHeight == configViews_[0].recommendedImageRectHeight;
    }
    if (multiviewRequested_ && multiviewSupported_ && sameSize) {
        EyeSwapchain eye;
        if (CreateEyeSwapchain(eye, configViews_[0].recommendedImageRectWidth,
                               configViews_[0].recommendedImageRectHeight, viewCount)) {
            eyes_.push_back(std::move(eye));
            multiviewActive_ = true;
            if (!MultiviewFramebufferComplete()) {
                // Some drivers accept the 2-layer swapchain but cannot attach it as a multiview target: stay on
                // per-eye swapchains for the rest of the session (ReconcileMultiview then keeps it that way).
                XR_LOGE("multiview framebuffer incomplete; disabling multiview, one swapchain per eye");
                multiviewSupported_ = false;
                features_ &= ~64;
                DestroyEyeSwapchains();
            }
        } else {
            XR_LOGW("multiview swapchain unavailable; falling back to one swapchain per eye");
        }
    }
    if (!multiviewActive_) {
        for (uint32_t i = 0; i < viewCount; ++i) {
            EyeSwapchain eye;
            if (!CreateEyeSwapchain(eye, configViews_[i].recommendedImageRectWidth,
                                    configViews_[i].recommendedImageRectHeight, 1)) {
                DestroyEyeSwapchains();
                return false;
            }
            eyes_.push_back(std::move(eye));
        }
    }
    views_.assign(viewCount, {XR_TYPE_VIEW});
    projectionViews_.assign(viewCount, {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW});
    ++eyeGeneration_;
    XR_LOGI("eye buffers: %s (%zu swapchain(s))", multiviewActive_ ? "multiview" : "per eye", eyes_.size());
    ApplyFoveation();
    PublishRenderInfo();
    return true;
}

// Checks the (just created) 2-layer eye swapchain's per-image multiview framebuffers (attached in CreateEyeSwapchain)
// with glCheckFramebufferStatus. Runs after every multiview swapchain creation (initial, recreation after session
// loss, ReconcileMultiview); no image is acquired.
bool XrSessionRunner::MultiviewFramebufferComplete() {
    if (eyes_.empty() || eyes_[0].framebuffers.empty()) return false;
    bool complete = true;
    for (GLuint framebuffer : eyes_[0].framebuffers) {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
        const GLenum status = glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE) {
            XR_LOGE("multiview framebuffer status 0x%x", status);
            complete = false;
            break;
        }
    }
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
    return complete;
}

void XrSessionRunner::DestroyEyeSwapchain(EyeSwapchain& eye) {
    // Framebuffers first: they still reference the swapchain's textures.
    if (!eye.framebuffers.empty()) {
        glDeleteFramebuffers(static_cast<GLsizei>(eye.framebuffers.size()), eye.framebuffers.data());
        Resources().glFramebuffers -= static_cast<int32_t>(eye.framebuffers.size());
        eye.framebuffers.clear();
    }
    if (eye.handle != XR_NULL_HANDLE) {
        xrDestroySwapchain(eye.handle);
        Resources().xrSwapchains--;
        eye.handle = XR_NULL_HANDLE;
    }
    eye.images.clear();
}

void XrSessionRunner::DestroyEyeSwapchains() {
    for (auto& eye : eyes_) DestroyEyeSwapchain(eye);
    eyes_.clear();
    multiviewActive_ = false;
}

uint32_t XrSessionRunner::EyeViewCount() const {
    if (eyes_.empty()) return 0;
    return multiviewActive_ ? eyes_[0].arraySize : static_cast<uint32_t>(eyes_.size());
}

void XrSessionRunner::SetMultiview(bool enabled) {
    multiviewRequested_ = enabled;
    Post([this]() { ReconcileMultiview(); });
}

void XrSessionRunner::ReconcileMultiview() {
    if (session_ == XR_NULL_HANDLE) return;
    const bool want = multiviewRequested_ && multiviewSupported_;
    if (want == multiviewActive_) return;
    XR_LOGI("switching eye buffers to %s", want ? "multiview" : "per eye");
    if (!CreateEyeSwapchains()) {
        endReason_ = "eye swapchain recreation failed";
        exitLoop_ = true;
    }
}

void XrSessionRunner::SetFoveation(int32_t level, bool dynamic, float verticalOffsetDeg) {
    foveationLevel_ = std::clamp(level, 0, 3);
    foveationDynamic_ = dynamic;
    foveationOffsetDeg_ = verticalOffsetDeg;
    Post([this]() { ApplyFoveation(); });
}

void XrSessionRunner::ApplyFoveation() {
    if (session_ == XR_NULL_HANDLE || eyes_.empty()) return;
    const int32_t level = foveationLevel_.load();
    const bool dynamic = foveationDynamic_.load();
    const bool fresh = foveationGeneration_ != eyeGeneration_;
    // P2.1a: profiles only go to swapchains that have not been rendered yet (see DecideFoveationUpdate).
    switch (DecideFoveationUpdate(fresh, foveation_.available(), level, dynamic, appliedFoveationLevel_,
                                  appliedFoveationDynamic_)) {
        case FoveationUpdate::kNone:
            return;
        case FoveationUpdate::kRecordNone:
            foveationGeneration_ = eyeGeneration_;
            appliedFoveationLevel_ = 0;
            appliedFoveationDynamic_ = dynamic;
            return;
        case FoveationUpdate::kRecreate:
            // CreateEyeSwapchains bumps eyeGeneration_ and calls back here, where the fresh swapchains get kApply.
            XR_LOGI("foveation level %d -> %d: recreating the eye swapchains", appliedFoveationLevel_, level);
            if (!CreateEyeSwapchains()) {
                endReason_ = "eye swapchain recreation failed";
                exitLoop_ = true;
            }
            return;
        case FoveationUpdate::kApply:
            break;
    }
    XrResult r = XR_ERROR_EXTENSION_NOT_PRESENT;
    if (foveation_.available()) {
        std::vector<XrSwapchain> handles;
        for (const auto& eye : eyes_) handles.push_back(eye.handle);
        r = foveation_.Apply(session_, handles, level, foveationOffsetDeg_.load(), dynamic);
    } else {
        XR_LOGI("foveation level %d requested but XR_FB_foveation is unavailable", level);
    }
    foveationGeneration_ = eyeGeneration_;
    appliedFoveationLevel_ = XR_SUCCEEDED(r) ? level : 0;
    appliedFoveationDynamic_ = dynamic;
    {
        std::lock_guard<std::mutex> lock(infoMutex_);
        info_.foveationLevel = appliedFoveationLevel_;
        info_.foveationResult = static_cast<int32_t>(r);
    }
    if (callbacks_ != nullptr) callbacks_->OnFoveationApplied(level, r);
}

void XrSessionRunner::PublishRenderInfo() {
    std::lock_guard<std::mutex> lock(infoMutex_);
    info_.multiviewActive = multiviewActive_;
    info_.eyeWidth = eyes_.empty() ? 0 : eyes_[0].width;
    info_.eyeHeight = eyes_.empty() ? 0 : eyes_[0].height;
    info_.eyeSwapchains = static_cast<int32_t>(eyes_.size());
    info_.foveationLevel = appliedFoveationLevel_;
    info_.recoveries = recoveries_;
}

RenderInfo XrSessionRunner::GetRenderInfo() const {
    std::lock_guard<std::mutex> lock(infoMutex_);
    return info_;
}

void XrSessionRunner::Post(std::function<void()> command) {
    std::lock_guard<std::mutex> lock(commandMutex_);
    commands_.push_back(std::move(command));
}

void XrSessionRunner::RunCommands() {
    std::vector<std::function<void()>> pending;
    {
        std::lock_guard<std::mutex> lock(commandMutex_);
        pending.swap(commands_);
    }
    for (auto& command : pending) command();
}

void XrSessionRunner::CreateExternalTexture(int32_t id) {
    Post([this, id]() {
        ExternalTexture& texture = textures_[id];
        if (texture.name == 0) {
            texture.id = id;
            glGenTextures(1, &texture.name);
            Resources().glTextures++;
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture.name);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
            XR_LOGI("external texture %d created (GL name %u)", id, texture.name);
        }
        if (callbacks_ != nullptr) callbacks_->OnExternalTextureCreated(id, texture.name);
    });
}

void XrSessionRunner::SetExternalTextureFrame(int32_t id, const float transform[16], int64_t timestampNs,
                                              int32_t eye) {
    auto it = textures_.find(id);
    if (it == textures_.end()) return;
    if (eye == kEyeHeld) {  // HF12: acquired, not shown yet (the frame-sequential layers keep their images)
        it->second.eye = kEyeHeld;
        return;
    }
    std::memcpy(it->second.transform, transform, sizeof(it->second.transform));
    it->second.timestampNs = timestampNs;
    it->second.hasFrame = true;
    it->second.frameCounter++;
    it->second.eye = (eye == 0 || eye == 1) ? eye : -1;
    if (it->second.eye >= 0) {
        it->second.eyeFrame[it->second.eye]++;
    } else {
        it->second.eyeFrame[0]++;
        it->second.eyeFrame[1]++;
    }
}

void XrSessionRunner::FlushExternalTextureEye(int32_t id) {
    if (GetRenderPath() != RenderPath::kCompositorLayers || !layers_.ready() || !sessionRunning_) return;
    const XrResult r = layers_.FlushEye(scene_.Snapshot(/*includeHidden=*/false), textures_, id);
    if (XR_FAILED(r)) XR_LOGW("frame-sequential eye flush failed: %s", ResultName(r));
}

void XrSessionRunner::DeleteExternalTexture(int32_t id) {
    auto it = textures_.find(id);
    if (it == textures_.end()) return;
    if (it->second.name != 0) {
        glDeleteTextures(1, &it->second.name);
        Resources().glTextures--;
    }
    if (it->second.depthName != 0) {  // P3.5
        glDeleteTextures(1, &it->second.depthName);
        Resources().glTextures--;
    }
    textures_.erase(it);
    XR_LOGI("external texture %d deleted", id);
}

void XrSessionRunner::RequestRefreshRate(float hz) {
    Post([this, hz]() {
        desiredRefreshHz_ = hz;
        XrResult r = XR_ERROR_EXTENSION_NOT_PRESENT;
        if (requestRefreshRate_ != nullptr && session_ != XR_NULL_HANDLE) r = requestRefreshRate_(session_, hz);
        XR_LOGI("xrRequestDisplayRefreshRateFB(%.1f): %s", hz, ResultName(r));
        if (getRefreshRate_ != nullptr && XR_SUCCEEDED(r)) {
            float current = 0.0f;
            if (XR_SUCCEEDED(getRefreshRate_(session_, &current))) {
                std::lock_guard<std::mutex> lock(ratesMutex_);
                if (!refreshRates_.empty()) refreshRates_[0] = current;
            }
        }
        if (callbacks_ != nullptr) callbacks_->OnRefreshRateRequested(hz, r);
    });
}

std::vector<float> XrSessionRunner::RefreshRates() const {
    std::lock_guard<std::mutex> lock(ratesMutex_);
    return refreshRates_;
}

void XrSessionRunner::SetPassthrough(bool enable) {
    Post([this, enable]() {
        passthroughDesired_ = enable;
        XrResult r = passthrough_.SetEnabled(session_, enable);
        if (callbacks_ != nullptr) callbacks_->OnPassthroughChanged(enable, passthrough_.enabled(), r);
    });
}

void XrSessionRunner::SetScene(const std::string& name) {
    Post([this, name]() { environment_.SetScene(name); });
}

void XrSessionRunner::SetSceneQuality(const XrEnvironment::Quality& quality) {
    Post([this, quality]() { environment_.SetQuality(quality); });
}

void XrSessionRunner::BindEnvironment() {
    if (configViews_.empty()) return;
    environment_.Bind(session_, swapchainFormat_, configViews_[0].recommendedImageRectWidth,
                      configViews_[0].recommendedImageRectHeight, &foveation_,
                      multiviewSupported_ ? framebufferTextureMultiview_ : nullptr);
}

int64_t XrSessionRunner::ToMonotonicNs(XrTime time) {
    if (convertTimeToTimespec_ != nullptr) {
        timespec ts{};
        if (XR_SUCCEEDED(convertTimeToTimespec_(instance_, time, &ts))) {
            return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
        }
    }
    return time;
}

void XrSessionRunner::ReportInteractionProfiles() {
    const std::string left = input_.CurrentProfile(instance_, session_, 0);
    const std::string right = input_.CurrentProfile(instance_, session_, 1);
    XR_LOGI("interaction profiles: left=%s right=%s", left.empty() ? "-" : left.c_str(),
            right.empty() ? "-" : right.c_str());
    if (callbacks_ != nullptr) callbacks_->OnInteractionProfileChanged(left, right);
}

void XrSessionRunner::PollEvents() {
    XrEventDataBuffer event{XR_TYPE_EVENT_DATA_BUFFER};
    while (xrPollEvent(instance_, &event) == XR_SUCCESS) {
        switch (event.type) {
            case XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING:
                // The runtime is going away (update / crash). Instance recreation is left to the next activity start.
                XR_LOGW("instance loss pending");
                endReason_ = "instance loss pending";
                exitLoop_ = true;
                return;
            case XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED: {
                const auto& changed = *reinterpret_cast<const XrEventDataSessionStateChanged*>(&event);
                if (changed.session == session_) HandleStateChange(changed.state);
                if (exitLoop_ || recreatePending_) return;  // stale events of a lost session are not handled
                break;
            }
            case XR_TYPE_EVENT_DATA_EVENTS_LOST:
                XR_LOGW("%u events lost", reinterpret_cast<const XrEventDataEventsLost*>(&event)->lostEventCount);
                break;
            case XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING: {
                const auto& changed = *reinterpret_cast<const XrEventDataReferenceSpaceChangePending*>(&event);
                if (changed.session != session_) break;
                XR_LOGI("reference space %d change pending (recenter), effective at %lld, pose valid %d",
                        changed.referenceSpaceType, static_cast<long long>(changed.changeTime),
                        changed.poseValid);
                if (callbacks_ != nullptr) {
                    callbacks_->OnReferenceSpaceChange(changed.referenceSpaceType, changed.changeTime,
                                                       changed.poseValid == XR_TRUE);
                }
                break;
            }
            case XR_TYPE_EVENT_DATA_DISPLAY_REFRESH_RATE_CHANGED_FB: {
                const auto& changed = *reinterpret_cast<const XrEventDataDisplayRefreshRateChangedFB*>(&event);
                XR_LOGI("display refresh rate changed %.1f -> %.1f Hz", changed.fromDisplayRefreshRate,
                        changed.toDisplayRefreshRate);
                {
                    std::lock_guard<std::mutex> lock(ratesMutex_);
                    if (!refreshRates_.empty()) refreshRates_[0] = changed.toDisplayRefreshRate;
                }
                if (callbacks_ != nullptr) {
                    callbacks_->OnRefreshRateChanged(changed.fromDisplayRefreshRate, changed.toDisplayRefreshRate);
                }
                break;
            }
            case XR_TYPE_EVENT_DATA_INTERACTION_PROFILE_CHANGED:
                ReportInteractionProfiles();
                break;
            case XR_TYPE_EVENT_DATA_PASSTHROUGH_STATE_CHANGED_FB: {
                const auto& changed = *reinterpret_cast<const XrEventDataPassthroughStateChangedFB*>(&event);
                HandlePassthroughState(changed.flags);
                break;
            }
            case XR_TYPE_EVENT_DATA_PERF_SETTINGS_EXT: {
                // The runtime's warning that a domain is throttling or recovering (0 normal, 25 warning, 75 impaired).
                const auto& changed = *reinterpret_cast<const XrEventDataPerfSettingsEXT*>(&event);
                XR_LOGI("performance notification: domain %d, sub-domain %d, level %d -> %d", changed.domain,
                        changed.subDomain, changed.fromLevel, changed.toLevel);
                break;
            }
            case XR_TYPE_EVENT_DATA_USER_PRESENCE_CHANGED_EXT: {
                const auto& changed = *reinterpret_cast<const XrEventDataUserPresenceChangedEXT*>(&event);
                if (changed.session != session_) break;
                XR_LOGI("user presence: %s", changed.isUserPresent ? "present" : "absent");
                if (callbacks_ != nullptr) callbacks_->OnUserPresenceChanged(changed.isUserPresent == XR_TRUE);
                break;
            }
            default:
                XR_LOGV("event type %d ignored", event.type);
                break;
        }
        event = {XR_TYPE_EVENT_DATA_BUFFER};
    }
}

void XrSessionRunner::HandlePassthroughState(XrPassthroughStateChangedFlagsFB flags) {
    XR_LOGI("passthrough state flags 0x%llx", static_cast<unsigned long long>(flags));
    if ((flags & XR_PASSTHROUGH_STATE_CHANGED_NON_RECOVERABLE_ERROR_BIT_FB) != 0) {
        // Passthrough is gone for this session: fall back to black and tell Kotlin (environment becomes BLACK).
        passthrough_.Destroy();
        if (callbacks_ != nullptr) callbacks_->OnPassthroughChanged(passthroughDesired_, false, XR_ERROR_RUNTIME_FAILURE);
        passthroughDesired_ = false;
    } else if ((flags & XR_PASSTHROUGH_STATE_CHANGED_REINIT_REQUIRED_BIT_FB) != 0 && passthroughDesired_) {
        passthrough_.Destroy();
        const XrResult r = passthrough_.SetEnabled(session_, true);
        XR_LOGI("passthrough re-initialized: %s", ResultName(r));
        if (callbacks_ != nullptr) callbacks_->OnPassthroughChanged(true, passthrough_.enabled(), r);
    }
    // RECOVERABLE_ERROR / RESTORED_ERROR: the runtime handles it (the passthrough layer shows black meanwhile).
}

void XrSessionRunner::HandleStateChange(XrSessionState state) {
    XR_LOGI("session state %s -> %s", SessionStateName(state_), SessionStateName(state));
    state_ = state;
    lastStateChange_ = std::chrono::steady_clock::now();
    const bool canRecreate = recoveries_ < kMaxRecoveries;
    int32_t actions = callbacks_ != nullptr ? callbacks_->OnStateChanged(state, exitRequested_, canRecreate) : -1;
    if (actions < 0) actions = DefaultLifecycleActions(state, exitRequested_, canRecreate);

    if ((actions & kActionBeginSession) != 0 && !sessionRunning_) {
        XrSessionBeginInfo beginInfo{XR_TYPE_SESSION_BEGIN_INFO};
        beginInfo.primaryViewConfigurationType = kViewConfig;
        XrResult r = xrBeginSession(session_, &beginInfo);
        if (XR_FAILED(r)) {
            XR_LOGE("xrBeginSession failed: %s", ResultName(r));
            lastResult_ = r;
            endReason_ = "xrBeginSession failed";
            exitLoop_ = true;
            return;
        }
        sessionRunning_ = true;
        XR_LOGI("session begun");
        // OH5 (notes:D119): after a pause the last look may be away from the screen: until the head is found again,
        // face the screen instead. Nothing changes if it is found at once.
        headLossLogged_ = false;
        UnlockFromHead();
        seenViews_.clear();
        if (setPerfLevel_ != nullptr) ApplyCpuPerfLevel();  // also what was asked for while no session ran
        // An explicit refresh-rate request survives sleep/wake and recreation: re-apply it if the runtime reset it.
        if (desiredRefreshHz_ > 0.0f && requestRefreshRate_ != nullptr && getRefreshRate_ != nullptr) {
            float current = 0.0f;
            if (XR_SUCCEEDED(getRefreshRate_(session_, &current)) && std::fabs(current - desiredRefreshHz_) > 0.5f) {
                const XrResult rr = requestRefreshRate_(session_, desiredRefreshHz_);
                XR_LOGI("re-requesting %.1f Hz after begin (was %.1f): %s", desiredRefreshHz_, current, ResultName(rr));
            }
        }
    }
    if ((actions & kActionEndSession) != 0 && sessionRunning_) {
        XrResult r = xrEndSession(session_);
        sessionRunning_ = false;
        XR_LOGI("xrEndSession: %s", ResultName(r));
    }
    if ((actions & kActionRecreateSession) != 0) {
        sessionRunning_ = false;
        recreatePending_ = true;
    }
    if ((actions & kActionExitLoop) != 0) {
        switch (state) {
            case XR_SESSION_STATE_EXITING: endReason_ = "session exiting"; break;
            case XR_SESSION_STATE_LOSS_PENDING: endReason_ = "session loss pending"; break;
            default: endReason_ = "exit requested"; break;
        }
        exitLoop_ = true;
    }
}

void XrSessionRunner::DestroySessionObjects() {
    // Session-scoped objects: eye swapchains and their per-image framebuffers (P2.1a) are destroyed here;
    // other GL objects (renderers, external textures) stay.
    layers_.Rebind(XR_NULL_HANDLE, XR_NULL_HANDLE);
    environment_.Unbind();  // P7.1: the scene itself stays loaded
    DestroyEyeSwapchains();
    passthrough_.Destroy();
    input_.DestroySessionObjects();  // the action set is kept for the next session of this instance
    if (appSpace_ != XR_NULL_HANDLE) {
        xrDestroySpace(appSpace_);
        Resources().xrSpaces--;
    }
    appSpace_ = XR_NULL_HANDLE;
    headLossLogged_ = false;  // the session ends, the head was not found
    UnlockFromHead();
    seenViews_.clear();
    perfMetrics_->Detach();
    if (session_ != XR_NULL_HANDLE) {
        xrDestroySession(session_);
        Resources().xrSessions--;
    }
    session_ = XR_NULL_HANDLE;
    sessionRunning_ = false;
    state_ = XR_SESSION_STATE_UNKNOWN;
}

bool XrSessionRunner::RecreateSession() {
    ++recoveries_;
    XR_LOGW("recreating the session (attempt %d of %d)", recoveries_, kMaxRecoveries);
    DestroySessionObjects();
    // Same instance and EGL context; the system may be unavailable for a moment (GetSystem retries for a while).
    bool ok = GetSystem() && CreateSession() && CreateEyeSwapchains();
    if (ok) {
        layers_.Rebind(session_, appSpace_);
        BindEnvironment();
        if (passthroughDesired_) {
            const XrResult r = passthrough_.SetEnabled(session_, true);
            if (callbacks_ != nullptr) callbacks_->OnPassthroughChanged(true, passthrough_.enabled(), r);
        }
    }
    XR_LOGI("session recreation %s (%s)", ok ? "succeeded" : "failed", ResultName(ok ? XR_SUCCESS : lastResult_));
    PublishRenderInfo();
    if (callbacks_ != nullptr) callbacks_->OnSessionRecreated(recoveries_, ok ? XR_SUCCESS : lastResult_);
    return ok;
}

bool XrSessionRunner::FrameCallOk(XrResult result, const char* what) {
    if (XR_SUCCEEDED(result)) return true;
    XR_LOGE("%s failed: %s", what, ResultName(result));
    lastResult_ = result;
    if (result == XR_ERROR_SESSION_LOST && recoveries_ < kMaxRecoveries && !exitRequested_) {
        // Same as LOSS_PENDING: recreate at the top of the next loop instead of ending the session.
        sessionRunning_ = false;
        recreatePending_ = true;
    }
    return false;
}

bool XrSessionRunner::RenderFrame() {
    const int64_t waitStart = NowNs();
    XrFrameWaitInfo waitInfo{XR_TYPE_FRAME_WAIT_INFO};
    XrFrameState frameState{XR_TYPE_FRAME_STATE};
    if (!FrameCallOk(xrWaitFrame(session_, &waitInfo, &frameState), "xrWaitFrame")) return recreatePending_;
    const int64_t waitEnd = NowNs();

    FrameInfo info;
    info.frameIndex = frameCount_;
    info.predictedDisplayTime = frameState.predictedDisplayTime;
    info.predictedDisplayMonotonicNs = ToMonotonicNs(frameState.predictedDisplayTime);
    info.displayPeriodNs = frameState.predictedDisplayPeriod;
    info.shouldRender = frameState.shouldRender == XR_TRUE;
    info.focused = state_ == XR_SESSION_STATE_FOCUSED;
    if (info.focused) input_.Sync(session_, appSpace_, frameState.predictedDisplayTime, info.hands);
    info.headValid = headValid_;
    info.head = head_;
    info.eyeDistance = eyeDistance_;
    if (callbacks_ != nullptr) callbacks_->OnFrame(info);

    XrFrameBeginInfo beginInfo{XR_TYPE_FRAME_BEGIN_INFO};
    const XrResult beginResult = xrBeginFrame(session_, &beginInfo);
    if (!FrameCallOk(beginResult, "xrBeginFrame")) return recreatePending_;
    // XR_FRAME_DISCARDED: the previous frame was dropped (a wait/begin without end); counted in the frame flags.
    const bool discarded = beginResult == XR_FRAME_DISCARDED;

    frameLayers_.clear();
    bool sceneInFrame = false, glowInFrame = false;  // the optional layers: dropped if xrEndFrame rejects the frame
    const bool passthroughOn = passthrough_.enabled();
    if (passthroughOn) frameLayers_.push_back(passthrough_.Layer());

    // Render path for this frame. Leaving the layer path frees its swapchains.
    const bool layerPath = GetRenderPath() == RenderPath::kCompositorLayers && layers_.ready() && quads_.ready();
    if (!layerPath && layers_.layerCount() > 0) layers_.DestroyLayers();
    if (lastLoggedPath_ != (layerPath ? 0 : 1)) {
        lastLoggedPath_ = layerPath ? 0 : 1;
        XR_LOGI("render path: %s", layerPath ? "compositor layers" : "projection layer (P0.6)");
    }

    if (frameState.shouldRender) {
        XrViewLocateInfo locateInfo{XR_TYPE_VIEW_LOCATE_INFO};
        locateInfo.viewConfigurationType = kViewConfig;
        locateInfo.displayTime = frameState.predictedDisplayTime;
        locateInfo.space = appSpace_;
        XrViewState viewState{XR_TYPE_VIEW_STATE};
        uint32_t viewCount = 0;
        if (!FrameCallOk(xrLocateViews(session_, &locateInfo, &viewState, static_cast<uint32_t>(views_.size()),
                                       &viewCount, views_.data()),
                         "xrLocateViews")) {
            return recreatePending_;
        }
        if (hideHeadUntilNs_ != 0) {
            if (waitEnd < hideHeadUntilNs_) viewState.viewStateFlags = 0;
            else hideHeadUntilNs_ = 0;
        }
        const XrViewStateFlags headBits = XR_VIEW_STATE_ORIENTATION_VALID_BIT | XR_VIEW_STATE_POSITION_VALID_BIT;
        headValid_ = (viewState.viewStateFlags & headBits) == headBits && viewCount > 0;
        if (headValid_) {
            XrVector3f sum{0, 0, 0};
            for (uint32_t i = 0; i < viewCount; ++i) {
                sum.x += views_[i].pose.position.x;
                sum.y += views_[i].pose.position.y;
                sum.z += views_[i].pose.position.z;
            }
            const float n = static_cast<float>(viewCount);
            head_.position = {sum.x / n, sum.y / n, sum.z / n};
            head_.orientation = views_[0].pose.orientation;
            if (viewCount == 2) {
                const XrVector3f& l = views_[0].pose.position;
                const XrVector3f& r = views_[1].pose.position;
                eyeDistance_ = std::sqrt((r.x - l.x) * (r.x - l.x) + (r.y - l.y) * (r.y - l.y) + (r.z - l.z) * (r.z - l.z));
            }
        }
        if ((viewState.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT) != 0 && viewCount == EyeViewCount()) {
            UnlockFromHead();
            seenViews_ = views_;
            frameSpace_ = appSpace_;
        } else {
            viewCount = EyeViewCount();
            frameSpace_ = LockToHead(viewCount);
        }
        if (viewCount > 0 && viewCount <= views_.size()) {
            layers_.SetSpace(frameSpace_);
            if (layerPath) {
                // P7.1: the surroundings go below everything but passthrough.
                float screenLight[3] = {0, 0, 0};
                if (environment_.active()) layers_.MeanPictureColor(screenLight);  // P7.2; keeps black while unknown
                XrResult sceneResult = XR_SUCCESS;
                const XrCompositionLayerBaseHeader* sceneLayer =
                        environment_.Render(frameSpace_, views_, frameState.predictedDisplayTime, screenLight, &sceneResult);
                if (!FrameCallOk(sceneResult, "environment")) return recreatePending_;
                sceneInFrame = sceneLayer != nullptr;
                if (sceneInFrame) frameLayers_.push_back(sceneLayer);
                // passthrough -> scene -> quad layers (zOrder) -> top projection layer (cursor / laser) if needed.
                const std::vector<QuadDesc> quads = scene_.Snapshot(/*includeHidden=*/true);
                projectionQuads_.clear();
                const size_t before = frameLayers_.size();
                // Keep one slot for the projection layer.
                const uint32_t reserved = static_cast<uint32_t>(before) + 1;
                const uint32_t maxQuadLayers = maxLayerCount_ > reserved ? maxLayerCount_ - reserved : 0;
                XrResult r = layers_.Update(quads, textures_, views_[0], eyes_[0].width, maxQuadLayers, frameLayers_,
                                            projectionQuads_);
                if (!FrameCallOk(r, "layer update")) return recreatePending_;
                glowInFrame = layers_.glowSubmitted();
                const bool haveQuadLayers = frameLayers_.size() > before;
                // Without any other layer the projection layer is the (black) scene itself, as on the P0.6 path.
                const bool haveScene = sceneLayer != nullptr;
                if (!projectionQuads_.empty() || (!haveQuadLayers && !haveScene)) {
                    if (!RenderProjection(projectionQuads_, viewCount, passthroughOn || haveQuadLayers || haveScene)) {
                        return recreatePending_;
                    }
                    frameLayers_.push_back(reinterpret_cast<const XrCompositionLayerBaseHeader*>(&projectionLayer_));
                }
            } else {
                const bool ready = multiviewActive_ ? quadsMv_.ready() : quads_.ready();
                const std::vector<QuadDesc> quads = ready ? scene_.Snapshot() : std::vector<QuadDesc>();
                if (!RenderProjection(quads, viewCount, passthroughOn)) return recreatePending_;
                frameLayers_.push_back(reinterpret_cast<const XrCompositionLayerBaseHeader*>(&projectionLayer_));
            }
        }
    }
    const uint32_t layerCount = static_cast<uint32_t>(frameLayers_.size());

    XrFrameEndInfo endInfo{XR_TYPE_FRAME_END_INFO};
    endInfo.displayTime = frameState.predictedDisplayTime;
    endInfo.environmentBlendMode = blendMode_;
    endInfo.layerCount = layerCount;
    endInfo.layers = layerCount > 0 ? frameLayers_.data() : nullptr;
    const XrResult endResult = xrEndFrame(session_, &endInfo);
    if (XR_FAILED(endResult) && (sceneInFrame || glowInFrame) && endResult != XR_ERROR_SESSION_LOST &&
        endResult != XR_ERROR_INSTANCE_LOST) {
        // The frame is lost; the next one goes without them. A frame rejected without them ends the session below.
        XR_LOGE("xrEndFrame failed: %s: dropping%s%s", ResultName(endResult), sceneInFrame ? " the surroundings" : "",
                glowInFrame ? " the glow" : "");
        if (sceneInFrame) environment_.Reject(endResult);
        if (glowInFrame) layers_.FailGlow(endResult);
    } else if (!FrameCallOk(endResult, "xrEndFrame")) {
        return recreatePending_;
    }
    const int64_t frameEnd = NowNs();
    int64_t flags = 0;
    if (frameState.shouldRender) flags |= FrameSample::kFlagShouldRender;
    if (info.focused) flags |= FrameSample::kFlagFocused;
    if (discarded) flags |= FrameSample::kFlagDiscarded;
    if (multiviewActive_) flags |= FrameSample::kFlagMultiview;
    frameStats_.Push({frameState.predictedDisplayTime, frameState.predictedDisplayPeriod, frameEnd - waitEnd,
                      waitEnd - waitStart, static_cast<int64_t>(layerCount), flags});
    lastDisplayTime_ = frameState.predictedDisplayTime;

    if (frameCount_ == 0 || (frameCount_ % 600) == 0) {
        XR_LOGI("frame %llu (state %s, shouldRender %d, layers %u, %s)", static_cast<unsigned long long>(frameCount_),
                SessionStateName(state_), frameState.shouldRender, layerCount,
                multiviewActive_ ? "multiview" : "per-eye");
        if (layerPath) layers_.LogStats();
    }
    ++frameCount_;
    return true;
}

XrSpace XrSessionRunner::LockToHead(uint32_t viewCount) {
    const bool seen = seenViews_.size() == views_.size();
    if (!seen && lockedSinceNs_ == 0) lockedYaw_ = ScreenHeading();  // once per loss: it copies the quads
    if (seen) views_ = seenViews_;
    else DefaultViews(views_.data(), static_cast<int>(views_.size()), lockedYaw_);
    if (lockedSpace_ == XR_NULL_HANDLE && viewCount > 0) {
        XrReferenceSpaceCreateInfo info{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
        info.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
        info.poseInReferenceSpace =
                InversePose(HeadOf(views_.data(), static_cast<int>(viewCount), views_[0].pose));
        const XrResult r = xrCreateReferenceSpace(session_, &info, &lockedSpace_);
        if (XR_FAILED(r)) {
            lockedSpace_ = XR_NULL_HANDLE;
            if (lockedSinceNs_ == 0) XR_LOGE("xrCreateReferenceSpace(VIEW) failed: %s", ResultName(r));
        } else {
            Resources().xrSpaces++;
        }
        if (lockedSinceNs_ == 0) lockedSinceNs_ = NowNs();
    }
    // Short losses are common, and one can follow the other: only longer ones are worth a line.
    if (!headLossLogged_ && NowNs() - lockedSinceNs_ > kHeadLossLogNs) {
        headLossLogged_ = true;
        XR_LOGW("the head's direction is unknown (%s, %u so far): the screen stays in front of it",
                seen ? "lost" : "not found yet", ++headLosses_);
    }
    return lockedSpace_ != XR_NULL_HANDLE ? lockedSpace_ : appSpace_;
}

// Of the lowest quad shown: the film, else what is on the screen without it. VR video has its own heading.
float XrSessionRunner::ScreenHeading() const {
    for (const QuadDesc& quad : scene_.Snapshot()) {
        if (quad.content == QuadContent::kSolid) continue;  // pointer and laser go anywhere
        return quad.vr() ? quad.vrYaw : HeadingOf(quad.pose.position);
    }
    return 0.0f;
}

void XrSessionRunner::UnlockFromHead() {
    if (lockedSpace_ != XR_NULL_HANDLE) {
        xrDestroySpace(lockedSpace_);
        Resources().xrSpaces--;
        lockedSpace_ = XR_NULL_HANDLE;
    }
    if (headLossLogged_) {
        headLossLogged_ = false;
        XR_LOGI("the head's direction is known again after %.1f s",
                static_cast<double>(NowNs() - lockedSinceNs_) / 1e9);
    }
    lockedSinceNs_ = 0;
}

bool XrSessionRunner::RenderProjection(const std::vector<QuadDesc>& quads, uint32_t viewCount, bool transparent) {
    if (multiviewActive_) {
        if (!RenderEyesMultiview(quads, viewCount, transparent)) return false;
    } else {
        for (uint32_t i = 0; i < viewCount; ++i) {
            if (!RenderEye(eyes_[i], static_cast<int>(i), views_[i], quads, transparent)) return false;
        }
    }
    for (uint32_t i = 0; i < viewCount; ++i) {
        const EyeSwapchain& eye = multiviewActive_ ? eyes_[0] : eyes_[i];
        XrCompositionLayerProjectionView& pv = projectionViews_[i];
        pv = {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW};
        pv.pose = views_[i].pose;
        pv.fov = views_[i].fov;
        pv.subImage.swapchain = eye.handle;
        pv.subImage.imageRect.offset = {0, 0};
        pv.subImage.imageRect.extent = {eye.width, eye.height};
        pv.subImage.imageArrayIndex = multiviewActive_ ? i : 0;
    }
    projectionLayer_ = {XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    projectionLayer_.space = frameSpace_;
    projectionLayer_.viewCount = viewCount;
    projectionLayer_.views = projectionViews_.data();
    // Over passthrough or over quad layers the cleared (alpha 0) areas must let the layers below show through.
    if (transparent) {
        projectionLayer_.layerFlags =
                XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT | XR_COMPOSITION_LAYER_UNPREMULTIPLIED_ALPHA_BIT;
    }
    return true;
}

bool XrSessionRunner::RenderEyesMultiview(const std::vector<QuadDesc>& quads, uint32_t viewCount,
                                          bool transparentClear) {
    EyeSwapchain& eye = eyes_[0];
    uint32_t imageIndex = 0;
    XrSwapchainImageAcquireInfo acquireInfo{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
    if (!FrameCallOk(xrAcquireSwapchainImage(eye.handle, &acquireInfo, &imageIndex), "xrAcquireSwapchainImage")) {
        return false;
    }
    XrSwapchainImageWaitInfo waitInfo{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
    waitInfo.timeout = XR_INFINITE_DURATION;
    if (!FrameCallOk(xrWaitSwapchainImage(eye.handle, &waitInfo), "xrWaitSwapchainImage")) return false;

    // Both array layers (one per eye) at once through the image's own framebuffer; gl_ViewID_OVR selects the layer.
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, eye.framebuffers[imageIndex]);
    glViewport(0, 0, eye.width, eye.height);
    glClearColor(0.0f, 0.0f, 0.0f, transparentClear ? 0.0f : 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    if (!quads.empty()) {
        const Mat4 viewProjection[2] = {
                ProjectionFromFov(views_[0].fov, kNearZ, kFarZ) * ViewMatrix(views_[0].pose),
                ProjectionFromFov(views_[1].fov, kNearZ, kFarZ) * ViewMatrix(views_[1].pose),
        };
        for (const QuadDesc& quad : quads) {
            const ExternalTexture* texture = nullptr;
            if (quad.content == QuadContent::kExternalTexture) {
                auto it = textures_.find(quad.textureId);
                if (it != textures_.end()) texture = &it->second;
            }
            quadsMv_.DrawMultiview(viewProjection, quad, texture);
        }
    }
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);

    XrSwapchainImageReleaseInfo releaseInfo{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
    return FrameCallOk(xrReleaseSwapchainImage(eye.handle, &releaseInfo), "xrReleaseSwapchainImage");
}

bool XrSessionRunner::RenderEye(EyeSwapchain& eye, int eyeIndex, const XrView& view,
                                const std::vector<QuadDesc>& quads, bool transparentClear) {
    uint32_t imageIndex = 0;
    XrSwapchainImageAcquireInfo acquireInfo{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
    if (!FrameCallOk(xrAcquireSwapchainImage(eye.handle, &acquireInfo, &imageIndex), "xrAcquireSwapchainImage")) {
        return false;
    }
    XrSwapchainImageWaitInfo waitInfo{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
    waitInfo.timeout = XR_INFINITE_DURATION;
    if (!FrameCallOk(xrWaitSwapchainImage(eye.handle, &waitInfo), "xrWaitSwapchainImage")) return false;

    glBindFramebuffer(GL_FRAMEBUFFER, eye.framebuffers[imageIndex]);
    if (frameCount_ == 0) {
        GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE) XR_LOGE("framebuffer incomplete: 0x%x", status);
    }
    glViewport(0, 0, eye.width, eye.height);
    glClearColor(0.0f, 0.0f, 0.0f, transparentClear ? 0.0f : 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    if (!quads.empty()) {
        const Mat4 viewProjection = ProjectionFromFov(view.fov, kNearZ, kFarZ) * ViewMatrix(view.pose);
        for (const QuadDesc& quad : quads) {
            const ExternalTexture* texture = nullptr;
            if (quad.content == QuadContent::kExternalTexture) {
                auto it = textures_.find(quad.textureId);
                if (it != textures_.end()) texture = &it->second;
            }
            quads_.Draw(viewProjection, quad, texture, eyeIndex);
        }
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    XrSwapchainImageReleaseInfo releaseInfo{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
    return FrameCallOk(xrReleaseSwapchainImage(eye.handle, &releaseInfo), "xrReleaseSwapchainImage");
}

void XrSessionRunner::Teardown() {
    environment_.Destroy();  // P7.1: waits for a running load, which was told to stop
    layers_.Destroy();
    quads_.Destroy();
    quadsMv_.Destroy();
    for (auto& entry : textures_) {
        if (entry.second.name != 0) {
            glDeleteTextures(1, &entry.second.name);
            Resources().glTextures--;
        }
        if (entry.second.depthName != 0) {  // P3.5
            glDeleteTextures(1, &entry.second.depthName);
            Resources().glTextures--;
        }
    }
    textures_.clear();
    DestroySessionObjects();
    input_.Destroy();
    egl_.Destroy();
    if (instance_ != XR_NULL_HANDLE) {
        xrDestroyInstance(instance_);
        Resources().xrInstances--;
    }
    instance_ = XR_NULL_HANDLE;
    if (instanceSlotHeld_) {
        std::lock_guard<std::mutex> lock(gInstanceMutex);
        --gLiveInstances;
        instanceSlotHeld_ = false;
        gInstanceCv.notify_all();
    }
    XR_LOGI("teardown complete");
}

}  // namespace nuvioxr

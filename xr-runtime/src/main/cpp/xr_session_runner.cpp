#include "xr_session_runner.h"

#include <sys/prctl.h>

#include <chrono>
#include <cstring>
#include <mutex>

#include <openxr/openxr_reflection.h>

namespace nuvioxr {

namespace {

constexpr XrViewConfigurationType kViewConfig = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
// Bounded shutdown: after RequestExit the runtime normally walks STOPPING -> IDLE -> EXITING quickly. If it does
// not (e.g. the session never became READY), the loop gives up after this long and tears down anyway.
constexpr auto kExitTimeout = std::chrono::seconds(3);
// The runtime can report XR_ERROR_FORM_FACTOR_UNAVAILABLE briefly (headset not ready); retry for a while.
constexpr auto kGetSystemTimeout = std::chrono::seconds(5);
// GL internal formats (GLES3 headers have both, named here for clarity).
constexpr int64_t kFormatSrgba8 = GL_SRGB8_ALPHA8;
constexpr int64_t kFormatRgba8 = GL_RGBA8;

std::mutex gLoaderMutex;
bool gLoaderInitialized = false;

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
    RequestExit();
    Join();
}

bool XrSessionRunner::Start() {
    if (thread_.joinable()) return false;
    exitRequested_ = false;
    threadRunning_ = true;
    thread_ = std::thread(&XrSessionRunner::ThreadMain, this);
    return true;
}

void XrSessionRunner::RequestExit() { exitRequested_ = true; }

void XrSessionRunner::Join() {
    if (thread_.joinable()) thread_.join();
}

void XrSessionRunner::ThreadMain() {
    prctl(PR_SET_NAME, "NuvioXR-render", 0, 0, 0);
    JNIEnv* env = nullptr;
    JavaVMAttachArgs attachArgs{JNI_VERSION_1_6, "NuvioXR-render", nullptr};
    if (vm_->AttachCurrentThread(&env, &attachArgs) != JNI_OK) {
        XR_LOGE("AttachCurrentThread failed");
        threadRunning_ = false;
        return;
    }

    lastResult_ = InitializeLoader(vm_, appContext_);
    bool ok = XR_SUCCEEDED(lastResult_) && CreateInstance() && GetSystem() && egl_.Create() && CreateSession() &&
              CreateSwapchains();
    if (!ok) {
        endReason_ = "setup failed";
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

        if (!sessionRunning_) {
            // IDLE/EXITING etc.: nothing to render. Poll at a low rate.
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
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
    vm_->DetachCurrentThread();
    threadRunning_ = false;
}

bool XrSessionRunner::CreateInstance() {
    uint32_t extensionCount = 0;
    XR_CHECK(xrEnumerateInstanceExtensionProperties(nullptr, 0, &extensionCount, nullptr));
    std::vector<XrExtensionProperties> extensions(extensionCount, {XR_TYPE_EXTENSION_PROPERTIES});
    XR_CHECK(xrEnumerateInstanceExtensionProperties(nullptr, extensionCount, &extensionCount, extensions.data()));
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

    const char* enabledExtensions[] = {XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME,
                                       XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME};
    XrInstanceCreateInfoAndroidKHR androidInfo{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
    androidInfo.applicationVM = vm_;
    androidInfo.applicationActivity = activity_;

    XrInstanceCreateInfo createInfo{XR_TYPE_INSTANCE_CREATE_INFO};
    createInfo.next = &androidInfo;
    createInfo.enabledExtensionCount = 2;
    createInfo.enabledExtensionNames = enabledExtensions;
    strncpy(createInfo.applicationInfo.applicationName, "NuvioXR", XR_MAX_APPLICATION_NAME_SIZE - 1);
    createInfo.applicationInfo.applicationVersion = 1;
    strncpy(createInfo.applicationInfo.engineName, "NuvioXR", XR_MAX_ENGINE_NAME_SIZE - 1);
    createInfo.applicationInfo.engineVersion = 1;

    // Prefer OpenXR 1.1; fall back to 1.0 for runtimes that do not support it yet.
    createInfo.applicationInfo.apiVersion = XR_API_VERSION_1_1;
    XrResult result = xrCreateInstance(&createInfo, &instance_);
    if (result == XR_ERROR_API_VERSION_UNSUPPORTED) {
        XR_LOGW("OpenXR 1.1 unsupported by the runtime, retrying with 1.0");
        createInfo.applicationInfo.apiVersion = XR_API_VERSION_1_0;
        result = xrCreateInstance(&createInfo, &instance_);
    }
    XR_CHECK(result);

    XrInstanceProperties props{XR_TYPE_INSTANCE_PROPERTIES};
    XR_CHECK(xrGetInstanceProperties(instance_, &props));
    XR_LOGI("instance created: runtime \"%s\" %u.%u.%u, api %u.%u", props.runtimeName,
            XR_VERSION_MAJOR(props.runtimeVersion), XR_VERSION_MINOR(props.runtimeVersion),
            XR_VERSION_PATCH(props.runtimeVersion), XR_VERSION_MAJOR(createInfo.applicationInfo.apiVersion),
            XR_VERSION_MINOR(createInfo.applicationInfo.apiVersion));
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
    XR_CHECK(xrGetSystemProperties(instance_, systemId_, &props));
    XR_LOGI("HMD system \"%s\" (vendor 0x%x), max swapchain %ux%u, orientation/position tracking %d/%d",
            props.systemName, props.vendorId, props.graphicsProperties.maxSwapchainImageWidth,
            props.graphicsProperties.maxSwapchainImageHeight, props.trackingProperties.orientationTracking,
            props.trackingProperties.positionTracking);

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
    XR_LOGI("session created");

    // LOCAL space: origin at the head position when the session started (recentering moves it). P2.1 may switch to
    // LOCAL_FLOOR/STAGE for the screen rig.
    XrReferenceSpaceCreateInfo spaceInfo{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
    spaceInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
    spaceInfo.poseInReferenceSpace.orientation.w = 1.0f;
    XR_CHECK(xrCreateReferenceSpace(session_, &spaceInfo, &appSpace_));

    uint32_t blendCount = 0;
    XR_CHECK(xrEnumerateEnvironmentBlendModes(instance_, systemId_, kViewConfig, 0, &blendCount, nullptr));
    std::vector<XrEnvironmentBlendMode> blendModes(blendCount);
    XR_CHECK(xrEnumerateEnvironmentBlendModes(instance_, systemId_, kViewConfig, blendCount, &blendCount,
                                              blendModes.data()));
    bool hasOpaque = false;
    for (auto mode : blendModes) hasOpaque |= mode == XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    blendMode_ = hasOpaque || blendModes.empty() ? XR_ENVIRONMENT_BLEND_MODE_OPAQUE : blendModes[0];
    XR_LOGI("%u blend modes, using %d", blendCount, blendMode_);
    return true;
}

bool XrSessionRunner::CreateSwapchains() {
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

    eyes_.resize(configViews_.size());
    for (size_t i = 0; i < configViews_.size(); ++i) {
        EyeSwapchain& eye = eyes_[i];
        XrSwapchainCreateInfo info{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        info.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
        info.format = swapchainFormat_;
        info.sampleCount = 1;
        info.width = configViews_[i].recommendedImageRectWidth;
        info.height = configViews_[i].recommendedImageRectHeight;
        info.faceCount = 1;
        info.arraySize = 1;
        info.mipCount = 1;
        XR_CHECK(xrCreateSwapchain(session_, &info, &eye.handle));
        eye.width = static_cast<int32_t>(info.width);
        eye.height = static_cast<int32_t>(info.height);

        uint32_t imageCount = 0;
        XR_CHECK(xrEnumerateSwapchainImages(eye.handle, 0, &imageCount, nullptr));
        eye.images.assign(imageCount, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
        XR_CHECK(xrEnumerateSwapchainImages(eye.handle, imageCount, &imageCount,
                                            reinterpret_cast<XrSwapchainImageBaseHeader*>(eye.images.data())));
        XR_LOGI("eye %zu swapchain %dx%d, %u images", i, eye.width, eye.height, imageCount);
    }
    views_.assign(configViews_.size(), {XR_TYPE_VIEW});
    projectionViews_.assign(configViews_.size(), {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW});
    glGenFramebuffers(1, &framebuffer_);
    return true;
}

void XrSessionRunner::PollEvents() {
    XrEventDataBuffer event{XR_TYPE_EVENT_DATA_BUFFER};
    while (xrPollEvent(instance_, &event) == XR_SUCCESS) {
        switch (event.type) {
            case XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING:
                XR_LOGW("instance loss pending");
                endReason_ = "instance loss pending";
                exitLoop_ = true;
                return;
            case XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED: {
                const auto& changed = *reinterpret_cast<const XrEventDataSessionStateChanged*>(&event);
                if (changed.session == session_) HandleStateChange(changed.state);
                break;
            }
            case XR_TYPE_EVENT_DATA_EVENTS_LOST:
                XR_LOGW("%u events lost", reinterpret_cast<const XrEventDataEventsLost*>(&event)->lostEventCount);
                break;
            case XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING:
                XR_LOGI("reference space change pending (recenter)");
                break;
            default:
                XR_LOGV("event type %d ignored", event.type);
                break;
        }
        event = {XR_TYPE_EVENT_DATA_BUFFER};
    }
}

void XrSessionRunner::HandleStateChange(XrSessionState state) {
    XR_LOGI("session state %s -> %s", SessionStateName(state_), SessionStateName(state));
    state_ = state;
    if (callbacks_ != nullptr) callbacks_->OnStateChanged(state);
    switch (state) {
        case XR_SESSION_STATE_READY: {
            XrSessionBeginInfo beginInfo{XR_TYPE_SESSION_BEGIN_INFO};
            beginInfo.primaryViewConfigurationType = kViewConfig;
            XrResult r = xrBeginSession(session_, &beginInfo);
            if (XR_FAILED(r)) {
                XR_LOGE("xrBeginSession failed: %s", ResultName(r));
                lastResult_ = r;
                endReason_ = "xrBeginSession failed";
                exitLoop_ = true;
            } else {
                sessionRunning_ = true;
                XR_LOGI("session begun");
            }
            break;
        }
        case XR_SESSION_STATE_STOPPING: {
            XrResult r = xrEndSession(session_);
            sessionRunning_ = false;
            XR_LOGI("xrEndSession: %s", ResultName(r));
            break;
        }
        case XR_SESSION_STATE_EXITING:
            endReason_ = "session exiting";
            exitLoop_ = true;
            break;
        case XR_SESSION_STATE_LOSS_PENDING:
            // The runtime is going away; a later version may retry instance creation. For now: exit.
            endReason_ = "session loss pending";
            exitLoop_ = true;
            break;
        default:  // IDLE, SYNCHRONIZED, VISIBLE, FOCUSED: frame loop continues as is.
            break;
    }
}

bool XrSessionRunner::RenderFrame() {
    XrFrameWaitInfo waitInfo{XR_TYPE_FRAME_WAIT_INFO};
    XrFrameState frameState{XR_TYPE_FRAME_STATE};
    XR_CHECK(xrWaitFrame(session_, &waitInfo, &frameState));
    XrFrameBeginInfo beginInfo{XR_TYPE_FRAME_BEGIN_INFO};
    XR_CHECK(xrBeginFrame(session_, &beginInfo));

    XrCompositionLayerProjection layer{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    const XrCompositionLayerBaseHeader* layers[1] = {};
    uint32_t layerCount = 0;

    if (frameState.shouldRender) {
        XrViewLocateInfo locateInfo{XR_TYPE_VIEW_LOCATE_INFO};
        locateInfo.viewConfigurationType = kViewConfig;
        locateInfo.displayTime = frameState.predictedDisplayTime;
        locateInfo.space = appSpace_;
        XrViewState viewState{XR_TYPE_VIEW_STATE};
        uint32_t viewCount = 0;
        XR_CHECK(xrLocateViews(session_, &locateInfo, &viewState, static_cast<uint32_t>(views_.size()), &viewCount,
                               views_.data()));
        if ((viewState.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT) != 0 && viewCount == eyes_.size()) {
            for (uint32_t i = 0; i < viewCount; ++i) {
                if (!RenderEye(eyes_[i])) return false;
                XrCompositionLayerProjectionView& pv = projectionViews_[i];
                pv = {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW};
                pv.pose = views_[i].pose;
                pv.fov = views_[i].fov;
                pv.subImage.swapchain = eyes_[i].handle;
                pv.subImage.imageRect.offset = {0, 0};
                pv.subImage.imageRect.extent = {eyes_[i].width, eyes_[i].height};
                pv.subImage.imageArrayIndex = 0;
            }
            layer.space = appSpace_;
            layer.viewCount = viewCount;
            layer.views = projectionViews_.data();
            layers[0] = reinterpret_cast<const XrCompositionLayerBaseHeader*>(&layer);
            layerCount = 1;
        }
    }

    XrFrameEndInfo endInfo{XR_TYPE_FRAME_END_INFO};
    endInfo.displayTime = frameState.predictedDisplayTime;
    endInfo.environmentBlendMode = blendMode_;
    endInfo.layerCount = layerCount;
    endInfo.layers = layerCount > 0 ? layers : nullptr;
    XR_CHECK(xrEndFrame(session_, &endInfo));

    if (frameCount_ == 0 || (frameCount_ % 600) == 0) {
        XR_LOGI("frame %llu (state %s, shouldRender %d, layers %u)", static_cast<unsigned long long>(frameCount_),
                SessionStateName(state_), frameState.shouldRender, layerCount);
    }
    ++frameCount_;
    return true;
}

bool XrSessionRunner::RenderEye(EyeSwapchain& eye) {
    uint32_t imageIndex = 0;
    XrSwapchainImageAcquireInfo acquireInfo{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
    XR_CHECK(xrAcquireSwapchainImage(eye.handle, &acquireInfo, &imageIndex));
    XrSwapchainImageWaitInfo waitInfo{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
    waitInfo.timeout = XR_INFINITE_DURATION;
    XR_CHECK(xrWaitSwapchainImage(eye.handle, &waitInfo));

    glBindFramebuffer(GL_FRAMEBUFFER, framebuffer_);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, eye.images[imageIndex].image, 0);
    if (frameCount_ == 0) {
        GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE) XR_LOGE("framebuffer incomplete: 0x%x", status);
    }
    glViewport(0, 0, eye.width, eye.height);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    XrSwapchainImageReleaseInfo releaseInfo{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
    XR_CHECK(xrReleaseSwapchainImage(eye.handle, &releaseInfo));
    return true;
}

void XrSessionRunner::Teardown() {
    if (framebuffer_ != 0) {
        glDeleteFramebuffers(1, &framebuffer_);
        framebuffer_ = 0;
    }
    for (auto& eye : eyes_) {
        if (eye.handle != XR_NULL_HANDLE) xrDestroySwapchain(eye.handle);
    }
    eyes_.clear();
    if (appSpace_ != XR_NULL_HANDLE) xrDestroySpace(appSpace_);
    appSpace_ = XR_NULL_HANDLE;
    if (session_ != XR_NULL_HANDLE) xrDestroySession(session_);
    session_ = XR_NULL_HANDLE;
    sessionRunning_ = false;
    egl_.Destroy();
    if (instance_ != XR_NULL_HANDLE) xrDestroyInstance(instance_);
    instance_ = XR_NULL_HANDLE;
    XR_LOGI("teardown complete");
}

}  // namespace nuvioxr

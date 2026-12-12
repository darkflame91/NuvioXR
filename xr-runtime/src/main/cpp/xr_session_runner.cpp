#include "xr_session_runner.h"

#include <sys/prctl.h>

#include <algorithm>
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
constexpr float kNearZ = 0.05f;
constexpr float kFarZ = 100.0f;

bool HasExtension(const std::vector<XrExtensionProperties>& extensions, const char* name) {
    for (const auto& ext : extensions) {
        if (strcmp(ext.extensionName, name) == 0) return true;
    }
    return false;
}

int64_t NowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch())
            .count();
}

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
    if (ok && !quads_.Init(swapchainFormat_ == kFormatSrgba8)) {
        XR_LOGW("quad renderer unavailable; frames stay black");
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
        if (layers_.Init(layerConfig)) {
            features_ |= 32;
        } else {
            XR_LOGW("compositor-layer path unavailable; quads are drawn into the projection layer");
        }
    }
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
        RunCommands();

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

    // Optional: refresh rate control, passthrough (offered on Quest only with the PASSTHROUGH manifest feature) and
    // XrTime <-> CLOCK_MONOTONIC conversion (to compare display times with SurfaceTexture timestamps).
    hasRefreshRateExt_ = HasExtension(extensions, XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME);
    hasPassthroughExt_ = HasExtension(extensions, XR_FB_PASSTHROUGH_EXTENSION_NAME);
    hasTimespecExt_ = HasExtension(extensions, XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME);
    // P2.0: per-layer super-sampling / sharpening for the compositor quad layers (Quest).
    hasLayerSettingsExt_ = HasExtension(extensions, XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME);
    std::vector<const char*> enabledExtensions = {XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME,
                                                  XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME};
    if (hasRefreshRateExt_) enabledExtensions.push_back(XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME);
    if (hasPassthroughExt_) enabledExtensions.push_back(XR_FB_PASSTHROUGH_EXTENSION_NAME);
    if (hasTimespecExt_) enabledExtensions.push_back(XR_KHR_CONVERT_TIMESPEC_TIME_EXTENSION_NAME);
    if (hasLayerSettingsExt_) enabledExtensions.push_back(XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME);
    XR_LOGI("optional extensions: display_refresh_rate=%d passthrough=%d convert_timespec=%d "
            "composition_layer_settings=%d",
            hasRefreshRateExt_, hasPassthroughExt_, hasTimespecExt_, hasLayerSettingsExt_);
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
    maxLayerCount_ = props.graphicsProperties.maxLayerCount;
    maxSwapchainWidth_ = static_cast<int32_t>(props.graphicsProperties.maxSwapchainImageWidth);
    maxSwapchainHeight_ = static_cast<int32_t>(props.graphicsProperties.maxSwapchainImageHeight);
    XR_LOGI("max composition layers %u", maxLayerCount_);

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
    if (input_.Init(instance_, session_)) features |= 8;
    features_ |= features;
    return true;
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

void XrSessionRunner::SetExternalTextureFrame(int32_t id, const float transform[16], int64_t timestampNs) {
    auto it = textures_.find(id);
    if (it == textures_.end()) return;
    std::memcpy(it->second.transform, transform, sizeof(it->second.transform));
    it->second.timestampNs = timestampNs;
    it->second.hasFrame = true;
    it->second.frameCounter++;
}

void XrSessionRunner::RequestRefreshRate(float hz) {
    Post([this, hz]() {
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
        XrResult r = passthrough_.SetEnabled(session_, enable);
        if (callbacks_ != nullptr) callbacks_->OnPassthroughChanged(enable, passthrough_.enabled(), r);
    });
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
                XR_LOGI("passthrough state flags 0x%llx", static_cast<unsigned long long>(changed.flags));
                break;
            }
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
    const int64_t waitStart = NowNs();
    XrFrameWaitInfo waitInfo{XR_TYPE_FRAME_WAIT_INFO};
    XrFrameState frameState{XR_TYPE_FRAME_STATE};
    XR_CHECK(xrWaitFrame(session_, &waitInfo, &frameState));
    const int64_t waitEnd = NowNs();

    FrameInfo info;
    info.frameIndex = frameCount_;
    info.predictedDisplayTime = frameState.predictedDisplayTime;
    info.predictedDisplayMonotonicNs = ToMonotonicNs(frameState.predictedDisplayTime);
    info.displayPeriodNs = frameState.predictedDisplayPeriod;
    info.shouldRender = frameState.shouldRender == XR_TRUE;
    info.focused = state_ == XR_SESSION_STATE_FOCUSED;
    if (info.focused) input_.Sync(session_, appSpace_, frameState.predictedDisplayTime, info.hands);
    if (callbacks_ != nullptr) callbacks_->OnFrame(info);

    XrFrameBeginInfo beginInfo{XR_TYPE_FRAME_BEGIN_INFO};
    XR_CHECK(xrBeginFrame(session_, &beginInfo));

    frameLayers_.clear();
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
        XR_CHECK(xrLocateViews(session_, &locateInfo, &viewState, static_cast<uint32_t>(views_.size()), &viewCount,
                               views_.data()));
        if ((viewState.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT) != 0 && viewCount == eyes_.size()) {
            if (layerPath) {
                // passthrough -> quad layers (zOrder) -> top projection layer (cursor / laser) if needed.
                const std::vector<QuadDesc> quads = scene_.Snapshot(/*includeHidden=*/true);
                projectionQuads_.clear();
                const size_t before = frameLayers_.size();
                // Keep one slot for the projection layer.
                const uint32_t reserved = static_cast<uint32_t>(before) + 1;
                const uint32_t maxQuadLayers = maxLayerCount_ > reserved ? maxLayerCount_ - reserved : 0;
                XrResult r = layers_.Update(quads, textures_, views_[0], eyes_[0].width, maxQuadLayers, frameLayers_,
                                            projectionQuads_);
                if (XR_FAILED(r)) {
                    lastResult_ = r;
                    return false;
                }
                const bool haveQuadLayers = frameLayers_.size() > before;
                // Without any quad layer the projection layer is the (black) scene itself, as on the P0.6 path.
                if (!projectionQuads_.empty() || !haveQuadLayers) {
                    if (!RenderProjection(projectionQuads_, viewCount, passthroughOn || haveQuadLayers)) return false;
                    frameLayers_.push_back(reinterpret_cast<const XrCompositionLayerBaseHeader*>(&projectionLayer_));
                }
            } else {
                const std::vector<QuadDesc> quads = quads_.ready() ? scene_.Snapshot() : std::vector<QuadDesc>();
                if (!RenderProjection(quads, viewCount, passthroughOn)) return false;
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
    XR_CHECK(xrEndFrame(session_, &endInfo));
    const int64_t frameEnd = NowNs();
    frameStats_.Push({frameState.predictedDisplayTime, frameState.predictedDisplayPeriod, frameEnd - waitEnd,
                      waitEnd - waitStart, static_cast<int64_t>(layerCount)});
    lastDisplayTime_ = frameState.predictedDisplayTime;

    if (frameCount_ == 0 || (frameCount_ % 600) == 0) {
        XR_LOGI("frame %llu (state %s, shouldRender %d, layers %u)", static_cast<unsigned long long>(frameCount_),
                SessionStateName(state_), frameState.shouldRender, layerCount);
        if (layerPath) layers_.LogStats();
    }
    ++frameCount_;
    return true;
}

bool XrSessionRunner::RenderProjection(const std::vector<QuadDesc>& quads, uint32_t viewCount, bool transparent) {
    for (uint32_t i = 0; i < viewCount; ++i) {
        if (!RenderEye(eyes_[i], views_[i], quads, transparent)) return false;
        XrCompositionLayerProjectionView& pv = projectionViews_[i];
        pv = {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW};
        pv.pose = views_[i].pose;
        pv.fov = views_[i].fov;
        pv.subImage.swapchain = eyes_[i].handle;
        pv.subImage.imageRect.offset = {0, 0};
        pv.subImage.imageRect.extent = {eyes_[i].width, eyes_[i].height};
        pv.subImage.imageArrayIndex = 0;
    }
    projectionLayer_ = {XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    projectionLayer_.space = appSpace_;
    projectionLayer_.viewCount = viewCount;
    projectionLayer_.views = projectionViews_.data();
    // Over passthrough or over quad layers the cleared (alpha 0) areas must let the layers below show through.
    if (transparent) {
        projectionLayer_.layerFlags =
                XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT | XR_COMPOSITION_LAYER_UNPREMULTIPLIED_ALPHA_BIT;
    }
    return true;
}

bool XrSessionRunner::RenderEye(EyeSwapchain& eye, const XrView& view, const std::vector<QuadDesc>& quads,
                                bool transparentClear) {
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
            quads_.Draw(viewProjection, quad, texture);
        }
    }
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    XrSwapchainImageReleaseInfo releaseInfo{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
    XR_CHECK(xrReleaseSwapchainImage(eye.handle, &releaseInfo));
    return true;
}

void XrSessionRunner::Teardown() {
    passthrough_.Destroy();
    input_.Destroy();
    layers_.Destroy();
    quads_.Destroy();
    for (auto& entry : textures_) {
        if (entry.second.name != 0) glDeleteTextures(1, &entry.second.name);
    }
    textures_.clear();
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

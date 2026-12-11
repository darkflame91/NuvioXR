#include "xr_capabilities.h"

#include <chrono>
#include <cstring>
#include <thread>
#include <vector>

#include <openxr/openxr_reflection.h>

#include "egl_context.h"
#include "json_writer.h"

namespace nuvioxr {

namespace {

// Same retry window idea as the session runner, shorter: the runtime can report FORM_FACTOR_UNAVAILABLE briefly.
constexpr auto kGetSystemTimeout = std::chrono::seconds(2);

#define NUVIO_XR_ENUM_CASE(name, value) \
    case name:                          \
        return #name;

const char* ViewConfigName(XrViewConfigurationType type) {
    switch (type) {
        XR_LIST_ENUM_XrViewConfigurationType(NUVIO_XR_ENUM_CASE)
        default:
            return "UNKNOWN";
    }
}

const char* BlendModeName(XrEnvironmentBlendMode mode) {
    switch (mode) {
        XR_LIST_ENUM_XrEnvironmentBlendMode(NUVIO_XR_ENUM_CASE)
        default:
            return "UNKNOWN";
    }
}

const char* ReferenceSpaceName(XrReferenceSpaceType type) {
    switch (type) {
        XR_LIST_ENUM_XrReferenceSpaceType(NUVIO_XR_ENUM_CASE)
        default:
            return "UNKNOWN";
    }
}

#undef NUVIO_XR_ENUM_CASE

std::string VersionString(XrVersion version) {
    return std::to_string(XR_VERSION_MAJOR(version)) + "." + std::to_string(XR_VERSION_MINOR(version)) + "." +
           std::to_string(XR_VERSION_PATCH(version));
}

bool HasExtension(const std::vector<XrExtensionProperties>& extensions, const char* name) {
    for (const auto& ext : extensions) {
        if (strcmp(ext.extensionName, name) == 0) return true;
    }
    return false;
}

uint32_t ExtensionVersion(const std::vector<XrExtensionProperties>& extensions, const char* name) {
    for (const auto& ext : extensions) {
        if (strcmp(ext.extensionName, name) == 0) return ext.extensionVersion;
    }
    return 0;
}

void WriteApiLayers(JsonWriter& w) {
    uint32_t count = 0;
    XrResult result = xrEnumerateApiLayerProperties(0, &count, nullptr);
    std::vector<XrApiLayerProperties> layers;
    if (XR_SUCCEEDED(result) && count > 0) {
        layers.assign(count, {XR_TYPE_API_LAYER_PROPERTIES});
        result = xrEnumerateApiLayerProperties(count, &count, layers.data());
    }
    w.Key("apiLayers").BeginArray();
    if (XR_SUCCEEDED(result)) {
        for (uint32_t i = 0; i < count; ++i) {
            w.BeginObject()
                .Field("name", layers[i].layerName)
                .Field("specVersion", VersionString(layers[i].specVersion))
                .FieldInt("layerVersion", layers[i].layerVersion)
                .Field("description", layers[i].description)
                .EndObject();
        }
    }
    w.EndArray();
}

// Session-level details: needs XR_KHR_opengl_es_enable, an EGL context and an XrSession. The session is created
// and destroyed without xrBeginSession, so nothing is shown in the headset.
void WriteSessionDetails(JsonWriter& w, XrInstance instance, XrSystemId systemId, bool hasRefreshRateExt) {
    w.Key("session").BeginObject();
    EglContext egl;
    if (!egl.Create()) {
        w.FieldBool("created", false).Field("error", "EGL context creation failed").EndObject();
        return;
    }
    XrGraphicsBindingOpenGLESAndroidKHR binding{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
    binding.display = egl.display();
    binding.config = egl.config();
    binding.context = egl.context();
    XrSessionCreateInfo createInfo{XR_TYPE_SESSION_CREATE_INFO};
    createInfo.next = &binding;
    createInfo.systemId = systemId;
    XrSession session = XR_NULL_HANDLE;
    XrResult result = xrCreateSession(instance, &createInfo, &session);
    w.FieldBool("created", XR_SUCCEEDED(result)).FieldInt("result", result).Field("resultName", ResultName(result));
    if (XR_FAILED(result)) {
        XR_LOGW("capabilities: xrCreateSession failed (%s)", ResultName(result));
        w.EndObject();
        egl.Destroy();
        return;
    }

    uint32_t count = 0;
    w.Key("referenceSpaces").BeginArray();
    if (XR_SUCCEEDED(xrEnumerateReferenceSpaces(session, 0, &count, nullptr)) && count > 0) {
        std::vector<XrReferenceSpaceType> spaces(count);
        if (XR_SUCCEEDED(xrEnumerateReferenceSpaces(session, count, &count, spaces.data()))) {
            for (auto space : spaces) w.String(ReferenceSpaceName(space));
        }
    }
    w.EndArray();

    count = 0;
    w.Key("swapchainFormats").BeginArray();
    if (XR_SUCCEEDED(xrEnumerateSwapchainFormats(session, 0, &count, nullptr)) && count > 0) {
        std::vector<int64_t> formats(count);
        if (XR_SUCCEEDED(xrEnumerateSwapchainFormats(session, count, &count, formats.data()))) {
            for (auto format : formats) w.Int(format);
        }
    }
    w.EndArray();

    if (hasRefreshRateExt) {
        PFN_xrEnumerateDisplayRefreshRatesFB enumerateRates = nullptr;
        PFN_xrGetDisplayRefreshRateFB getRate = nullptr;
        xrGetInstanceProcAddr(instance, "xrEnumerateDisplayRefreshRatesFB",
                              reinterpret_cast<PFN_xrVoidFunction*>(&enumerateRates));
        xrGetInstanceProcAddr(instance, "xrGetDisplayRefreshRateFB", reinterpret_cast<PFN_xrVoidFunction*>(&getRate));
        w.Key("displayRefreshRates").BeginArray();
        count = 0;
        if (enumerateRates != nullptr && XR_SUCCEEDED(enumerateRates(session, 0, &count, nullptr)) && count > 0) {
            std::vector<float> rates(count);
            if (XR_SUCCEEDED(enumerateRates(session, count, &count, rates.data()))) {
                for (float rate : rates) w.Double(rate);
            }
        }
        w.EndArray();
        float current = 0.0f;
        if (getRate != nullptr && XR_SUCCEEDED(getRate(session, &current))) {
            w.FieldDouble("currentDisplayRefreshRate", current);
        }
    }
    w.EndObject();
    xrDestroySession(session);
    egl.Destroy();
}

}  // namespace

// JSON fields (all optional except result/resultName/stage):
//   loaderHeaderVersion, apiLayers[], instanceExtensions[{name,version}], enabledExtensions[], instanceApiVersion,
//   runtimeName, runtimeVersion, system{name,vendorId,maxLayerCount,maxSwapchainImageWidth,maxSwapchainImageHeight,
//   orientationTracking,positionTracking}, passthrough{fbExtensionVersion,supportsPassthrough,capabilities[]},
//   glesRequirements{min,max}, viewConfigurations[{type,fovMutable,views[...],blendModes[]}],
//   session{created,result,resultName,referenceSpaces[],swapchainFormats[],displayRefreshRates[],
//   currentDisplayRefreshRate} or sessionSkipped (reason), result, resultName, stage (loader|extensions|instance|
//   system|done).
std::string CollectCapabilitiesJson(JavaVM* vm, jobject activityOrContext, jobject appContext, bool withSession) {
    JsonWriter w;
    w.BeginObject();
    w.Field("loaderHeaderVersion", VersionString(XR_CURRENT_API_VERSION));
    XrResult result = XR_SUCCESS;
    const char* stage = "loader";
    auto finish = [&]() -> std::string {
        w.FieldInt("result", result).Field("resultName", ResultName(result)).Field("stage", stage);
        w.EndObject();
        XR_LOGI("capabilities: stage=%s result=%s (%zu bytes)", stage, ResultName(result), w.str().size());
        return w.str();
    };

    result = InitializeLoader(vm, appContext);
    if (XR_FAILED(result)) return finish();

    WriteApiLayers(w);

    stage = "extensions";
    uint32_t extensionCount = 0;
    result = xrEnumerateInstanceExtensionProperties(nullptr, 0, &extensionCount, nullptr);
    if (XR_FAILED(result)) return finish();
    std::vector<XrExtensionProperties> extensions(extensionCount, {XR_TYPE_EXTENSION_PROPERTIES});
    result = xrEnumerateInstanceExtensionProperties(nullptr, extensionCount, &extensionCount, extensions.data());
    if (XR_FAILED(result)) return finish();
    w.Key("instanceExtensions").BeginArray();
    for (const auto& ext : extensions) {
        w.BeginObject().Field("name", ext.extensionName).FieldInt("version", ext.extensionVersion).EndObject();
    }
    w.EndArray();

    stage = "instance";
    if (!HasExtension(extensions, XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME)) {
        result = XR_ERROR_EXTENSION_NOT_PRESENT;
        return finish();
    }
    const bool hasGles = HasExtension(extensions, XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME);
    const bool hasRefreshRate = HasExtension(extensions, XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME);
    const uint32_t passthroughVersion = ExtensionVersion(extensions, XR_FB_PASSTHROUGH_EXTENSION_NAME);
    std::vector<const char*> enabled{XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME};
    if (hasGles) enabled.push_back(XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME);
    if (hasRefreshRate) enabled.push_back(XR_FB_DISPLAY_REFRESH_RATE_EXTENSION_NAME);
    if (passthroughVersion > 0) enabled.push_back(XR_FB_PASSTHROUGH_EXTENSION_NAME);
    w.Key("enabledExtensions").BeginArray();
    for (const char* name : enabled) w.String(name);
    w.EndArray();

    XrInstanceCreateInfoAndroidKHR androidInfo{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
    androidInfo.applicationVM = vm;
    androidInfo.applicationActivity = activityOrContext;
    XrInstanceCreateInfo createInfo{XR_TYPE_INSTANCE_CREATE_INFO};
    createInfo.next = &androidInfo;
    createInfo.enabledExtensionCount = static_cast<uint32_t>(enabled.size());
    createInfo.enabledExtensionNames = enabled.data();
    strncpy(createInfo.applicationInfo.applicationName, "NuvioXR diagnostics", XR_MAX_APPLICATION_NAME_SIZE - 1);
    strncpy(createInfo.applicationInfo.engineName, "NuvioXR", XR_MAX_ENGINE_NAME_SIZE - 1);
    createInfo.applicationInfo.apiVersion = XR_API_VERSION_1_1;
    XrInstance instance = XR_NULL_HANDLE;
    result = xrCreateInstance(&createInfo, &instance);
    if (result == XR_ERROR_API_VERSION_UNSUPPORTED) {
        createInfo.applicationInfo.apiVersion = XR_API_VERSION_1_0;
        result = xrCreateInstance(&createInfo, &instance);
    }
    if (XR_FAILED(result)) {
        XR_LOGW("capabilities: xrCreateInstance failed (%s)", ResultName(result));
        return finish();
    }
    // XR_API_VERSION_1_x carries the header's patch number; only major.minor is negotiated.
    w.Field("instanceApiVersion", std::to_string(XR_VERSION_MAJOR(createInfo.applicationInfo.apiVersion)) + "." +
                                      std::to_string(XR_VERSION_MINOR(createInfo.applicationInfo.apiVersion)));
    XrInstanceProperties instanceProps{XR_TYPE_INSTANCE_PROPERTIES};
    if (XR_SUCCEEDED(xrGetInstanceProperties(instance, &instanceProps))) {
        w.Field("runtimeName", instanceProps.runtimeName)
            .Field("runtimeVersion", VersionString(instanceProps.runtimeVersion));
    }

    stage = "system";
    XrSystemGetInfo getInfo{XR_TYPE_SYSTEM_GET_INFO};
    getInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
    XrSystemId systemId = XR_NULL_SYSTEM_ID;
    const auto deadline = std::chrono::steady_clock::now() + kGetSystemTimeout;
    while ((result = xrGetSystem(instance, &getInfo, &systemId)) == XR_ERROR_FORM_FACTOR_UNAVAILABLE &&
           std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
    if (XR_FAILED(result)) {
        xrDestroyInstance(instance);
        return finish();
    }

    XrSystemProperties systemProps{XR_TYPE_SYSTEM_PROPERTIES};
    XrSystemPassthroughProperties2FB passthrough2{XR_TYPE_SYSTEM_PASSTHROUGH_PROPERTIES2_FB};
    XrSystemPassthroughPropertiesFB passthrough1{XR_TYPE_SYSTEM_PASSTHROUGH_PROPERTIES_FB};
    // XrSystemPassthroughProperties2FB exists from XR_FB_passthrough spec version 3.
    if (passthroughVersion >= 3) {
        systemProps.next = &passthrough2;
    } else if (passthroughVersion > 0) {
        systemProps.next = &passthrough1;
    }
    if (XR_SUCCEEDED(xrGetSystemProperties(instance, systemId, &systemProps))) {
        w.Key("system").BeginObject()
            .Field("name", systemProps.systemName)
            .FieldInt("vendorId", systemProps.vendorId)
            .FieldInt("maxLayerCount", systemProps.graphicsProperties.maxLayerCount)
            .FieldInt("maxSwapchainImageWidth", systemProps.graphicsProperties.maxSwapchainImageWidth)
            .FieldInt("maxSwapchainImageHeight", systemProps.graphicsProperties.maxSwapchainImageHeight)
            .FieldBool("orientationTracking", systemProps.trackingProperties.orientationTracking == XR_TRUE)
            .FieldBool("positionTracking", systemProps.trackingProperties.positionTracking == XR_TRUE)
            .EndObject();
        w.Key("passthrough").BeginObject().FieldInt("fbExtensionVersion", passthroughVersion);
        if (passthroughVersion >= 3) {
            const XrPassthroughCapabilityFlagsFB caps = passthrough2.capabilities;
            w.FieldBool("supportsPassthrough", (caps & XR_PASSTHROUGH_CAPABILITY_BIT_FB) != 0);
            w.Key("capabilities").BeginArray();
            if (caps & XR_PASSTHROUGH_CAPABILITY_BIT_FB) w.String("PASSTHROUGH");
            if (caps & XR_PASSTHROUGH_CAPABILITY_COLOR_BIT_FB) w.String("COLOR");
            if (caps & XR_PASSTHROUGH_CAPABILITY_LAYER_DEPTH_BIT_FB) w.String("LAYER_DEPTH");
            w.EndArray();
        } else if (passthroughVersion > 0) {
            w.FieldBool("supportsPassthrough", passthrough1.supportsPassthrough == XR_TRUE);
        }
        w.EndObject();
    }

    uint32_t configCount = 0;
    std::vector<XrViewConfigurationType> configTypes;
    if (XR_SUCCEEDED(xrEnumerateViewConfigurations(instance, systemId, 0, &configCount, nullptr)) && configCount > 0) {
        configTypes.resize(configCount);
        if (XR_FAILED(xrEnumerateViewConfigurations(instance, systemId, configCount, &configCount,
                                                    configTypes.data()))) {
            configTypes.clear();
        }
    }
    w.Key("viewConfigurations").BeginArray();
    for (auto type : configTypes) {
        w.BeginObject().Field("type", ViewConfigName(type));
        XrViewConfigurationProperties configProps{XR_TYPE_VIEW_CONFIGURATION_PROPERTIES};
        if (XR_SUCCEEDED(xrGetViewConfigurationProperties(instance, systemId, type, &configProps))) {
            w.FieldBool("fovMutable", configProps.fovMutable == XR_TRUE);
        }
        uint32_t viewCount = 0;
        w.Key("views").BeginArray();
        if (XR_SUCCEEDED(xrEnumerateViewConfigurationViews(instance, systemId, type, 0, &viewCount, nullptr)) &&
            viewCount > 0) {
            std::vector<XrViewConfigurationView> views(viewCount, {XR_TYPE_VIEW_CONFIGURATION_VIEW});
            if (XR_SUCCEEDED(
                    xrEnumerateViewConfigurationViews(instance, systemId, type, viewCount, &viewCount, views.data()))) {
                for (const auto& view : views) {
                    w.BeginObject()
                        .FieldInt("recommendedWidth", view.recommendedImageRectWidth)
                        .FieldInt("recommendedHeight", view.recommendedImageRectHeight)
                        .FieldInt("maxWidth", view.maxImageRectWidth)
                        .FieldInt("maxHeight", view.maxImageRectHeight)
                        .FieldInt("recommendedSamples", view.recommendedSwapchainSampleCount)
                        .FieldInt("maxSamples", view.maxSwapchainSampleCount)
                        .EndObject();
                }
            }
        }
        w.EndArray();
        uint32_t blendCount = 0;
        w.Key("blendModes").BeginArray();
        if (XR_SUCCEEDED(xrEnumerateEnvironmentBlendModes(instance, systemId, type, 0, &blendCount, nullptr)) &&
            blendCount > 0) {
            std::vector<XrEnvironmentBlendMode> modes(blendCount);
            if (XR_SUCCEEDED(
                    xrEnumerateEnvironmentBlendModes(instance, systemId, type, blendCount, &blendCount, modes.data()))) {
                for (auto mode : modes) w.String(BlendModeName(mode));
            }
        }
        w.EndArray();
        w.EndObject();
    }
    w.EndArray();

    if (hasGles) {
        PFN_xrGetOpenGLESGraphicsRequirementsKHR getRequirements = nullptr;
        XrGraphicsRequirementsOpenGLESKHR requirements{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
        bool haveRequirements =
            XR_SUCCEEDED(xrGetInstanceProcAddr(instance, "xrGetOpenGLESGraphicsRequirementsKHR",
                                               reinterpret_cast<PFN_xrVoidFunction*>(&getRequirements))) &&
            getRequirements != nullptr && XR_SUCCEEDED(getRequirements(instance, systemId, &requirements));
        if (haveRequirements) {
            w.Key("glesRequirements").BeginObject()
                .Field("min", VersionString(requirements.minApiVersionSupported))
                .Field("max", VersionString(requirements.maxApiVersionSupported))
                .EndObject();
            // Required before xrCreateSession, which is why the session step lives inside this branch.
            if (withSession) {
                WriteSessionDetails(w, instance, systemId, hasRefreshRate);
            } else {
                w.Field("sessionSkipped", "not requested");
            }
        } else {
            w.Field("sessionSkipped", "OpenGL ES graphics requirements unavailable");
        }
    } else {
        w.Field("sessionSkipped", "XR_KHR_opengl_es_enable not offered by the runtime");
    }

    xrDestroyInstance(instance);
    stage = "done";
    result = XR_SUCCESS;
    return finish();
}

}  // namespace nuvioxr

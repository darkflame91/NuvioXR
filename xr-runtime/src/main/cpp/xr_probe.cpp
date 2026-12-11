#include "xr_probe.h"

#include <cstring>
#include <vector>

namespace nuvioxr {

ProbeResult Probe(JavaVM* vm, jobject activityOrContext, jobject appContext) {
    ProbeResult out;
    out.stage = "loader";
    out.result = InitializeLoader(vm, appContext);
    if (XR_FAILED(out.result)) return out;

    out.stage = "extensions";
    out.result = xrEnumerateInstanceExtensionProperties(nullptr, 0, &out.extensionCount, nullptr);
    if (XR_FAILED(out.result)) {
        XR_LOGI("probe: no OpenXR runtime (%s)", ResultName(out.result));
        return out;
    }

    out.stage = "instance";
    const char* extensions[] = {XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME};
    XrInstanceCreateInfoAndroidKHR androidInfo{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
    androidInfo.applicationVM = vm;
    androidInfo.applicationActivity = activityOrContext;
    XrInstanceCreateInfo createInfo{XR_TYPE_INSTANCE_CREATE_INFO};
    createInfo.next = &androidInfo;
    createInfo.enabledExtensionCount = 1;
    createInfo.enabledExtensionNames = extensions;
    strncpy(createInfo.applicationInfo.applicationName, "NuvioXR probe", XR_MAX_APPLICATION_NAME_SIZE - 1);
    strncpy(createInfo.applicationInfo.engineName, "NuvioXR", XR_MAX_ENGINE_NAME_SIZE - 1);
    createInfo.applicationInfo.apiVersion = XR_API_VERSION_1_0;
    XrInstance instance = XR_NULL_HANDLE;
    out.result = xrCreateInstance(&createInfo, &instance);
    if (XR_FAILED(out.result)) {
        XR_LOGW("probe: xrCreateInstance failed (%s)", ResultName(out.result));
        return out;
    }

    XrInstanceProperties instanceProps{XR_TYPE_INSTANCE_PROPERTIES};
    if (XR_SUCCEEDED(xrGetInstanceProperties(instance, &instanceProps))) {
        out.runtimeName = instanceProps.runtimeName;
        out.runtimeVersion = std::to_string(XR_VERSION_MAJOR(instanceProps.runtimeVersion)) + "." +
                             std::to_string(XR_VERSION_MINOR(instanceProps.runtimeVersion)) + "." +
                             std::to_string(XR_VERSION_PATCH(instanceProps.runtimeVersion));
    }

    out.stage = "system";
    XrSystemGetInfo getInfo{XR_TYPE_SYSTEM_GET_INFO};
    getInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
    XrSystemId systemId = XR_NULL_SYSTEM_ID;
    out.result = xrGetSystem(instance, &getInfo, &systemId);
    if (XR_SUCCEEDED(out.result)) {
        XrSystemProperties systemProps{XR_TYPE_SYSTEM_PROPERTIES};
        if (XR_SUCCEEDED(xrGetSystemProperties(instance, systemId, &systemProps))) {
            out.systemName = systemProps.systemName;
        }
        out.stage = "done";
    }
    xrDestroyInstance(instance);
    XR_LOGI("probe: stage=%s result=%s runtime=\"%s\" %s system=\"%s\" extensions=%u", out.stage.c_str(),
            ResultName(out.result), out.runtimeName.c_str(), out.runtimeVersion.c_str(), out.systemName.c_str(),
            out.extensionCount);
    return out;
}

}  // namespace nuvioxr

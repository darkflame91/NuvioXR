// Shared includes, logging and error helpers for the NuvioXR native runtime.
#pragma once

#include <android/log.h>
#include <jni.h>
#include <time.h>  // struct timespec for XR_KHR_convert_timespec_time (XR_USE_TIMESPEC, CMakeLists.txt)

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>  // GL_TEXTURE_EXTERNAL_OES

#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#define NUVIO_XR_TAG "NuvioXR"
#define XR_LOGV(...) __android_log_print(ANDROID_LOG_VERBOSE, NUVIO_XR_TAG, __VA_ARGS__)
#define XR_LOGI(...) __android_log_print(ANDROID_LOG_INFO, NUVIO_XR_TAG, __VA_ARGS__)
#define XR_LOGW(...) __android_log_print(ANDROID_LOG_WARN, NUVIO_XR_TAG, __VA_ARGS__)
#define XR_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, NUVIO_XR_TAG, __VA_ARGS__)

namespace nuvioxr {

// Name of an XrResult, e.g. "XR_ERROR_RUNTIME_UNAVAILABLE" (from openxr_reflection.h; no instance needed).
const char* ResultName(XrResult result);

// Name of an XrSessionState value, e.g. "FOCUSED".
const char* SessionStateName(XrSessionState state);

// Initializes the Android OpenXR loader once per process (XR_KHR_loader_init_android). applicationContext must be
// a JNI global reference that stays valid for the life of the process. Returns XR_SUCCESS if already initialized.
XrResult InitializeLoader(JavaVM* vm, jobject applicationContext);

}  // namespace nuvioxr

// Inside XrSessionRunner members: logs, records lastResult_ and returns false when an OpenXR call fails.
#define XR_CHECK(call)                                                                    \
    do {                                                                                  \
        XrResult xr_check_result_ = (call);                                               \
        if (XR_FAILED(xr_check_result_)) {                                                \
            XR_LOGE("%s failed: %s", #call, ::nuvioxr::ResultName(xr_check_result_));     \
            lastResult_ = xr_check_result_;                                               \
            return false;                                                                 \
        }                                                                                 \
    } while (0)

// JNI bridge for com.nuvio.xr.runtime.XrNative.
#include <memory>
#include <mutex>
#include <string>

#include "xr_capabilities.h"
#include "xr_common.h"
#include "xr_probe.h"
#include "xr_session_runner.h"

namespace {

JavaVM* gVm = nullptr;
std::mutex gContextMutex;
jobject gAppContext = nullptr;  // process-lifetime global ref handed to the OpenXR loader

// Returns a process-lifetime global ref to context.getApplicationContext().
jobject ApplicationContext(JNIEnv* env, jobject context) {
    std::lock_guard<std::mutex> lock(gContextMutex);
    if (gAppContext != nullptr) return gAppContext;
    jclass contextClass = env->GetObjectClass(context);
    jmethodID getAppContext = env->GetMethodID(contextClass, "getApplicationContext", "()Landroid/content/Context;");
    jobject appContext = nullptr;
    if (env->ExceptionCheck() || getAppContext == nullptr) {
        env->ExceptionClear();
    } else {
        appContext = env->CallObjectMethod(context, getAppContext);
    }
    env->DeleteLocalRef(contextClass);
    if (env->ExceptionCheck() || appContext == nullptr) {
        env->ExceptionClear();
        appContext = env->NewLocalRef(context);
    }
    gAppContext = env->NewGlobalRef(appContext);
    env->DeleteLocalRef(appContext);
    return gAppContext;
}

// Forwards runner callbacks to XrImmersiveSession.onNativeStateChanged / onNativeSessionEnded.
class JniCallbacks : public nuvioxr::SessionCallbacks {
public:
    JniCallbacks(JNIEnv* env, jobject target) {
        target_ = env->NewGlobalRef(target);
        jclass cls = env->GetObjectClass(target);
        // A failed GetMethodID returns null *and* leaves a NoSuchMethodError pending; no further JNI call (including
        // the next GetMethodID) may run with an exception pending, so check and clear after each lookup.
        onStateChanged_ = env->GetMethodID(cls, "onNativeStateChanged", "(I)V");
        if (ClearPending(env, "onNativeStateChanged")) onStateChanged_ = nullptr;
        onSessionEnded_ = env->GetMethodID(cls, "onNativeSessionEnded", "(ILjava/lang/String;)V");
        if (ClearPending(env, "onNativeSessionEnded")) onSessionEnded_ = nullptr;
        env->DeleteLocalRef(cls);
    }

    void Release(JNIEnv* env) {
        if (target_ != nullptr) env->DeleteGlobalRef(target_);
        target_ = nullptr;
    }

    bool valid() const { return target_ != nullptr && onStateChanged_ != nullptr && onSessionEnded_ != nullptr; }

    void OnStateChanged(XrSessionState state) override {
        JNIEnv* env = Env();
        if (env == nullptr || !valid()) return;
        env->CallVoidMethod(target_, onStateChanged_, static_cast<jint>(state));
        ClearException(env);
    }

    void OnSessionEnded(XrResult result, const char* reason) override {
        JNIEnv* env = Env();
        if (env == nullptr || !valid()) return;
        jstring jReason = env->NewStringUTF(reason != nullptr ? reason : "");
        env->CallVoidMethod(target_, onSessionEnded_, static_cast<jint>(result), jReason);
        env->DeleteLocalRef(jReason);
        ClearException(env);
    }

private:
    static JNIEnv* Env() {
        JNIEnv* env = nullptr;
        return gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK ? env : nullptr;
    }
    // Returns true (after logging and clearing it) if a Java exception is pending.
    static bool ClearPending(JNIEnv* env, const char* what) {
        if (!env->ExceptionCheck()) return false;
        XR_LOGE("JNI lookup of %s failed", what);
        env->ExceptionClear();
        return true;
    }
    static void ClearException(JNIEnv* env) {
        if (env->ExceptionCheck()) {
            XR_LOGE("exception in Kotlin callback");
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }

    jobject target_ = nullptr;
    jmethodID onStateChanged_ = nullptr;
    jmethodID onSessionEnded_ = nullptr;
};

struct NativeSession {
    jobject activity = nullptr;  // global ref
    std::unique_ptr<JniCallbacks> callbacks;
    std::unique_ptr<nuvioxr::XrSessionRunner> runner;
};

NativeSession* FromHandle(jlong handle) { return reinterpret_cast<NativeSession*>(handle); }

}  // namespace

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    gVm = vm;
    XR_LOGI("libnuvio_xr loaded");
    return JNI_VERSION_1_6;
}

JNIEXPORT jobjectArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeProbe(JNIEnv* env, jclass, jobject context) {
    nuvioxr::ProbeResult result = nuvioxr::Probe(gVm, context, ApplicationContext(env, context));
    const std::string fields[] = {std::to_string(static_cast<int>(result.result)),
                                  nuvioxr::ResultName(result.result),
                                  result.stage,
                                  result.runtimeName,
                                  result.runtimeVersion,
                                  result.systemName,
                                  std::to_string(result.extensionCount)};
    jclass stringClass = env->FindClass("java/lang/String");
    jobjectArray array = env->NewObjectArray(7, stringClass, nullptr);
    for (jsize i = 0; i < 7; ++i) {
        jstring s = env->NewStringUTF(fields[i].c_str());
        env->SetObjectArrayElement(array, i, s);
        env->DeleteLocalRef(s);
    }
    env->DeleteLocalRef(stringClass);
    return array;
}

// Returns UTF-8 JSON bytes (not a jstring: NewStringUTF expects modified UTF-8 and runtime-provided strings such as
// API layer descriptions are arbitrary UTF-8).
JNIEXPORT jbyteArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeCollectCapabilities(JNIEnv* env, jclass,
                                                                                       jobject context,
                                                                                       jboolean withSession) {
    std::string json = nuvioxr::CollectCapabilitiesJson(gVm, context, ApplicationContext(env, context),
                                                        withSession == JNI_TRUE);
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(json.size()));
    if (bytes == nullptr) return nullptr;  // OutOfMemoryError pending; Kotlin sees it
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(json.size()), reinterpret_cast<const jbyte*>(json.data()));
    return bytes;
}

JNIEXPORT jlong JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeCreateSession(JNIEnv* env, jclass, jobject activity,
                                                                               jobject target) {
    auto* session = new NativeSession();
    session->activity = env->NewGlobalRef(activity);
    session->callbacks = std::make_unique<JniCallbacks>(env, target);
    if (!session->callbacks->valid()) {
        XR_LOGE("callback methods not found on %s", "XrImmersiveSession");
        env->ExceptionClear();
        session->callbacks->Release(env);
        env->DeleteGlobalRef(session->activity);
        delete session;
        return 0;
    }
    session->runner = std::make_unique<nuvioxr::XrSessionRunner>(gVm, session->activity,
                                                                 ApplicationContext(env, activity),
                                                                 session->callbacks.get());
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jboolean JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeStartSession(JNIEnv*, jclass, jlong handle) {
    NativeSession* session = FromHandle(handle);
    return session != nullptr && session->runner->Start() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeRequestExit(JNIEnv*, jclass, jlong handle) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->RequestExit();
}

// Blocks until the render thread has finished (bounded by the runner's exit timeout). Must not be called from a
// session callback (that runs on the render thread).
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeDestroySession(JNIEnv* env, jclass, jlong handle) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr) return;
    session->runner->RequestExit();
    session->runner->Join();
    session->runner.reset();
    session->callbacks->Release(env);
    env->DeleteGlobalRef(session->activity);
    delete session;
}

}  // extern "C"

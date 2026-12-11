// JNI bridge for com.nuvio.xr.runtime.XrNative.
#include <memory>
#include <mutex>
#include <string>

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
    jobject appContext = env->CallObjectMethod(context, getAppContext);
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
        onStateChanged_ = env->GetMethodID(cls, "onNativeStateChanged", "(I)V");
        onSessionEnded_ = env->GetMethodID(cls, "onNativeSessionEnded", "(ILjava/lang/String;)V");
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

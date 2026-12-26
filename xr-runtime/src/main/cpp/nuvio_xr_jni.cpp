// JNI bridge for com.nuvio.xr.runtime.XrNative.
#include <android/native_window_jni.h>
#include <dlfcn.h>

#include <algorithm>
#include <cmath>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "resource_counters.h"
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

jobjectArray ToJava(JNIEnv* env, const std::vector<std::string>& texts) {
    jclass stringClass = env->FindClass("java/lang/String");
    jobjectArray array = env->NewObjectArray(static_cast<jsize>(texts.size()), stringClass, nullptr);
    env->DeleteLocalRef(stringClass);
    for (size_t i = 0; array != nullptr && i < texts.size(); ++i) {
        jstring s = env->NewStringUTF(texts[i].c_str());
        env->SetObjectArrayElement(array, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return array;
}

std::vector<std::string> FromJava(JNIEnv* env, jobjectArray array) {
    std::vector<std::string> texts;
    const jsize count = array != nullptr ? env->GetArrayLength(array) : 0;
    for (jsize i = 0; i < count; ++i) {
        auto s = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        const char* chars = env->GetStringUTFChars(s, nullptr);
        if (chars != nullptr) {
            texts.emplace_back(chars);
            env->ReleaseStringUTFChars(s, chars);
        }
        env->DeleteLocalRef(s);
    }
    return texts;
}

// Forwards runner callbacks to XrImmersiveSession.onNative*. onNativeStateChanged (returns the lifecycle actions) and
// onNativeSessionEnded are required; the others are optional (a missing one is skipped).
class JniCallbacks : public nuvioxr::SessionCallbacks {
public:
    JniCallbacks(JNIEnv* env, jobject target) {
        target_ = env->NewGlobalRef(target);
        jclass cls = env->GetObjectClass(target);
        // A failed GetMethodID returns null *and* leaves a NoSuchMethodError pending; no further JNI call (including
        // the next GetMethodID) may run with an exception pending, so check and clear after each lookup.
        onStateChanged_ = env->GetMethodID(cls, "onNativeStateChanged", "(IZZ)I");
        if (ClearPending(env, "onNativeStateChanged")) onStateChanged_ = nullptr;
        onSessionEnded_ = env->GetMethodID(cls, "onNativeSessionEnded", "(ILjava/lang/String;)V");
        if (ClearPending(env, "onNativeSessionEnded")) onSessionEnded_ = nullptr;
        // P0.6 callbacks (optional: a missing one is skipped).
        onFrame_ = env->GetMethodID(cls, "onNativeFrame", "(JJJI[F)V");
        if (ClearPending(env, "onNativeFrame")) onFrame_ = nullptr;
        onIdle_ = env->GetMethodID(cls, "onNativeIdle", "()Z");  // P2.6c
        if (ClearPending(env, "onNativeIdle")) onIdle_ = nullptr;
        onTextureCreated_ = env->GetMethodID(cls, "onNativeTextureCreated", "(II)V");
        if (ClearPending(env, "onNativeTextureCreated")) onTextureCreated_ = nullptr;
        onRateRequested_ = env->GetMethodID(cls, "onNativeRefreshRateRequested", "(FI)V");
        if (ClearPending(env, "onNativeRefreshRateRequested")) onRateRequested_ = nullptr;
        onRateChanged_ = env->GetMethodID(cls, "onNativeRefreshRateChanged", "(FF)V");
        if (ClearPending(env, "onNativeRefreshRateChanged")) onRateChanged_ = nullptr;
        onPassthrough_ = env->GetMethodID(cls, "onNativePassthroughChanged", "(ZZI)V");
        if (ClearPending(env, "onNativePassthroughChanged")) onPassthrough_ = nullptr;
        onProfiles_ = env->GetMethodID(cls, "onNativeInteractionProfileChanged",
                                       "(Ljava/lang/String;Ljava/lang/String;)V");
        if (ClearPending(env, "onNativeInteractionProfileChanged")) onProfiles_ = nullptr;
        onExtensions_ = env->GetMethodID(cls, "onNativeExtensions", "([Ljava/lang/String;)[Ljava/lang/String;");  // OH4
        if (ClearPending(env, "onNativeExtensions")) onExtensions_ = nullptr;
        onBindings_ = env->GetMethodID(cls, "onNativeInteractionProfiles",  // OH3
                                       "([Ljava/lang/String;Z)[Ljava/lang/String;");
        if (ClearPending(env, "onNativeInteractionProfiles")) onBindings_ = nullptr;
        // P2.1 callbacks.
        onSpaceChange_ = env->GetMethodID(cls, "onNativeReferenceSpaceChange", "(IJZ)V");
        if (ClearPending(env, "onNativeReferenceSpaceChange")) onSpaceChange_ = nullptr;
        onPresence_ = env->GetMethodID(cls, "onNativeUserPresenceChanged", "(Z)V");
        if (ClearPending(env, "onNativeUserPresenceChanged")) onPresence_ = nullptr;
        onRecreated_ = env->GetMethodID(cls, "onNativeSessionRecreated", "(II)V");
        if (ClearPending(env, "onNativeSessionRecreated")) onRecreated_ = nullptr;
        onFoveation_ = env->GetMethodID(cls, "onNativeFoveationApplied", "(II)V");
        if (ClearPending(env, "onNativeFoveationApplied")) onFoveation_ = nullptr;
        onScene_ = env->GetMethodID(cls, "onNativeSceneChanged", "(Ljava/lang/String;IJ)V");  // P7.1
        if (ClearPending(env, "onNativeSceneChanged")) onScene_ = nullptr;
        onReleased_ = env->GetMethodID(cls, "onNativeReleased", "()V");
        if (ClearPending(env, "onNativeReleased")) onReleased_ = nullptr;
        env->DeleteLocalRef(cls);
        jfloatArray input = env->NewFloatArray(kInputFloats);
        if (input != nullptr) {
            input_ = static_cast<jfloatArray>(env->NewGlobalRef(input));
            env->DeleteLocalRef(input);
        }
        ClearPending(env, "input array");
    }

    void Release(JNIEnv* env) {
        if (target_ != nullptr) env->DeleteGlobalRef(target_);
        target_ = nullptr;
        if (input_ != nullptr) env->DeleteGlobalRef(input_);
        input_ = nullptr;
    }

    bool valid() const { return target_ != nullptr && onStateChanged_ != nullptr && onSessionEnded_ != nullptr; }

    int32_t OnStateChanged(XrSessionState state, bool exitRequested, bool canRecreate) override {
        JNIEnv* env = Env();
        if (env == nullptr || !valid()) return -1;
        const jint actions = env->CallIntMethod(target_, onStateChanged_, static_cast<jint>(state),
                                                static_cast<jboolean>(exitRequested),
                                                static_cast<jboolean>(canRecreate));
        // On an exception the runner falls back to its built-in table.
        return ClearException(env) ? -1 : static_cast<int32_t>(actions);
    }

    void OnSessionEnded(XrResult result, const char* reason) override {
        JNIEnv* env = Env();
        if (env == nullptr || !valid()) return;
        jstring jReason = env->NewStringUTF(reason != nullptr ? reason : "");
        env->CallVoidMethod(target_, onSessionEnded_, static_cast<jint>(result), jReason);
        env->DeleteLocalRef(jReason);
        ClearException(env);
    }

    // Input layout per hand (kHandFloats): active, poseValid, px, py, pz, qx, qy, qz, qw, trigger, primary (A/X),
    // secondary (B/Y), stickX, stickY, byHand; then the head (kHeadFloats): valid, px, py, pz, qx, qy, qz, qw,
    // distance between the eyes.
    // Mirrored by com.nuvio.xr.runtime.input.ControllerFrame.
    void OnFrame(const nuvioxr::FrameInfo& frame) override {
        JNIEnv* env = Env();
        if (env == nullptr || onFrame_ == nullptr || input_ == nullptr) return;
        float values[kInputFloats];
        for (int hand = 0; hand < nuvioxr::ControllerInput::kHands; ++hand) {
            const nuvioxr::HandState& h = frame.hands[hand];
            float* v = values + hand * kHandFloats;
            v[0] = h.active ? 1.0f : 0.0f;
            v[1] = h.poseValid ? 1.0f : 0.0f;
            v[2] = h.aim.position.x;
            v[3] = h.aim.position.y;
            v[4] = h.aim.position.z;
            v[5] = h.aim.orientation.x;
            v[6] = h.aim.orientation.y;
            v[7] = h.aim.orientation.z;
            v[8] = h.aim.orientation.w;
            v[9] = h.trigger;
            v[10] = h.primary ? 1.0f : 0.0f;
            v[11] = h.secondary ? 1.0f : 0.0f;
            v[12] = h.stickX;
            v[13] = h.stickY;
            v[14] = h.byHand ? 1.0f : 0.0f;
        }
        float* head = values + kHandFloats * nuvioxr::ControllerInput::kHands;
        head[0] = frame.headValid ? 1.0f : 0.0f;
        head[1] = frame.head.position.x;
        head[2] = frame.head.position.y;
        head[3] = frame.head.position.z;
        head[4] = frame.head.orientation.x;
        head[5] = frame.head.orientation.y;
        head[6] = frame.head.orientation.z;
        head[7] = frame.head.orientation.w;
        head[8] = frame.eyeDistance;
        env->SetFloatArrayRegion(input_, 0, kInputFloats, values);
        const jint flags = (frame.shouldRender ? 1 : 0) | (frame.focused ? 2 : 0);
        env->CallVoidMethod(target_, onFrame_, static_cast<jlong>(frame.frameIndex),
                            static_cast<jlong>(frame.predictedDisplayMonotonicNs),
                            static_cast<jlong>(frame.displayPeriodNs), flags, input_);
        ClearException(env);
    }

    bool OnIdle() override {
        JNIEnv* env = Env();
        if (env == nullptr || onIdle_ == nullptr) return false;
        const jboolean drained = env->CallBooleanMethod(target_, onIdle_);
        return !ClearException(env) && drained == JNI_TRUE;
    }

    void OnExternalTextureCreated(int32_t id, uint32_t glName) override {
        JNIEnv* env = Env();
        if (env == nullptr || onTextureCreated_ == nullptr) return;
        env->CallVoidMethod(target_, onTextureCreated_, static_cast<jint>(id), static_cast<jint>(glName));
        ClearException(env);
    }

    void OnRefreshRateRequested(float hz, XrResult result) override {
        JNIEnv* env = Env();
        if (env == nullptr || onRateRequested_ == nullptr) return;
        env->CallVoidMethod(target_, onRateRequested_, static_cast<jfloat>(hz), static_cast<jint>(result));
        ClearException(env);
    }

    void OnRefreshRateChanged(float fromHz, float toHz) override {
        JNIEnv* env = Env();
        if (env == nullptr || onRateChanged_ == nullptr) return;
        env->CallVoidMethod(target_, onRateChanged_, static_cast<jfloat>(fromHz), static_cast<jfloat>(toHz));
        ClearException(env);
    }

    void OnPassthroughChanged(bool requested, bool enabled, XrResult result) override {
        JNIEnv* env = Env();
        if (env == nullptr || onPassthrough_ == nullptr) return;
        env->CallVoidMethod(target_, onPassthrough_, static_cast<jboolean>(requested), static_cast<jboolean>(enabled),
                            static_cast<jint>(result));
        ClearException(env);
    }

    std::vector<std::string> OnExtensions(const std::vector<std::string>& offered) override {
        JNIEnv* env = Env();
        if (env == nullptr || onExtensions_ == nullptr) return offered;
        jobjectArray in = ToJava(env, offered);
        auto out = static_cast<jobjectArray>(env->CallObjectMethod(target_, onExtensions_, in));
        const bool failed = ClearException(env);
        std::vector<std::string> known = failed ? offered : FromJava(env, out);
        env->DeleteLocalRef(in);
        if (!failed) env->DeleteLocalRef(out);
        return known;
    }

    std::vector<std::string> OnInteractionProfiles(const std::vector<std::string>& enabled, bool api11) override {
        JNIEnv* env = Env();
        if (env == nullptr || onBindings_ == nullptr) return {};
        jobjectArray in = ToJava(env, enabled);
        auto out = static_cast<jobjectArray>(
                env->CallObjectMethod(target_, onBindings_, in, static_cast<jboolean>(api11)));
        const bool failed = ClearException(env);
        std::vector<std::string> suggestions = failed ? std::vector<std::string>() : FromJava(env, out);
        env->DeleteLocalRef(in);
        if (!failed) env->DeleteLocalRef(out);
        return suggestions;
    }

    void OnReferenceSpaceChange(XrReferenceSpaceType type, XrTime changeTime, bool poseValid) override {
        JNIEnv* env = Env();
        if (env == nullptr || onSpaceChange_ == nullptr) return;
        env->CallVoidMethod(target_, onSpaceChange_, static_cast<jint>(type), static_cast<jlong>(changeTime),
                            static_cast<jboolean>(poseValid));
        ClearException(env);
    }

    void OnUserPresenceChanged(bool present) override {
        JNIEnv* env = Env();
        if (env == nullptr || onPresence_ == nullptr) return;
        env->CallVoidMethod(target_, onPresence_, static_cast<jboolean>(present));
        ClearException(env);
    }

    void OnSessionRecreated(int32_t attempt, XrResult result) override {
        JNIEnv* env = Env();
        if (env == nullptr || onRecreated_ == nullptr) return;
        env->CallVoidMethod(target_, onRecreated_, static_cast<jint>(attempt), static_cast<jint>(result));
        ClearException(env);
    }

    void OnFoveationApplied(int32_t level, XrResult result) override {
        JNIEnv* env = Env();
        if (env == nullptr || onFoveation_ == nullptr) return;
        env->CallVoidMethod(target_, onFoveation_, static_cast<jint>(level), static_cast<jint>(result));
        ClearException(env);
    }

    void OnSceneChanged(const std::string& name, int32_t status, int64_t gpuBytes) override {
        JNIEnv* env = Env();
        if (env == nullptr || onScene_ == nullptr) return;
        jstring jName = env->NewStringUTF(name.c_str());
        env->CallVoidMethod(target_, onScene_, jName, static_cast<jint>(status), static_cast<jlong>(gpuBytes));
        env->DeleteLocalRef(jName);
        ClearException(env);
    }

    // Last call into Kotlin, from the release cleanup (render thread after teardown, or the releasing thread).
    void OnReleased(JNIEnv* env) {
        if (env == nullptr || target_ == nullptr || onReleased_ == nullptr) return;
        env->CallVoidMethod(target_, onReleased_);
        ClearException(env);
    }

    void OnInteractionProfileChanged(const std::string& left, const std::string& right) override {
        JNIEnv* env = Env();
        if (env == nullptr || onProfiles_ == nullptr) return;
        jstring jLeft = env->NewStringUTF(left.c_str());
        jstring jRight = env->NewStringUTF(right.c_str());
        env->CallVoidMethod(target_, onProfiles_, jLeft, jRight);
        env->DeleteLocalRef(jLeft);
        env->DeleteLocalRef(jRight);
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
    // Returns true if a Java exception was pending (logged and cleared).
    static bool ClearException(JNIEnv* env) {
        if (!env->ExceptionCheck()) return false;
        XR_LOGE("exception in Kotlin callback");
        env->ExceptionDescribe();
        env->ExceptionClear();
        return true;
    }

    static constexpr int kHandFloats = 15;
    static constexpr int kHeadFloats = 9;
    static constexpr int kInputFloats = kHandFloats * nuvioxr::ControllerInput::kHands + kHeadFloats;

    jobject target_ = nullptr;
    jfloatArray input_ = nullptr;
    jmethodID onStateChanged_ = nullptr;
    jmethodID onSessionEnded_ = nullptr;
    jmethodID onFrame_ = nullptr;
    jmethodID onIdle_ = nullptr;  // P2.6c
    jmethodID onTextureCreated_ = nullptr;
    jmethodID onRateRequested_ = nullptr;
    jmethodID onRateChanged_ = nullptr;
    jmethodID onPassthrough_ = nullptr;
    jmethodID onProfiles_ = nullptr;
    jmethodID onExtensions_ = nullptr;  // OH4
    jmethodID onBindings_ = nullptr;    // OH3
    jmethodID onSpaceChange_ = nullptr;
    jmethodID onPresence_ = nullptr;
    jmethodID onRecreated_ = nullptr;
    jmethodID onFoveation_ = nullptr;
    jmethodID onScene_ = nullptr;
    jmethodID onReleased_ = nullptr;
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

// P2.1: never blocks (no render-thread join on the main thread). Requests exit and hands the session to its render
// thread, which tears down and then frees it (calling XrImmersiveSession.onNativeReleased first). If the thread has
// already finished or never started, that happens here and now. The handle is invalid afterwards. Must not be called
// from a session callback (those run on the render thread).
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeReleaseSession(JNIEnv* env, jclass, jlong handle) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr) return;
    nuvioxr::XrSessionRunner* runner = session->runner.get();
    runner->ReleaseAsync(
            [session](JNIEnv* cleanupEnv) {
                session->callbacks->OnReleased(cleanupEnv);
                session->runner.reset();  // on the render thread this deletes the runner whose thread is exiting
                session->callbacks->Release(cleanupEnv);
                cleanupEnv->DeleteGlobalRef(session->activity);
                delete session;
                XR_LOGI("native session released");
            },
            env);
}

// --- P0.6: scene, external textures, refresh rate, passthrough, frame timing ---

// params: px, py, pz, qx, qy, qz, qw, width, height, r, g, b, a (13 floats), then optional curveRadius, textureAlpha
// and (P3.1) the two eye source rects (XrQuad.nativeParams).
// contentWidth/contentHeight/layerFilter: compositor-layer path (P2.0, see QuadDesc).
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetQuad(JNIEnv* env, jclass, jlong handle, jint id,
                                                                        jint content, jint textureId, jint zOrder,
                                                                        jboolean visible, jfloatArray params,
                                                                        jint contentWidth, jint contentHeight,
                                                                        jint layerFilter) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr || params == nullptr || env->GetArrayLength(params) < 13) return;
    float p[13];
    env->GetFloatArrayRegion(params, 0, 13, p);
    nuvioxr::QuadDesc quad;
    quad.id = id;
    quad.pose.position = {p[0], p[1], p[2]};
    quad.pose.orientation = {p[3], p[4], p[5], p[6]};
    quad.width = p[7];
    quad.height = p[8];
    quad.color[0] = p[9];
    quad.color[1] = p[10];
    quad.color[2] = p[11];
    quad.color[3] = p[12];
    // P2.3: optional 14th float = cylinder radius of a curved screen surface (0 = flat).
    if (env->GetArrayLength(params) >= 14) {
        float radius = 0.0f;
        env->GetFloatArrayRegion(params, 13, 1, &radius);
        quad.curveRadius = std::isfinite(radius) && radius > 0.0f ? radius : 0.0f;
    }
    // P2.4: optional 15th float = 1 when the external texture carries premultiplied alpha (UI panel).
    if (env->GetArrayLength(params) >= 15) {
        float textureAlpha = 0.0f;
        env->GetFloatArrayRegion(params, 14, 1, &textureAlpha);
        quad.textureAlpha = textureAlpha > 0.5f;
    }
    // P3.1: optional floats 15..22 = left / right eye source rects (u0, v0, uScale, vScale); invalid values keep mono.
    if (env->GetArrayLength(params) >= 23) {
        float rects[8];
        env->GetFloatArrayRegion(params, 15, 8, rects);
        bool valid = true;
        for (int i = 0; i < 8; ++i) valid = valid && std::isfinite(rects[i]) && rects[i] >= 0.0f && rects[i] <= 1.0f;
        for (int eye = 0; eye < 2; ++eye) {
            const float* r = rects + eye * 4;
            valid = valid && r[2] > 0.0f && r[3] > 0.0f && r[0] + r[2] <= 1.0001f && r[1] + r[3] <= 1.0001f;
        }
        if (valid) {
            for (int i = 0; i < 4; ++i) {
                quad.eyeSrcRect[0][i] = rects[i];
                quad.eyeSrcRect[1][i] = rects[4 + i];
            }
        }
    }
    // P4.3: optional float 23 = frame-sequential eyes (0 off, 1 on, 2 swapped).
    if (env->GetArrayLength(params) >= 24) {
        float fs = 0.0f;
        env->GetFloatArrayRegion(params, 23, 1, &fs);
        quad.frameSequential = fs > 1.5f ? 2 : (fs > 0.5f ? 1 : 0);
    }
    // P3.5: optional floats 24..25 = synthesised stereo (P/2 in eye widths, 0 = off; convergence nearness).
    if (env->GetArrayLength(params) >= 26) {
        float synth[2] = {0.0f, 0.5f};
        env->GetFloatArrayRegion(params, 24, 2, synth);
        const bool valid = std::isfinite(synth[0]) && synth[0] > 0.0f && synth[0] <= 0.05f && std::isfinite(synth[1]);
        quad.synthShift = valid ? synth[0] : 0.0f;
        quad.synthConvergence = valid ? std::min(1.0f, std::max(0.0f, synth[1])) : 0.5f;
    }
    // P5.1: optional floats 26..29 = VR projection (VrKind, coverage rad, fisheye fov rad, yaw rad).
    if (env->GetArrayLength(params) >= 30) {
        float vr[4] = {};
        env->GetFloatArrayRegion(params, 26, 4, vr);
        const bool valid = std::isfinite(vr[0]) && vr[0] > 0.5f && vr[1] > 0.1f && vr[1] < 6.3f && vr[2] >= 0.0f &&
                           vr[2] < 6.3f && std::isfinite(vr[3]) && (static_cast<int32_t>(vr[0] + 0.5f) != 4 || vr[2] > 0.1f);
        if (valid) {
            quad.vrKind = static_cast<int32_t>(vr[0] + 0.5f);
            quad.vrCoverage = vr[1];
            quad.vrFisheyeFov = vr[2];
            quad.vrYaw = vr[3];
        }
    }
    // BL21: optional float 30 = own pose per eye, 31..44 = left / right (position, orientation).
    if (env->GetArrayLength(params) >= 45) {
        float e[15];
        env->GetFloatArrayRegion(params, 30, 15, e);
        bool valid = e[0] > 0.5f;
        for (int i = 1; i < 15; ++i) valid = valid && std::isfinite(e[i]);
        if (valid) {
            quad.eyePoses = true;
            for (int eye = 0; eye < 2; ++eye) {
                const float* v = e + 1 + eye * 7;
                quad.eyePose[eye].position = {v[0], v[1], v[2]};
                quad.eyePose[eye].orientation = {v[3], v[4], v[5], v[6]};
            }
        }
    }
    // P7.2: optional floats 45..48 = this is the film, glow mode, strength, gap (XrQuad.film / glow).
    if (env->GetArrayLength(params) >= 49) {
        float g[4];
        env->GetFloatArrayRegion(params, 45, 4, g);
        quad.film = g[0] > 0.5f;
        if (quad.film && (g[1] == 1.0f || g[1] == 2.0f) && g[2] > 0.0f && g[2] <= 1.0f && g[3] >= 0.0f && g[3] <= 5.0f) {
            quad.glowMode = static_cast<int32_t>(g[1]);
            quad.glowStrength = g[2];
            quad.glowGap = g[3];
        }
    }
    // P3.6: optional floats 49..51 = depth strength (XrQuad.depthRange): gain, share of infinity, near limit.
    if (env->GetArrayLength(params) >= 52) {
        float d[3];
        env->GetFloatArrayRegion(params, 49, 3, d);
        if (d[0] >= 0.0f && d[0] <= 2.0f && d[1] > 0.0f && d[1] < 1.0f && d[2] > 0.0f && d[2] <= 0.67f) {
            quad.rangeGain = d[0];
            quad.rangeFar = d[1];
            quad.rangeNear = d[2];
        }
    }
    // PQ3: optional float 55 = picture sharpness of the film (XrQuad.sharpen), < 0 = off.
    if (env->GetArrayLength(params) >= 56) {
        float sharpen = -1.0f;
        env->GetFloatArrayRegion(params, 55, 1, &sharpen);
        if (sharpen >= 0.0f && sharpen <= 4.0f) quad.sharpen = sharpen;
    }
    // P2.12: optional floats 52..54 = shape of a SOLID quad (XrQuad.solidShape), over something clickable, pressed.
    if (env->GetArrayLength(params) >= 55) {
        float s[3];
        env->GetFloatArrayRegion(params, 52, 3, s);
        if (s[0] == 1.0f || s[0] == 2.0f) {
            quad.solidShape = static_cast<int32_t>(s[0]);
            quad.solidState[0] = std::min(1.0f, std::max(0.0f, s[1]));
            quad.solidState[1] = std::min(1.0f, std::max(0.0f, s[2]));
        }
    }
    quad.content = static_cast<nuvioxr::QuadContent>(content);
    quad.textureId = textureId;
    quad.zOrder = zOrder;
    quad.visible = visible == JNI_TRUE;
    quad.contentWidth = contentWidth;
    quad.contentHeight = contentHeight;
    quad.layerFilter = layerFilter >= 0 && layerFilter <= 3 ? static_cast<nuvioxr::LayerFilter>(layerFilter)
                                                            : nuvioxr::LayerFilter::kSuperSampling;
    session->runner->scene().SetQuad(quad);
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeRemoveQuad(JNIEnv*, jclass, jlong handle, jint id) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->scene().RemoveQuad(id);
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeCreateExternalTexture(JNIEnv*, jclass, jlong handle,
                                                                                      jint id) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->CreateExternalTexture(id);
}

// Render thread only (inside onNativeFrame / onNativeTextureCreated).
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetExternalTextureFrame(JNIEnv* env, jclass,
                                                                                        jlong handle, jint id,
                                                                                        jfloatArray transform,
                                                                                        jlong timestampNs, jint eye) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr || transform == nullptr || env->GetArrayLength(transform) < 16) return;
    float m[16];
    env->GetFloatArrayRegion(transform, 0, 16, m);
    session->runner->SetExternalTextureFrame(id, m, timestampNs, eye);
}

// P4.3, render thread only (inside onNativeFrame): copy the eye now in texture id into its swapchain of every
// frame-sequential quad, before the next buffer of the pair is latched.
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeFlushExternalTextureEye(JNIEnv*, jclass, jlong handle,
                                                                                        jint id) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->FlushExternalTextureEye(id);
}

// P2.2, render thread only (inside onNativeFrame): colour parameters (ColorMath.uniforms, kColorParamCount floats).
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetExternalTextureColor(JNIEnv* env, jclass,
                                                                                        jlong handle, jint id,
                                                                                        jfloatArray params) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr || params == nullptr || env->GetArrayLength(params) < nuvioxr::kColorParamCount) return;
    float values[nuvioxr::kColorParamCount];
    env->GetFloatArrayRegion(params, 0, nuvioxr::kColorParamCount, values);
    session->runner->SetExternalTextureColor(id, values);
}

// P3.5, any thread: nearness map (width x height bytes, row 0 = picture bottom) of texture id; null / 0 size = remove.
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetExternalTextureDepth(JNIEnv* env, jclass,
                                                                                        jlong handle, jint id,
                                                                                        jint width, jint height,
                                                                                        jbyteArray nearness) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr) return;
    std::vector<uint8_t> data;
    if (nearness != nullptr && width > 0 && height > 0 && width <= 4096 && height <= 4096 &&
        env->GetArrayLength(nearness) >= width * height) {
        data.resize(static_cast<size_t>(width) * height);
        env->GetByteArrayRegion(nearness, 0, width * height, reinterpret_cast<jbyte*>(data.data()));
    } else {
        width = 0;
        height = 0;
    }
    session->runner->SetExternalTextureDepth(id, width, height, std::move(data));
}

// P3.5b, any thread: one-shot request for a width x height RGBA capture of texture id's next frame (ZD-3a).
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeRequestDepthCapture(JNIEnv*, jclass, jlong handle,
                                                                                    jint id, jint width,
                                                                                    jint height, jboolean restart) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->RequestDepthCapture(id, width, height, restart == JNI_TRUE);
}

// P3.5b, any thread: copies the newest capture of texture id (rows top-down, RGBA) into out when it is newer than
// lastSeq and out holds width * height * 4 bytes of the requested size; returns its sequence, else 0.
JNIEXPORT jlong JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeTakeDepthCapture(JNIEnv* env, jclass, jlong handle,
                                                                                 jint id, jlong lastSeq,
                                                                                 jbyteArray out) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr || out == nullptr) return 0;
    std::vector<uint8_t> data;
    int32_t width = 0, height = 0;
    const uint64_t seq = session->runner->TakeDepthCapture(id, static_cast<uint64_t>(lastSeq), data, width, height);
    if (seq == 0 || static_cast<size_t>(env->GetArrayLength(out)) != data.size()) return 0;
    env->SetByteArrayRegion(out, 0, static_cast<jsize>(data.size()), reinterpret_cast<const jbyte*>(data.data()));
    return static_cast<jlong>(seq);
}

// HF10: how long a producer of `surface` waits for a free buffer. In an app-owned SurfaceTexture queue a new frame
// replaces one still waiting (legacy buffer drop) unless this is positive; < 0 restores that. The function is exported by
// libnativewindow.so (API 30+) but not in the NDK headers, so it is looked up. False when missing or refused.
JNIEXPORT jboolean JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetDequeueTimeout(JNIEnv* env, jclass, jobject surface,
                                                                                       jlong timeoutNs) {
    using SetTimeout = int32_t (*)(ANativeWindow*, int64_t);
    static const auto setTimeout = [] {
        void* lib = dlopen("libnativewindow.so", RTLD_NOW);
        return lib != nullptr ? reinterpret_cast<SetTimeout>(dlsym(lib, "ANativeWindow_setDequeueTimeout")) : nullptr;
    }();
    ANativeWindow* window = setTimeout != nullptr ? ANativeWindow_fromSurface(env, surface) : nullptr;
    if (window == nullptr) return JNI_FALSE;
    const int32_t status = setTimeout(window, timeoutNs);
    ANativeWindow_release(window);
    return status == 0 ? JNI_TRUE : JNI_FALSE;
}

// P2.2 YUV diagnostic samples of a texture (QuadLayers::YuvSamples layout); empty array if none yet.
JNIEXPORT jfloatArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeGetYuvSamples(JNIEnv* env, jclass,
                                                                                     jlong handle, jint id) {
    NativeSession* session = FromHandle(handle);
    std::vector<float> samples;
    if (session != nullptr) samples = session->runner->YuvSamples(id);
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(samples.size()));
    if (out != nullptr && !samples.empty()) {
        env->SetFloatArrayRegion(out, 0, static_cast<jsize>(samples.size()), samples.data());
    }
    return out;
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetColorSpace(JNIEnv*, jclass, jlong handle,
                                                                              jint colorSpace) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->SetColorSpace(colorSpace);
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeRequestRefreshRate(JNIEnv*, jclass, jlong handle,
                                                                                   jfloat hz) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->RequestRefreshRate(hz);
}

JNIEXPORT jfloatArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeGetRefreshRates(JNIEnv* env, jclass,
                                                                                       jlong handle) {
    NativeSession* session = FromHandle(handle);
    std::vector<float> rates;
    if (session != nullptr) rates = session->runner->RefreshRates();
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(rates.size()));
    if (out != nullptr && !rates.empty()) env->SetFloatArrayRegion(out, 0, static_cast<jsize>(rates.size()), rates.data());
    return out;
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetPassthrough(JNIEnv*, jclass, jlong handle,
                                                                               jboolean enabled) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->SetPassthrough(enabled == JNI_TRUE);
}

// P7.1 surroundings: scene folder in assets/env, "" = none.
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetScene(JNIEnv* env, jclass, jlong handle,
                                                                         jstring name) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr || name == nullptr) return;
    const char* chars = env->GetStringUTFChars(name, nullptr);
    if (chars == nullptr) return;
    session->runner->SetScene(chars);
    env->ReleaseStringUTFChars(name, chars);
}

// Layout: com.nuvio.xr.runtime.SceneState.toFloats.
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetSceneState(JNIEnv* env, jclass, jlong handle,
                                                                              jfloatArray values) {
    constexpr jsize kCount = 10;
    NativeSession* session = FromHandle(handle);
    if (session == nullptr || env->GetArrayLength(values) != kCount) return;
    float v[kCount];
    env->GetFloatArrayRegion(values, 0, kCount, v);
    nuvioxr::XrEnvironment::State state;
    state.yawRad = v[0];
    state.paused = v[1];
    state.screen.visible = v[2] > 0.5f;
    state.filmCovers = v[3] > 0.5f;
    for (int i = 0; i < 3; ++i) state.screen.center[i] = v[4 + i];
    state.screen.width = v[7];
    state.screen.height = v[8];
    state.screen.curveRadius = v[9];
    session->runner->SetSceneState(state);
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetSceneQuality(JNIEnv*, jclass, jlong handle,
                                                                                jint samples, jfloat scale,
                                                                                jint foveation) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->SetSceneQuality({samples, scale, foveation});
}

JNIEXPORT jint JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeGetFeatures(JNIEnv*, jclass, jlong handle) {
    NativeSession* session = FromHandle(handle);
    return session != nullptr ? session->runner->Features() : 0;
}

// HF20 device stats: a heap shared_ptr, so queries need neither the session lock nor a live session.
JNIEXPORT jlong JNICALL Java_com_nuvio_xr_runtime_XrNative_nativePerfOpen(JNIEnv*, jclass, jlong handle) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr) return 0;
    return reinterpret_cast<jlong>(new std::shared_ptr<nuvioxr::PerfMetrics>(session->runner->perfMetrics()));
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativePerfClose(JNIEnv*, jclass, jlong perf) {
    delete reinterpret_cast<std::shared_ptr<nuvioxr::PerfMetrics>*>(perf);
}

JNIEXPORT jint JNICALL Java_com_nuvio_xr_runtime_XrNative_nativePerfSetEnabled(JNIEnv*, jclass, jlong perf,
                                                                               jboolean enabled) {
    return (*reinterpret_cast<std::shared_ptr<nuvioxr::PerfMetrics>*>(perf))->SetEnabled(enabled == JNI_TRUE);
}

JNIEXPORT jboolean JNICALL Java_com_nuvio_xr_runtime_XrNative_nativePerfQuery(JNIEnv* env, jclass, jlong perf,
                                                                              jfloatArray out) {
    constexpr int kCount = nuvioxr::PerfMetrics::kCounterCount;
    if (env->GetArrayLength(out) < kCount) return JNI_FALSE;
    float values[kCount];
    const bool ok = (*reinterpret_cast<std::shared_ptr<nuvioxr::PerfMetrics>*>(perf))->Query(values);
    env->SetFloatArrayRegion(out, 0, kCount, values);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// 6 longs per sample: displayTimeNs, periodNs, cpuNs, waitNs, layers, flags (FrameSample::kFlag*).
JNIEXPORT jlongArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeDrainFrameSamples(JNIEnv* env, jclass,
                                                                                        jlong handle) {
    NativeSession* session = FromHandle(handle);
    std::vector<nuvioxr::FrameSample> samples;
    if (session != nullptr) samples = session->runner->DrainFrameSamples();
    std::vector<jlong> flat;
    flat.reserve(samples.size() * 6);
    for (const auto& s : samples) {
        flat.push_back(s.displayTimeNs);
        flat.push_back(s.periodNs);
        flat.push_back(s.cpuNs);
        flat.push_back(s.waitNs);
        flat.push_back(s.layers);
        flat.push_back(s.flags);
    }
    jlongArray out = env->NewLongArray(static_cast<jsize>(flat.size()));
    if (out != nullptr && !flat.empty()) env->SetLongArrayRegion(out, 0, static_cast<jsize>(flat.size()), flat.data());
    return out;
}

// --- P2.0: compositor-layer path ---

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetRenderPath(JNIEnv*, jclass, jlong handle,
                                                                              jint path) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr) return;
    session->runner->SetRenderPath(path == static_cast<jint>(nuvioxr::RenderPath::kProjection)
                                           ? nuvioxr::RenderPath::kProjection
                                           : nuvioxr::RenderPath::kCompositorLayers);
}

// P2.0a: transparent border around each layer's content (edge anti-aliasing); on by default.
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetEdgeAa(JNIEnv*, jclass, jlong handle,
                                                                          jboolean enabled) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->SetEdgeAa(enabled == JNI_TRUE);
}

// kLayerStatFloats floats per layer: id, width, height, mipLevels, copies, texelsPerPixel, footprintPx, distanceM,
// settingsFlags, visible (1/0), borderPx, shape (0 quad, 1 cylinder P2.3, 2 sphere P5.1), frames, rangeGpuMs. Mirrored by com.nuvio.xr.runtime.XrLayerStats.fromNative.
JNIEXPORT jfloatArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeGetLayerStats(JNIEnv* env, jclass,
                                                                                     jlong handle) {
    constexpr int kLayerStatFloats = 14;
    NativeSession* session = FromHandle(handle);
    std::vector<nuvioxr::LayerStats> stats;
    if (session != nullptr) stats = session->runner->LayerStatsSnapshot();
    std::vector<float> flat;
    flat.reserve(stats.size() * kLayerStatFloats);
    for (const auto& s : stats) {
        flat.push_back(static_cast<float>(s.id));
        flat.push_back(static_cast<float>(s.width));
        flat.push_back(static_cast<float>(s.height));
        flat.push_back(static_cast<float>(s.mipLevels));
        flat.push_back(static_cast<float>(s.copies));
        flat.push_back(s.texelsPerPixel);
        flat.push_back(s.footprintPx);
        flat.push_back(s.distanceM);
        flat.push_back(static_cast<float>(s.settingsFlags));
        flat.push_back(s.visible ? 1.0f : 0.0f);
        flat.push_back(static_cast<float>(s.borderPx));
        flat.push_back(s.sphere ? 2.0f : s.cylinder ? 1.0f : 0.0f);
        flat.push_back(static_cast<float>(s.frames));
        flat.push_back(s.rangeGpuMs);
    }
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(flat.size()));
    if (out != nullptr && !flat.empty()) env->SetFloatArrayRegion(out, 0, static_cast<jsize>(flat.size()), flat.data());
    return out;
}

// --- P2.1: render core ---

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetMultiview(JNIEnv*, jclass, jlong handle,
                                                                             jboolean enabled) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->SetMultiview(enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetFoveation(JNIEnv*, jclass, jlong handle,
                                                                             jint level, jboolean dynamic,
                                                                             jfloat verticalOffsetDeg) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->SetFoveation(level, dynamic == JNI_TRUE, verticalOffsetDeg);
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeSetCpuPerfLevel(JNIEnv*, jclass, jlong handle,
                                                                                jint level) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->SetCpuPerfLevel(level);
}

// Render thread only (inside onNativeFrame, after the SurfaceTexture was released).
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeDeleteExternalTexture(JNIEnv*, jclass, jlong handle,
                                                                                      jint id) {
    NativeSession* session = FromHandle(handle);
    if (session != nullptr) session->runner->DeleteExternalTexture(id);
}

// multiviewActive, eyeWidth, eyeHeight, eyeSwapchains, foveationLevel, foveationResult, recoveries
// (layout: XrImmersiveSession.RenderInfo.fromNative).
JNIEXPORT jintArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeGetRenderInfo(JNIEnv* env, jclass,
                                                                                   jlong handle) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr) return nullptr;
    const nuvioxr::RenderInfo info = session->runner->GetRenderInfo();
    const jint values[] = {info.multiviewActive ? 1 : 0, info.eyeWidth, info.eyeHeight, info.eyeSwapchains,
                           info.foveationLevel, info.foveationResult, info.recoveries, info.colorSpaceNative,
                           info.colorSpaceSet, info.colorSpaceResult};
    const jsize count = static_cast<jsize>(sizeof(values) / sizeof(values[0]));
    jintArray out = env->NewIntArray(count);
    if (out != nullptr) env->SetIntArrayRegion(out, 0, count, values);
    return out;
}

// Process-wide GL / OpenXR object counts (resource_counters.h), in the order of XrImmersiveSession.RESOURCE_NAMES.
JNIEXPORT jintArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeGetResourceCounts(JNIEnv* env, jclass) {
    const nuvioxr::ResourceCounters& r = nuvioxr::Resources();
    const jint values[] = {r.glTextures.load(), r.glFramebuffers.load(), r.glPrograms.load(), r.glBuffers.load(),
                           r.glVertexArrays.load(), r.xrSwapchains.load(), r.xrSpaces.load(), r.xrSessions.load(),
                           r.xrInstances.load()};
    const jsize count = static_cast<jsize>(sizeof(values) / sizeof(values[0]));
    jintArray out = env->NewIntArray(count);
    if (out != nullptr) env->SetIntArrayRegion(out, 0, count, values);
    return out;
}

}  // extern "C"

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
        // P0.6 callbacks (optional: a missing one is skipped).
        onFrame_ = env->GetMethodID(cls, "onNativeFrame", "(JJJI[F)V");
        if (ClearPending(env, "onNativeFrame")) onFrame_ = nullptr;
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

    // Input layout per hand (kHandFloats): active, poseValid, px, py, pz, qx, qy, qz, qw, trigger.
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
        }
        env->SetFloatArrayRegion(input_, 0, kInputFloats, values);
        const jint flags = (frame.shouldRender ? 1 : 0) | (frame.focused ? 2 : 0);
        env->CallVoidMethod(target_, onFrame_, static_cast<jlong>(frame.frameIndex),
                            static_cast<jlong>(frame.predictedDisplayMonotonicNs),
                            static_cast<jlong>(frame.displayPeriodNs), flags, input_);
        ClearException(env);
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
    static void ClearException(JNIEnv* env) {
        if (env->ExceptionCheck()) {
            XR_LOGE("exception in Kotlin callback");
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }

    static constexpr int kHandFloats = 10;
    static constexpr int kInputFloats = kHandFloats * nuvioxr::ControllerInput::kHands;

    jobject target_ = nullptr;
    jfloatArray input_ = nullptr;
    jmethodID onStateChanged_ = nullptr;
    jmethodID onSessionEnded_ = nullptr;
    jmethodID onFrame_ = nullptr;
    jmethodID onTextureCreated_ = nullptr;
    jmethodID onRateRequested_ = nullptr;
    jmethodID onRateChanged_ = nullptr;
    jmethodID onPassthrough_ = nullptr;
    jmethodID onProfiles_ = nullptr;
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

// --- P0.6: scene, external textures, refresh rate, passthrough, frame timing ---

// params: px, py, pz, qx, qy, qz, qw, width, height, r, g, b, a (13 floats).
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
                                                                                        jlong timestampNs) {
    NativeSession* session = FromHandle(handle);
    if (session == nullptr || transform == nullptr || env->GetArrayLength(transform) < 16) return;
    float m[16];
    env->GetFloatArrayRegion(transform, 0, 16, m);
    session->runner->SetExternalTextureFrame(id, m, timestampNs);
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

JNIEXPORT jint JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeGetFeatures(JNIEnv*, jclass, jlong handle) {
    NativeSession* session = FromHandle(handle);
    return session != nullptr ? session->runner->Features() : 0;
}

// 5 longs per sample: displayTimeNs, periodNs, cpuNs, waitNs, layers.
JNIEXPORT jlongArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeDrainFrameSamples(JNIEnv* env, jclass,
                                                                                        jlong handle) {
    NativeSession* session = FromHandle(handle);
    std::vector<nuvioxr::FrameSample> samples;
    if (session != nullptr) samples = session->runner->DrainFrameSamples();
    std::vector<jlong> flat;
    flat.reserve(samples.size() * 5);
    for (const auto& s : samples) {
        flat.push_back(s.displayTimeNs);
        flat.push_back(s.periodNs);
        flat.push_back(s.cpuNs);
        flat.push_back(s.waitNs);
        flat.push_back(s.layers);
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

// kLayerStatFloats floats per layer: id, width, height, mipLevels, copies, texelsPerPixel, footprintPx, distanceM,
// settingsFlags, visible (1/0). Mirrored by com.nuvio.xr.runtime.XrLayerStats.fromNative.
JNIEXPORT jfloatArray JNICALL Java_com_nuvio_xr_runtime_XrNative_nativeGetLayerStats(JNIEnv* env, jclass,
                                                                                     jlong handle) {
    constexpr int kLayerStatFloats = 10;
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
    }
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(flat.size()));
    if (out != nullptr && !flat.empty()) env->SetFloatArrayRegion(out, 0, static_cast<jsize>(flat.size()), flat.data());
    return out;
}

}  // extern "C"

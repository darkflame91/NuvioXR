// P3.5b ZipDepth inference (notes:ARCHITECTURE-render-zipdepth ZD-3b) through the ONNX Runtime C API.
//
// No link-time dependency: libonnxruntime.so (1.28.2, shipped by the app's sherpa-onnx AAR for Audio Sync) is
// dlopen()ed and the API table taken from OrtGetApiBase(). The header (onnxruntime_c_api.h, MIT) is downloaded at build
// time with a SHA-256 pin (xr-runtime/build.gradle.kts, ortHeaders). The model is a static-shape ONNX
// (1x3xHxW RGB in [0, 1] -> 1x1xHxW relative inverse depth) read from the APK assets.
// Threading: one engine is owned by one Kotlin worker thread (create, run and destroy on it); nothing here is shared.
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <dlfcn.h>
#include <jni.h>
#include <sched.h>

#include <chrono>
#include <cstring>
#include <string>
#include <vector>

#include "onnxruntime_c_api.h"
#include "xr_common.h"

namespace {

struct ZipDepthEngine {
    const OrtApi* api = nullptr;
    OrtEnv* env = nullptr;
    OrtSessionOptions* options = nullptr;
    OrtSession* session = nullptr;
    OrtMemoryInfo* memory = nullptr;
    OrtValue* input = nullptr;
    OrtValue* output = nullptr;
    std::vector<float> inputData;
    std::vector<float> outputData;
    std::string inputName;
    std::string outputName;
    int64_t height = 0;
    int64_t width = 0;
    std::string provider;
};

const OrtApi* LoadApi() {
    static const OrtApi* api = [] () -> const OrtApi* {
        // Never dlclose()d: the library stays loaded for the process (Audio Sync may use it too).
        void* lib = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
        if (lib == nullptr) {
            XR_LOGE("zipdepth: dlopen(libonnxruntime.so) failed: %s", dlerror());
            return nullptr;
        }
        using GetApiBase = const OrtApiBase* (*)();
        auto getBase = reinterpret_cast<GetApiBase>(dlsym(lib, "OrtGetApiBase"));
        if (getBase == nullptr || getBase() == nullptr) {
            XR_LOGE("zipdepth: OrtGetApiBase missing");
            return nullptr;
        }
        const OrtApiBase* base = getBase();
        const OrtApi* table = base->GetApi(ORT_API_VERSION);
        XR_LOGI("zipdepth: onnxruntime %s, API %d %s", base->GetVersionString(), ORT_API_VERSION,
                table != nullptr ? "ok" : "unavailable");
        return table;
    }();
    return api;
}

// Consumes status; true when it was OK. Logs the error with what.
bool Ok(const OrtApi* api, OrtStatus* status, const char* what) {
    if (status == nullptr) return true;
    XR_LOGE("zipdepth: %s failed: %s", what, api->GetErrorMessage(status));
    api->ReleaseStatus(status);
    return false;
}

void Destroy(ZipDepthEngine* e) {
    if (e == nullptr) return;
    if (e->api != nullptr) {
        if (e->input != nullptr) e->api->ReleaseValue(e->input);
        if (e->output != nullptr) e->api->ReleaseValue(e->output);
        if (e->memory != nullptr) e->api->ReleaseMemoryInfo(e->memory);
        if (e->session != nullptr) e->api->ReleaseSession(e->session);
        if (e->options != nullptr) e->api->ReleaseSessionOptions(e->options);
        if (e->env != nullptr) e->api->ReleaseEnv(e->env);
    }
    delete e;
}

// Returns the tensor dims of input (true) or output (false) index 0.
std::vector<int64_t> Dims(const OrtApi* api, OrtSession* session, bool input) {
    std::vector<int64_t> dims;
    OrtTypeInfo* info = nullptr;
    if (!Ok(api, input ? api->SessionGetInputTypeInfo(session, 0, &info) : api->SessionGetOutputTypeInfo(session, 0, &info),
            "type info")) {
        return dims;
    }
    const OrtTensorTypeAndShapeInfo* tensor = nullptr;
    size_t count = 0;
    if (Ok(api, api->CastTypeInfoToTensorInfo(info, &tensor), "tensor info") && tensor != nullptr &&
        Ok(api, api->GetDimensionsCount(tensor, &count), "dims count")) {
        dims.resize(count);
        if (!Ok(api, api->GetDimensions(tensor, dims.data(), count), "dims")) dims.clear();
    }
    api->ReleaseTypeInfo(info);
    return dims;
}

std::string Name(const OrtApi* api, OrtSession* session, bool input) {
    OrtAllocator* allocator = nullptr;
    if (!Ok(api, api->GetAllocatorWithDefaultOptions(&allocator), "allocator")) return {};
    char* name = nullptr;
    if (!Ok(api, input ? api->SessionGetInputName(session, 0, allocator, &name)
                       : api->SessionGetOutputName(session, 0, allocator, &name), "name")) {
        return {};
    }
    std::string result(name);
    Ok(api, api->AllocatorFree(allocator, name), "AllocatorFree");
    return result;
}

// BL52, for measuring: limits the calling thread to the CPUs in mask (threads it creates later inherit that); 0 = all
// again. The kernel only grants CPUs that this app may use.
void SetCpus(uint64_t mask) {
    static thread_local bool limited = false;
    if (mask == 0 && !limited) return;
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int cpu = 0; cpu < 64; cpu++) {
        if (mask == 0 || ((mask >> cpu) & 1) != 0) CPU_SET(cpu, &set);
    }
    limited = sched_setaffinity(0, sizeof(set), &set) == 0 && mask != 0;
    uint64_t now = 0;
    if (sched_getaffinity(0, sizeof(set), &set) == 0) {
        for (int cpu = 0; cpu < 64; cpu++) now |= CPU_ISSET(cpu, &set) ? uint64_t{1} << cpu : 0;
    }
    XR_LOGI("zipdepth: CPUs asked 0x%llx, now 0x%llx", static_cast<unsigned long long>(mask),
            static_cast<unsigned long long>(now));
}

OrtSession* CreateSession(ZipDepthEngine* e, const void* model, size_t size, int threads, bool xnnpack, bool spin) {
    const OrtApi* api = e->api;
    if (e->options != nullptr) api->ReleaseSessionOptions(e->options);
    e->options = nullptr;
    if (!Ok(api, api->CreateSessionOptions(&e->options), "CreateSessionOptions")) return nullptr;
    // The shipped library has no XNNPACK (Create falls back to the CPU provider). With it: XNNPACK runs its own pool (intra_op_num_threads below); ORT's pool then only needs the calling thread.
    // No spinning by default: idle pool threads must not burn the cores the decoder and the compositor need.
    Ok(api, api->SetIntraOpNumThreads(e->options, xnnpack ? 1 : threads), "SetIntraOpNumThreads");
    Ok(api, api->SetInterOpNumThreads(e->options, 1), "SetInterOpNumThreads");
    Ok(api, api->SetSessionGraphOptimizationLevel(e->options, ORT_ENABLE_ALL), "optimization level");
    Ok(api, api->AddSessionConfigEntry(e->options, "session.intra_op.allow_spinning", spin ? "1" : "0"), "spinning");
    Ok(api, api->AddSessionConfigEntry(e->options, "session.inter_op.allow_spinning", "0"), "spinning");
    if (xnnpack) {
        const std::string count = std::to_string(threads);
        const char* keys[] = {"intra_op_num_threads"};
        const char* values[] = {count.c_str()};
        if (!Ok(api, api->SessionOptionsAppendExecutionProvider(e->options, "XNNPACK", keys, values, 1), "XNNPACK EP")) {
            return nullptr;
        }
    }
    OrtSession* session = nullptr;
    if (!Ok(api, api->CreateSessionFromArray(e->env, model, size, e->options, &session), "CreateSessionFromArray")) {
        return nullptr;
    }
    return session;
}

ZipDepthEngine* Create(const void* model, size_t size, int threads, bool xnnpack, bool spin) {
    const OrtApi* api = LoadApi();
    if (api == nullptr) return nullptr;
    auto* e = new ZipDepthEngine();
    e->api = api;
    if (!Ok(api, api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "nuvio-zipdepth", &e->env), "CreateEnv")) {
        Destroy(e);
        return nullptr;
    }
    e->session = xnnpack ? CreateSession(e, model, size, threads, true, spin) : nullptr;
    e->provider = "XNNPACK";
    if (e->session == nullptr) {
        e->session = CreateSession(e, model, size, threads, false, spin);
        e->provider = "CPU";
    }
    if (e->session == nullptr) {
        Destroy(e);
        return nullptr;
    }
    const std::vector<int64_t> in = Dims(api, e->session, true);
    const std::vector<int64_t> out = Dims(api, e->session, false);
    int64_t outCount = 1;
    for (int64_t d : out) outCount *= d;
    if (in.size() != 4 || in[0] != 1 || in[1] != 3 || in[2] <= 0 || in[3] <= 0 || outCount != in[2] * in[3]) {
        XR_LOGE("zipdepth: unexpected model shape (input rank %zu, output %lld values)", in.size(),
                static_cast<long long>(outCount));
        Destroy(e);
        return nullptr;
    }
    e->height = in[2];
    e->width = in[3];
    e->inputName = Name(api, e->session, true);
    e->outputName = Name(api, e->session, false);
    e->inputData.assign(static_cast<size_t>(3 * e->height * e->width), 0.0f);
    e->outputData.assign(static_cast<size_t>(outCount), 0.0f);
    bool ok = !e->inputName.empty() && !e->outputName.empty() &&
              Ok(api, api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &e->memory), "memory info") &&
              Ok(api, api->CreateTensorWithDataAsOrtValue(e->memory, e->inputData.data(),
                                                          e->inputData.size() * sizeof(float), in.data(), in.size(),
                                                          ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &e->input), "input") &&
              Ok(api, api->CreateTensorWithDataAsOrtValue(e->memory, e->outputData.data(),
                                                          e->outputData.size() * sizeof(float), out.data(), out.size(),
                                                          ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &e->output), "output");
    if (!ok) {
        Destroy(e);
        return nullptr;
    }
    XR_LOGI("zipdepth: session ready (%s, %d threads, %lldx%lld)", e->provider.c_str(), threads,
            static_cast<long long>(e->width), static_cast<long long>(e->height));
    return e;
}

}  // namespace

extern "C" {

// Loads assetPath from the APK and creates the session; 0 on any failure (logged).
JNIEXPORT jlong JNICALL Java_com_nuvio_xr_runtime_depth_ZipDepthNative_nativeCreate(JNIEnv* env, jclass,
                                                                                   jobject assetManager,
                                                                                   jstring assetPath, jint threads,
                                                                                   jboolean xnnpack, jlong cpuMask,
                                                                                   jboolean spin) {
    AAssetManager* manager = assetManager != nullptr ? AAssetManager_fromJava(env, assetManager) : nullptr;
    if (manager == nullptr || assetPath == nullptr) return 0;
    const char* path = env->GetStringUTFChars(assetPath, nullptr);
    AAsset* asset = AAssetManager_open(manager, path, AASSET_MODE_BUFFER);
    if (asset == nullptr) XR_LOGE("zipdepth: asset %s missing", path);
    env->ReleaseStringUTFChars(assetPath, path);
    if (asset == nullptr) return 0;
    SetCpus(static_cast<uint64_t>(cpuMask));
    const void* data = AAsset_getBuffer(asset);
    const auto size = static_cast<size_t>(AAsset_getLength64(asset));
    ZipDepthEngine* engine = data != nullptr ? Create(data, size, threads > 0 ? threads : 2, xnnpack, spin) : nullptr;
    AAsset_close(asset);  // ORT parsed the model into its own graph
    return reinterpret_cast<jlong>(engine);
}

// {height, width} of the model input.
JNIEXPORT jintArray JNICALL Java_com_nuvio_xr_runtime_depth_ZipDepthNative_nativeInputSize(JNIEnv* env, jclass,
                                                                                          jlong handle) {
    auto* e = reinterpret_cast<ZipDepthEngine*>(handle);
    if (e == nullptr) return nullptr;
    const jint values[2] = {static_cast<jint>(e->height), static_cast<jint>(e->width)};
    jintArray result = env->NewIntArray(2);
    if (result != nullptr) env->SetIntArrayRegion(result, 0, 2, values);
    return result;
}

JNIEXPORT jstring JNICALL Java_com_nuvio_xr_runtime_depth_ZipDepthNative_nativeProvider(JNIEnv* env, jclass,
                                                                                       jlong handle) {
    auto* e = reinterpret_cast<ZipDepthEngine*>(handle);
    return env->NewStringUTF(e != nullptr ? e->provider.c_str() : "");
}

// input: 3 x H x W planar RGB in [0, 1]; output: H x W relative inverse depth. Returns the Run time in microseconds,
// or -1 on failure.
JNIEXPORT jlong JNICALL Java_com_nuvio_xr_runtime_depth_ZipDepthNative_nativeRun(JNIEnv* env, jclass, jlong handle,
                                                                                jfloatArray input,
                                                                                jfloatArray output) {
    auto* e = reinterpret_cast<ZipDepthEngine*>(handle);
    if (e == nullptr || input == nullptr || output == nullptr ||
        static_cast<size_t>(env->GetArrayLength(input)) != e->inputData.size() ||
        static_cast<size_t>(env->GetArrayLength(output)) != e->outputData.size()) {
        return -1;
    }
    env->GetFloatArrayRegion(input, 0, static_cast<jsize>(e->inputData.size()), e->inputData.data());
    const char* inName = e->inputName.c_str();
    const char* outName = e->outputName.c_str();
    const auto start = std::chrono::steady_clock::now();
    OrtValue* outputs[1] = {e->output};
    if (!Ok(e->api, e->api->Run(e->session, nullptr, &inName, &e->input, 1, &outName, 1, outputs), "Run")) return -1;
    const auto micros =
            std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - start).count();
    env->SetFloatArrayRegion(output, 0, static_cast<jsize>(e->outputData.size()), e->outputData.data());
    return static_cast<jlong>(micros);
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_depth_ZipDepthNative_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    Destroy(reinterpret_cast<ZipDepthEngine*>(handle));
}

}  // extern "C"

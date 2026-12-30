// JNI of com.nuvio.xr.runtime.av1.Av1Native. Its own library: it is also needed where OpenXR was never started.

#include <android/hardware_buffer.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <jni.h>

#include <vector>

#include "av1_decoder.h"

using nuvio::av1::Decoder;
using nuvio::av1::Frame;

namespace {

Decoder* ToDecoder(jlong handle) { return reinterpret_cast<Decoder*>(handle); }
Frame* ToFrame(jlong handle) { return reinterpret_cast<Frame*>(handle); }

// The head of the platform's ANativeWindow (system/window.h), which every graphics driver is built against. The NDK has
// no function for the two operations below. Checked by its magic number and size before use.
struct NativeWindow {
    int magic;
    int version;  // the size of the struct
    void* reserved[4];
    void* references[2];
    uint32_t flags;
    int swapIntervals[2];
    float dpi[2];
    intptr_t oem[4];
    void* functions[5];
    int (*perform)(ANativeWindow*, int operation, ...);
    void* moreFunctions[4];
};
constexpr int kWindowMagic = '_' << 24 | 'w' << 16 | 'n' << 8 | 'd';
constexpr int kSetBufferCount = 4;
constexpr int kSetBuffersTimestamp = 7;
constexpr int kApiDisconnect = 14;
constexpr int kApiCpu = 2;
constexpr size_t kBuffers = 5;

template <typename T>
bool Perform(ANativeWindow* window, int operation, T argument) {
    const auto* w = reinterpret_cast<const NativeWindow*>(window);
    if (w->magic != kWindowMagic || w->version != static_cast<int>(sizeof(NativeWindow))) return false;
    return w->perform(window, operation, argument) == 0;
}

ANativeWindow* ToWindow(jlong handle) { return reinterpret_cast<ANativeWindow*>(handle); }

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeUnavailable(JNIEnv* env, jclass) {
    const char* reason = nuvio::av1::Unavailable();
    return reason == nullptr ? nullptr : env->NewStringUTF(reason);
}

JNIEXPORT jlong JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeOpen(JNIEnv*, jclass, jint threads) {
    return reinterpret_cast<jlong>(Decoder::Open(threads).release());
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeClose(JNIEnv*, jclass, jlong decoder) {
    delete ToDecoder(decoder);
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeFlush(JNIEnv*, jclass, jlong decoder) {
    ToDecoder(decoder)->Flush();
}

// data: a direct buffer, read from its start; null = the end of the stream.
JNIEXPORT jint JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeSend(JNIEnv* env, jclass, jlong decoder, jbyteArray prefix,
                                                                          jobject data, jint size, jlong pts) {
    if (data == nullptr) return ToDecoder(decoder)->SendEnd();
    const auto* bytes = static_cast<const uint8_t*>(env->GetDirectBufferAddress(data));
    if (bytes == nullptr || size < 0 || size > env->GetDirectBufferCapacity(data)) return Decoder::kError;
    std::vector<uint8_t> front;
    if (prefix != nullptr) {
        front.resize(static_cast<size_t>(env->GetArrayLength(prefix)));
        env->GetByteArrayRegion(prefix, 0, static_cast<jsize>(front.size()), reinterpret_cast<jbyte*>(front.data()));
    }
    return ToDecoder(decoder)->Send(front.data(), front.size(), bytes, static_cast<size_t>(size), pts);
}

// info: frame handle, pts, width, height, bits, primaries, transfer, matrix, full range, 4:2:0 or mono.
JNIEXPORT jint JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeReceive(JNIEnv* env, jclass, jlong decoder, jlongArray info) {
    std::unique_ptr<Frame> frame;
    const Decoder::Result result = ToDecoder(decoder)->Receive(&frame);
    if (result != Decoder::kOk) return result;
    nuvio::av1::Picture picture{};
    if (!frame->Describe(&picture)) return Decoder::kError;
    const jlong values[10] = {
        reinterpret_cast<jlong>(frame.get()), frame->Pts(), picture.width, picture.height, picture.bits,
        frame->Primaries(), frame->Transfer(), frame->Matrix(), frame->FullRange() ? 1 : 0,
        picture.CanHalve() ? 1 : 0,
    };
    env->SetLongArrayRegion(info, 0, 10, values);
    if (env->ExceptionCheck()) return Decoder::kError;
    frame.release();
    return Decoder::kOk;
}

JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeFreeFrame(JNIEnv*, jclass, jlong frame) {
    delete ToFrame(frame);
}

// The surface as a target for frames of this size; 0 on failure. The picture is scaled to the surface.
JNIEXPORT jlong JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeOpenWindow(JNIEnv* env, jclass, jobject surface, jint width,
                                                                                 jint height, jboolean tenBit, jint dataSpace) {
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) return 0;
    const int format = tenBit ? AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM : AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM;
    if (ANativeWindow_setBuffersGeometry(window, width, height, format) != 0) {
        ANativeWindow_release(window);
        return 0;
    }
    using SetDataSpace = int32_t (*)(ANativeWindow*, int32_t);  // API 28
    void* lib = dlopen("libnativewindow.so", RTLD_NOW);
    const auto setDataSpace = lib != nullptr ? reinterpret_cast<SetDataSpace>(dlsym(lib, "ANativeWindow_setBuffersDataSpace")) : nullptr;
    if (setDataSpace != nullptr) setDataSpace(window, dataSpace);
    // One is shown, up to three wait for their time (at 60 pictures per second), one is written.
    Perform(window, kSetBufferCount, kBuffers);
    return reinterpret_cast<jlong>(window);
}

// Also lets another producer (MediaCodec, OpenGL) connect to the surface.
JNIEXPORT void JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeCloseWindow(JNIEnv*, jclass, jlong handle) {
    ANativeWindow* window = ToWindow(handle);
    Perform(window, kApiDisconnect, kApiCpu);
    ANativeWindow_setBuffersGeometry(window, 0, 0, 0);
    ANativeWindow_release(window);
}

// Writes the frame into the surface's next buffer, to be shown at timestampNs. 0 done, 1 no buffer, 2 a wrong one.
JNIEXPORT jint JNICALL Java_com_nuvio_xr_runtime_av1_Av1Native_nativeDraw(JNIEnv*, jclass, jlong handle, jlong frame, jint matrix,
                                                                          jboolean fullRange, jint tone, jlong timestampNs) {
    ANativeWindow* window = ToWindow(handle);
    nuvio::av1::Picture picture{};
    if (!ToFrame(frame)->Describe(&picture)) return 2;
    ANativeWindow_Buffer buffer{};
    if (ANativeWindow_lock(window, &buffer, nullptr) != 0) return 1;
    const bool ten = buffer.format == AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM;
    const bool eight = buffer.format == AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM || buffer.format == AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    const auto output = ten ? nuvio::av1::Output::kRgb10 : nuvio::av1::Output::kRgb8;
    const auto toneMode = static_cast<nuvio::av1::Tone>(tone);
    const auto holds = [&](int width, int height) { return buffer.width >= width && buffer.height >= height; };
    // openWindow() was given the full size or half of it.
    const bool whole = holds(picture.width, picture.height);
    const bool fits = (ten || eight) && buffer.bits != nullptr &&
                      (whole || (picture.CanHalve() && holds(picture.width / 2, picture.height / 2)));
    if (fits) {
        const auto convert = whole ? nuvio::av1::ConvertRows : nuvio::av1::ConvertHalf;
        convert(picture, matrix, fullRange == JNI_TRUE, output, toneMode, static_cast<uint8_t*>(buffer.bits), buffer.stride * 4);
    }
    Perform(window, kSetBuffersTimestamp, static_cast<int64_t>(timestampNs));
    if (ANativeWindow_unlockAndPost(window) != 0) return 1;
    return fits ? 0 : 2;
}

}  // extern "C"

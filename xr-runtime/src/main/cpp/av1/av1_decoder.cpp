#include "av1_decoder.h"

#include <dlfcn.h>

#include <cerrno>
#include <climits>
#include <cstddef>
#include <cstring>

// Set by the desktop test; on Android the names in the APK.
#ifndef NUVIO_AVCODEC
#define NUVIO_AVCODEC "libavcodec.so"
#define NUVIO_AVUTIL "libavutil.so"
#endif

namespace nuvio::av1 {
namespace {

// The parts of FFmpeg's public ABI used here, for exactly these major versions: within one, FFmpeg keeps the place of
// the public fields. Load() also checks them against what av_frame_alloc() and av_packet_alloc() fill in.
constexpr unsigned kCodecMajor = 63;
constexpr unsigned kUtilMajor = 61;

struct AvPacket {
    void* buf;
    int64_t pts;
    int64_t dts;
    uint8_t* data;
    int size;
};

struct AvFrame {
    uint8_t* data[8];
    int linesize[8];
    uint8_t** extendedData;
    int width, height;
    int nbSamples;
    int format;
    int pictType;
    int sampleAspect[2];
    int64_t pts;
    int64_t pktDts;
    int timeBase[2];
    int quality;
    void* opaque;
    int repeatPict;
    int sampleRate;
    void* buf[8];
    void** extendedBuf;
    int nbExtendedBuf;
    void** sideData;
    int nbSideData;
    int flags;
    int colorRange, colorPrimaries, colorTransfer, colorSpace;
};
static_assert(offsetof(AvPacket, data) == 24 && offsetof(AvPacket, size) == 32);
static_assert(offsetof(AvFrame, format) == 116 && offsetof(AvFrame, pts) == 136 && offsetof(AvFrame, colorRange) == 280 &&
              offsetof(AvFrame, colorSpace) == 292);

constexpr int64_t kNoPts = INT64_MIN;
constexpr int kErrorEof = -('E' | 'O' << 8 | 'F' << 16 | ' ' << 24);
constexpr int kErrorAgain = -EAGAIN;
constexpr int kRangeFull = 2;

struct Api {
    unsigned (*avcodec_version)();
    const void* (*avcodec_find_decoder_by_name)(const char*);
    void* (*avcodec_alloc_context3)(const void*);
    int (*avcodec_open2)(void*, const void*, void**);
    void (*avcodec_free_context)(void**);
    int (*avcodec_send_packet)(void*, const AvPacket*);
    int (*avcodec_receive_frame)(void*, AvFrame*);
    void (*avcodec_flush_buffers)(void*);
    AvPacket* (*av_packet_alloc)();
    void (*av_packet_free)(AvPacket**);
    int (*av_new_packet)(AvPacket*, int);
    void (*av_packet_unref)(AvPacket*);
    unsigned (*avutil_version)();
    AvFrame* (*av_frame_alloc)();
    void (*av_frame_free)(AvFrame**);
    int (*av_opt_set_int)(void*, const char*, int64_t, int);
    const char* (*av_get_pix_fmt_name)(int);
    const void* codec;
};

Api api{};

template <typename F>
bool Find(void* lib, const char* name, F* out) {
    *out = reinterpret_cast<F>(dlsym(lib, name));
    return *out != nullptr;
}

const char* Load() {
    void* util = dlopen(NUVIO_AVUTIL, RTLD_NOW | RTLD_LOCAL);
    void* codec = dlopen(NUVIO_AVCODEC, RTLD_NOW | RTLD_LOCAL);
    if (util == nullptr || codec == nullptr) return "no libavcodec";
#define NUVIO_FIND(lib, name) \
    if (!Find(lib, #name, &api.name)) return "libavcodec without " #name
    NUVIO_FIND(codec, avcodec_version);
    NUVIO_FIND(util, avutil_version);
    if (api.avcodec_version() >> 16 != kCodecMajor || api.avutil_version() >> 16 != kUtilMajor) return "another libavcodec version";
    NUVIO_FIND(codec, avcodec_find_decoder_by_name);
    NUVIO_FIND(codec, avcodec_alloc_context3);
    NUVIO_FIND(codec, avcodec_open2);
    NUVIO_FIND(codec, avcodec_free_context);
    NUVIO_FIND(codec, avcodec_send_packet);
    NUVIO_FIND(codec, avcodec_receive_frame);
    NUVIO_FIND(codec, avcodec_flush_buffers);
    NUVIO_FIND(codec, av_packet_alloc);
    NUVIO_FIND(codec, av_packet_free);
    NUVIO_FIND(codec, av_new_packet);
    NUVIO_FIND(codec, av_packet_unref);
    NUVIO_FIND(util, av_frame_alloc);
    NUVIO_FIND(util, av_frame_free);
    NUVIO_FIND(util, av_opt_set_int);
    NUVIO_FIND(util, av_get_pix_fmt_name);
#undef NUVIO_FIND
    api.codec = api.avcodec_find_decoder_by_name("libdav1d");
    if (api.codec == nullptr) return "libavcodec without dav1d";
    // Unset fields have values other than zero: a layout that differs shows here.
    AvFrame* frame = api.av_frame_alloc();
    const bool frameFits = frame != nullptr && frame->format == -1 && frame->pts == kNoPts && frame->pktDts == kNoPts &&
                           frame->colorPrimaries == 2 && frame->colorTransfer == 2 && frame->colorSpace == 2;
    if (frame != nullptr) api.av_frame_free(&frame);
    AvPacket* packet = api.av_packet_alloc();
    bool packetFits = packet != nullptr && packet->pts == kNoPts && packet->dts == kNoPts;
    if (packetFits && api.av_new_packet(packet, 123) == 0) packetFits = packet->size == 123 && packet->data != nullptr;
    if (packet != nullptr) api.av_packet_free(&packet);
    return frameFits && packetFits ? nullptr : "libavcodec with another layout";
}

AvFrame* Av(void* frame) { return static_cast<AvFrame*>(frame); }

}  // namespace

const char* Unavailable() {
    static const char* const reason = Load();
    return reason;
}

Frame::~Frame() {
    AvFrame* frame = Av(frame_);
    api.av_frame_free(&frame);
}

int64_t Frame::Pts() const { return Av(frame_)->pts; }
int Frame::Primaries() const { return Av(frame_)->colorPrimaries; }
int Frame::Transfer() const { return Av(frame_)->colorTransfer; }
int Frame::Matrix() const { return Av(frame_)->colorSpace; }
bool Frame::FullRange() const { return Av(frame_)->colorRange == kRangeFull; }

bool Frame::Describe(Picture* out) const {
    const AvFrame* frame = Av(frame_);
    // By name, as the numbers of the pixel formats belong to FFmpeg's build.
    const char* name = api.av_get_pix_fmt_name(frame->format);
    if (name == nullptr) return false;
    Picture p{};
    if (strncmp(name, "gray", 4) == 0) {
        p.mono = true;
        name += 4;
    } else if (strncmp(name, "yuv4", 4) == 0 && strlen(name) >= 7 && name[6] == 'p') {
        if (strncmp(name + 4, "20", 2) == 0) {
            p.shiftX = p.shiftY = 1;
        } else if (strncmp(name + 4, "22", 2) == 0) {
            p.shiftX = 1;
        } else if (strncmp(name + 4, "44", 2) != 0) {
            return false;
        }
        name += 7;
    } else {
        return false;
    }
    if (*name == 0) {
        p.bits = 8;
    } else if (strcmp(name, "10le") == 0) {
        p.bits = 10;
    } else if (strcmp(name, "12le") == 0) {
        p.bits = 12;
    } else {
        return false;
    }
    p.width = frame->width;
    p.height = frame->height;
    for (int i = 0; i < (p.mono ? 1 : 3); i++) {
        if (frame->data[i] == nullptr) return false;
        p.planes[i] = frame->data[i];
        p.strides[i] = frame->linesize[i];
    }
    *out = p;
    return p.width > 0 && p.height > 0;
}

std::unique_ptr<Decoder> Decoder::Open(int threads) {
    if (Unavailable() != nullptr) return nullptr;
    std::unique_ptr<Decoder> decoder(new Decoder());
    decoder->context_ = api.avcodec_alloc_context3(api.codec);
    decoder->packet_ = api.av_packet_alloc();
    if (decoder->context_ == nullptr || decoder->packet_ == nullptr) return nullptr;
    // Film grain is applied and the frame delay follows from the thread count, both by default.
    api.av_opt_set_int(decoder->context_, "threads", threads, 0);
    if (api.avcodec_open2(decoder->context_, api.codec, nullptr) < 0) return nullptr;
    return decoder;
}

Decoder::~Decoder() {
    if (spare_ != nullptr) {
        AvFrame* frame = Av(spare_);
        api.av_frame_free(&frame);
    }
    auto* packet = static_cast<AvPacket*>(packet_);
    if (packet != nullptr) api.av_packet_free(&packet);
    if (context_ != nullptr) api.avcodec_free_context(&context_);
}

Decoder::Result Decoder::Send(const uint8_t* prefix, size_t prefixSize, const uint8_t* data, size_t size, int64_t pts) {
    if (size == 0 || size + prefixSize > INT_MAX / 2) return kError;
    auto* packet = static_cast<AvPacket*>(packet_);
    if (api.av_new_packet(packet, static_cast<int>(prefixSize + size)) < 0) return kError;
    if (prefixSize > 0) memcpy(packet->data, prefix, prefixSize);
    memcpy(packet->data + prefixSize, data, size);
    packet->pts = pts;
    const int status = api.avcodec_send_packet(context_, packet);
    api.av_packet_unref(packet);
    return status == 0 ? kOk : status == kErrorAgain ? kAgain : kError;
}

Decoder::Result Decoder::SendEnd() {
    const int status = api.avcodec_send_packet(context_, nullptr);
    return status == 0 || status == kErrorEof ? kOk : status == kErrorAgain ? kAgain : kError;
}

Decoder::Result Decoder::Receive(std::unique_ptr<Frame>* out) {
    if (spare_ == nullptr) spare_ = api.av_frame_alloc();
    if (spare_ == nullptr) return kError;
    const int status = api.avcodec_receive_frame(context_, Av(spare_));
    if (status == 0) {
        out->reset(new Frame(spare_));
        spare_ = nullptr;
        return kOk;
    }
    return status == kErrorAgain ? kAgain : status == kErrorEof ? kEnd : kError;
}

void Decoder::Flush() { api.avcodec_flush_buffers(context_); }

}  // namespace nuvio::av1

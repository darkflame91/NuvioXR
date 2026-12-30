#pragma once

// dav1d through the libavcodec / libavutil that the app already ships for mpv, loaded at run time.

#include <cstddef>
#include <cstdint>
#include <memory>

#include "av1_frames.h"

namespace nuvio::av1 {

// Null when the libraries can be used, else the reason (a static string). Loads them once.
const char* Unavailable();

// A decoded picture; keeps the decoder's buffer (no copy) and may outlive the decoder.
class Frame {
  public:
    ~Frame();
    Frame(const Frame&) = delete;
    Frame& operator=(const Frame&) = delete;

    // False for a layout that ConvertRows can't read.
    bool Describe(Picture* out) const;
    int64_t Pts() const;
    // H.273 codes as the stream states them (2 = unspecified).
    int Primaries() const;
    int Transfer() const;
    int Matrix() const;
    bool FullRange() const;

  private:
    friend class Decoder;
    explicit Frame(void* frame) : frame_(frame) {}
    void* frame_;
};

// One thread at a time.
class Decoder {
  public:
    enum Result { kOk = 0, kAgain = 1, kEnd = 2, kError = 3 };

    // Null on failure. threads: dav1d's worker threads, which inherit the calling thread's priority.
    static std::unique_ptr<Decoder> Open(int threads);
    ~Decoder();

    // One access unit; prefix: a sequence header to put in front (may be empty). kAgain: take the pictures first.
    Result Send(const uint8_t* prefix, size_t prefixSize, const uint8_t* data, size_t size, int64_t pts);
    Result SendEnd();
    Result Receive(std::unique_ptr<Frame>* out);
    void Flush();

  private:
    Decoder() = default;
    void* context_ = nullptr;
    void* packet_ = nullptr;
    void* spare_ = nullptr;
};

}  // namespace nuvio::av1

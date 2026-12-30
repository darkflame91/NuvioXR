#pragma once

// AV1 in software: decoded pictures as R'G'B' in a CPU-mapped buffer. No Android or FFmpeg dependency.

#include <cstdint>

namespace nuvio::av1 {

// One decoded picture (4:0:0, 4:2:0, 4:2:2 or 4:4:4), not owned.
struct Picture {
    const uint8_t* planes[3];
    int strides[3];  // bytes
    int width, height;
    int bits;    // 8, 10 or 12; above 8 in 16-bit little endian words
    int shiftX;  // chroma subsampling
    int shiftY;
    bool mono;

    // Whether ConvertHalf can read it.
    bool CanHalve() const { return (mono || (shiftX == 1 && shiftY == 1)) && width >= 2 && height >= 2; }
};

enum class Output {
    kRgb10,  // R10 G10 B10 X2, little endian (AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM)
    kRgb8,   // R8 G8 B8 X8; more than 8 bits are dithered
};

// For a target that can't show HDR in R'G'B': each colour goes from PQ or HLG to an sRGB-coded picture for a white of
// 500 nits, with the primaries as they are. Only for kRgb10.
enum class Tone { kKeep = 0, kPq = 1, kHlg = 2 };

// H.273 matrix coefficients: 1 BT.709, 5 / 6 BT.601, 7 SMPTE 240M, 9 / 10 BT.2020; anything else counts as BT.709.
// dstStride in bytes. The result is full range.
void ConvertRows(const Picture& picture, int matrix, bool fullRange, Output output, Tone tone, uint8_t* dst,
                 int dstStride);

// The same at half the width and height (rounded down), which costs about a quarter.
void ConvertHalf(const Picture& picture, int matrix, bool fullRange, Output output, Tone tone, uint8_t* dst, int dstStride);

}  // namespace nuvio::av1

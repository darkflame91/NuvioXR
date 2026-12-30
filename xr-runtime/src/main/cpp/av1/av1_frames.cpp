#include "av1_frames.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <vector>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace nuvio::av1 {
namespace {

// Samples are taken to a 10-bit scale, minus their offset, times 32; coefficients are a quarter of the real ones in
// Q15. So a product (a * b >> 15) has the unit 1/8 of a 10-bit output step, or 1/32 of an 8-bit one, and the sum of
// luma and chroma stays within 16 bits.
struct Coefficients {
    int16_t y, rv, gu, gv, bu;
};

Coefficients MakeCoefficients(int matrix, bool full, int bits, Output output) {
    double kr = 0.2126, kb = 0.0722;
    switch (matrix) {
        case 5: case 6: kr = 0.299; kb = 0.114; break;
        case 7: kr = 0.212; kb = 0.087; break;
        case 9: case 10: kr = 0.2627; kb = 0.0593; break;
        default: break;
    }
    const double kg = 1.0 - kr - kb;
    // Full range on the 10-bit scale: 255 << 2 for 8 bits, 4095 >> 2 for 12.
    const double fullSpan = bits == 8 ? 1020.0 : 1023.0;
    const double lumaSpan = full ? fullSpan : 876.0;
    const double chromaSpan = full ? fullSpan : 896.0;
    const double out = output == Output::kRgb10 ? 1023.0 * 8 : 255.0 * 32;
    const double scale = out / 32.0 * 32768.0;
    const auto q = [&](double v, double span) { return static_cast<int16_t>(std::lround(v * scale / span)); };
    return {
        q(1.0, lumaSpan),
        q(2.0 * (1.0 - kr), chromaSpan),
        q(-2.0 * (1.0 - kb) * kb / kg, chromaSpan),
        q(-2.0 * (1.0 - kr) * kr / kg, chromaSpan),
        q(2.0 * (1.0 - kb), chromaSpan),
    };
}

template <typename T>
inline int Ten(T value, int down) {
    return sizeof(T) == 1 ? value << 2 : value >> down;
}

template <typename T>
void LumaRow(const T* src, int width, int offset, int down, int16_t* out) {
    for (int x = 0; x < width; x++) out[x] = static_cast<int16_t>((Ten(src[x], down) - offset) * 32);
}

// One row of a chroma plane at full width: the nearer source row counts three quarters (samples lie between two luma
// rows), and across, every second pixel is the mean of its neighbours (samples lie on the even luma columns).
template <typename T>
void ChromaRow(const T* near, const T* far, int width, int shiftX, int down, int16_t* half, int16_t* out) {
    const int count = (width + shiftX) >> shiftX;
    int16_t* line = shiftX ? half : out;
    for (int x = 0; x < count; x++) {
        const int sum = 3 * Ten(near[x], down) + Ten(far[x], down) - 4 * 512;
        line[x] = static_cast<int16_t>(sum * 8);
    }
    if (!shiftX) return;
    half[count] = half[count - 1];
    int x = 0;
#if defined(__ARM_NEON)
    for (; x + 8 <= count && 2 * x + 16 <= width; x += 8) {
        const int16x8_t a = vld1q_s16(half + x);
        const int16x8x2_t both = {{a, vrhaddq_s16(a, vld1q_s16(half + x + 1))}};
        vst2q_s16(out + 2 * x, both);
    }
#endif
    for (x *= 2; x < width; x++) {
        const int16_t a = half[x >> 1];
        out[x] = (x & 1) ? static_cast<int16_t>((a + half[(x >> 1) + 1] + 1) >> 1) : a;
    }
}

inline int Mul(int a, int b) { return (a * b * 2 + 0x8000) >> 16; }

// 4 x 4 ordered dither, in 1/32 of an 8-bit step.
constexpr int16_t kDither[4][8] = {
    {1, 17, 5, 21, 1, 17, 5, 21},
    {25, 9, 29, 13, 25, 9, 29, 13},
    {7, 23, 3, 19, 7, 23, 3, 19},
    {31, 15, 27, 11, 31, 15, 27, 11},
};
constexpr int16_t kRound[8] = {16, 16, 16, 16, 16, 16, 16, 16};

void Row(const int16_t* y, const int16_t* u, const int16_t* v, int width, const Coefficients& c, Output output,
         const int16_t* bias, uint32_t* out) {
    const bool ten = output == Output::kRgb10;
    int x = 0;
#if defined(__ARM_NEON)
    const int16x8_t zero = vdupq_n_s16(0);
    const int16x8_t top = vdupq_n_s16(1023);
    const int16x8_t add = vld1q_s16(bias);
    for (; x + 8 <= width; x += 8) {
        const int16x8_t luma = vqrdmulhq_n_s16(vld1q_s16(y + x), c.y);
        const int16x8_t cb = vld1q_s16(u + x);
        const int16x8_t cr = vld1q_s16(v + x);
        const int16x8_t r = vaddq_s16(luma, vqrdmulhq_n_s16(cr, c.rv));
        const int16x8_t g = vaddq_s16(vaddq_s16(luma, vqrdmulhq_n_s16(cb, c.gu)), vqrdmulhq_n_s16(cr, c.gv));
        const int16x8_t b = vaddq_s16(luma, vqrdmulhq_n_s16(cb, c.bu));
        if (ten) {
            const auto clamp = [&](int16x8_t s) {
                return vreinterpretq_u16_s16(vminq_s16(vmaxq_s16(vrshrq_n_s16(s, 3), zero), top));
            };
            const uint16x8_t r10 = clamp(r), g10 = clamp(g), b10 = clamp(b);
            // Low half: red and the low six bits of green; high half: the rest of green, blue and the unused bits.
            const uint16x8_t low = vsliq_n_u16(r10, g10, 10);
            const uint16x8_t high = vorrq_u16(vsliq_n_u16(vshrq_n_u16(g10, 6), b10, 4), vdupq_n_u16(0xC000));
            const uint16x8x2_t both = {{low, high}};
            vst2q_u16(reinterpret_cast<uint16_t*>(out + x), both);
        } else {
            const auto clamp = [&](int16x8_t s) { return vqshrun_n_s16(vaddq_s16(s, add), 5); };
            const uint8x8x4_t all = {{clamp(r), clamp(g), clamp(b), vdup_n_u8(255)}};
            vst4_u8(reinterpret_cast<uint8_t*>(out + x), all);
        }
    }
#endif
    for (; x < width; x++) {
        const int luma = Mul(y[x], c.y);
        const int r = luma + Mul(v[x], c.rv);
        const int g = luma + Mul(u[x], c.gu) + Mul(v[x], c.gv);
        const int b = luma + Mul(u[x], c.bu);
        if (ten) {
            const auto clamp = [](int s) { return static_cast<uint32_t>(std::clamp((s + 4) >> 3, 0, 1023)); };
            out[x] = clamp(r) | clamp(g) << 10 | clamp(b) << 20 | 3u << 30;
        } else {
            const auto clamp = [&](int s) { return static_cast<uint32_t>(std::clamp((s + bias[x & 7]) >> 5, 0, 255)); };
            out[x] = clamp(r) | clamp(g) << 8 | clamp(b) << 16 | 0xFFu << 24;
        }
    }
}

#if defined(__ARM_NEON)
inline uint16x8_t LoadLuma(const uint8_t* src) { return vshll_n_u8(vld1_u8(src), 7); }
inline uint16x8_t LoadLuma(const uint16_t* src) { return vshlq_n_u16(vld1q_u16(src), 5); }

// Three quarters of near and one of far, on the 10-bit scale times 32.
inline int16x8_t LoadChroma(const uint8_t* near, const uint8_t* far) {
    const uint16x8_t sum = vmlal_u8(vmovl_u8(vld1_u8(far)), vld1_u8(near), vdup_n_u8(3));
    return vreinterpretq_s16_u16(vshlq_n_u16(sum, 5));
}
inline int16x8_t LoadChroma(const uint16_t* near, const uint16_t* far) {
    const uint16x8_t n = vld1q_u16(near);
    const uint16x8_t sum = vaddq_u16(vaddq_u16(n, vld1q_u16(far)), vshlq_n_u16(n, 1));
    return vreinterpretq_s16_u16(vshlq_n_u16(sum, 3));
}

// The usual case (4:2:0 with 8 or 10 bits, to 10 bits) in one pass, the same result as the rows below to a rounding step.
// Chroma is multiplied at half width and the products interpolated; the offsets are part of one constant per colour.
// Returns the pixels done, a multiple of 16; the rest of the row is for the general code.
template <typename T>
int FastRow(const T* y, const T* uNear, const T* uFar, const T* vNear, const T* vFar, int width, const Coefficients& c,
            int lumaOffset, uint32_t* out) {
    struct Products {
        int16x8_t r, g, b;
    };
    const auto product = [](int code, int coefficient) { return (code * 32 * coefficient * 2 + 0x8000) >> 16; };
    const int base = 4 - product(lumaOffset, c.y);  // 4: half an output step
    const int16x8_t addR = vdupq_n_s16(static_cast<int16_t>(base - product(512, c.rv)));
    const int16x8_t addG = vdupq_n_s16(static_cast<int16_t>(base - product(512, c.gu) - product(512, c.gv)));
    const int16x8_t addB = vdupq_n_s16(static_cast<int16_t>(base - product(512, c.bu)));
    const auto chroma = [&](int i) {
        const int16x8_t u = LoadChroma(uNear + i, uFar + i);
        const int16x8_t v = LoadChroma(vNear + i, vFar + i);
        return Products{
            vaddq_s16(vqrdmulhq_n_s16(v, c.rv), addR),
            vaddq_s16(vaddq_s16(vqrdmulhq_n_s16(u, c.gu), vqrdmulhq_n_s16(v, c.gv)), addG),
            vaddq_s16(vqrdmulhq_n_s16(u, c.bu), addB),
        };
    };
    // Below 0 becomes 0 and above the top the largest value; the result is in the upper ten bits.
    const auto clamp = [](int16x8_t a, int16x8_t b) { return vqshluq_n_s16(vaddq_s16(a, b), 3); };
    const uint16x8_t opaque = vdupq_n_u16(0xC000);
    const auto store = [&](uint32_t* at, uint16x8_t r, uint16x8_t g, uint16x8_t b) {
        const uint16x8_t low = vsliq_n_u16(vshrq_n_u16(r, 6), vshrq_n_u16(g, 6), 10);
        const uint16x8_t high = vorrq_u16(vsriq_n_u16(vshrq_n_u16(b, 2), g, 12), opaque);
        const uint16x8x2_t both = {{low, high}};
        vst2q_u16(reinterpret_cast<uint16_t*>(at), both);
    };
    int x = 0;
    if (width < 32) return 0;
    Products now = chroma(0);
    for (; x + 32 <= width; x += 16) {  // the next 8 chroma samples are read too
        const Products next = chroma(x / 2 + 8);
        const int16x8_t oddR = vrhaddq_s16(now.r, vextq_s16(now.r, next.r, 1));
        const int16x8_t oddG = vrhaddq_s16(now.g, vextq_s16(now.g, next.g, 1));
        const int16x8_t oddB = vrhaddq_s16(now.b, vextq_s16(now.b, next.b, 1));
        const int16x8_t y0 = vqrdmulhq_n_s16(vreinterpretq_s16_u16(LoadLuma(y + x)), c.y);
        const int16x8_t y1 = vqrdmulhq_n_s16(vreinterpretq_s16_u16(LoadLuma(y + x + 8)), c.y);
        store(out + x, clamp(y0, vzip1q_s16(now.r, oddR)), clamp(y0, vzip1q_s16(now.g, oddG)), clamp(y0, vzip1q_s16(now.b, oddB)));
        store(out + x + 8, clamp(y1, vzip2q_s16(now.r, oddR)), clamp(y1, vzip2q_s16(now.g, oddG)), clamp(y1, vzip2q_s16(now.b, oddB)));
        now = next;
    }
    return x;
}
#endif

double PqToNits(double v) {
    const double p = std::pow(v, 1.0 / 78.84375);
    return 10000.0 * std::pow(std::max(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p), 1.0 / 0.1593017578125);
}

double NitsToPq(double nits) {
    const double p = std::pow(nits / 10000.0, 0.1593017578125);
    return std::pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), 78.84375);
}

// Android's own curve for HDR video in a window (libtonemap): as it is up to 325 nits, then two straight pieces over
// the PQ code up to the brightest input.
std::array<uint16_t, 1024> MakeCurve(Tone tone) {
    constexpr double kTarget = 500.0;
    const double brightest = tone == Tone::kPq ? 10000.0 : 1000.0;
    const double x1 = kTarget * 0.65;
    const double x2 = x1 + (brightest - x1) * 4.0 / 17.0;
    const double p1 = NitsToPq(x1), p2 = NitsToPq(x2), p3 = NitsToPq(brightest);
    std::array<uint16_t, 1024> curve{};
    for (int i = 0; i < 1024; i++) {
        const double v = i / 1023.0;
        double nits;
        if (tone == Tone::kPq) {
            nits = PqToNits(v);
        } else {
            const double scene = v <= 0.5 ? v * v / 3.0 : (std::exp((v - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
            nits = 1000.0 * std::pow(scene, 1.2);
        }
        if (nits > x1) {
            const double p = NitsToPq(nits);
            nits = p < p2 ? x1 + (p - p1) / (p2 - p1) * (kTarget * 0.9 - x1) : kTarget * (0.9 + 0.1 * (p - p2) / (p3 - p2));
        }
        const double linear = std::clamp(nits / kTarget, 0.0, 1.0);
        const double coded = linear <= 0.0031308 ? 12.92 * linear : 1.055 * std::pow(linear, 1.0 / 2.4) - 0.055;
        curve[static_cast<size_t>(i)] = static_cast<uint16_t>(std::lround(coded * 1023.0));
    }
    return curve;
}

const uint16_t* CurveOf(Tone tone) {
    static const auto pq = MakeCurve(Tone::kPq);
    static const auto hlg = MakeCurve(Tone::kHlg);
    return tone == Tone::kPq ? pq.data() : hlg.data();
}

void ApplyCurve(const uint16_t* curve, const uint32_t* row, int width, uint32_t* out) {
    for (int i = 0; i < width; i++) {
        const uint32_t v = row[i];
        out[i] = curve[v & 1023] | static_cast<uint32_t>(curve[v >> 10 & 1023]) << 10 |
                 static_cast<uint32_t>(curve[v >> 20 & 1023]) << 20 | 3u << 30;
    }
}

template <typename T>
void HalfLumaRow(const T* a, const T* b, int width, int offset, int down, int16_t* out) {
    for (int x = 0; x < width; x++) {
        const int sum = Ten(a[2 * x], down) + Ten(a[2 * x + 1], down) + Ten(b[2 * x], down) + Ten(b[2 * x + 1], down);
        out[x] = static_cast<int16_t>((sum - 4 * offset) * 8);
    }
}

// Every chroma sample belongs to one pixel here.
template <typename T>
void Halve(const Picture& p, const Coefficients& c, bool full, Output output, const uint16_t* curve, uint8_t* dst, int dstStride) {
    const int down = p.bits > 10 ? p.bits - 10 : 0;
    const int width = p.width / 2;
    std::vector<int16_t> lines(static_cast<size_t>(width) * 3);
    std::vector<uint32_t> toned(static_cast<size_t>(curve != nullptr ? width : 0));
    int16_t* y = lines.data();
    int16_t* u = y + width;
    int16_t* v = u + width;
    const auto row = [&](int plane, int line) {
        return reinterpret_cast<const T*>(p.planes[plane] + static_cast<ptrdiff_t>(p.strides[plane]) * line);
    };
    for (int line = 0; line < p.height / 2; line++) {
        HalfLumaRow(row(0, 2 * line), row(0, 2 * line + 1), width, full ? 0 : 64, down, y);
        if (!p.mono) {
            ChromaRow(row(1, line), row(1, line), width, 0, down, nullptr, u);
            ChromaRow(row(2, line), row(2, line), width, 0, down, nullptr, v);
        }
        auto* target = reinterpret_cast<uint32_t*>(dst + static_cast<ptrdiff_t>(dstStride) * line);
        Row(y, u, v, width, c, output, p.bits > 8 ? kDither[line & 3] : kRound, curve != nullptr ? toned.data() : target);
        if (curve != nullptr) ApplyCurve(curve, toned.data(), width, target);
    }
}

template <typename T>
void Convert(const Picture& p, const Coefficients& c, bool full, Output output, const uint16_t* curve, uint8_t* dst, int dstStride) {
    const int down = p.bits > 10 ? p.bits - 10 : 0;
    const int offset = full ? 0 : 64;
    const int chromaHeight = (p.height + p.shiftY) >> p.shiftY;
    std::vector<int16_t> lines(static_cast<size_t>(p.width + 16) * 4);
    std::vector<uint32_t> toned(curve != nullptr ? static_cast<size_t>(p.width) : 0);
    int16_t* y = lines.data();
    int16_t* u = y + p.width + 16;
    int16_t* v = u + p.width + 16;
    int16_t* half = v + p.width + 16;
    const auto row = [&](int plane, int line) {
        return reinterpret_cast<const T*>(p.planes[plane] + static_cast<ptrdiff_t>(p.strides[plane]) * line);
    };
    for (int line = 0; line < p.height; line++) {
        const int near = line >> p.shiftY;
        const int far = p.shiftY ? std::clamp(near + ((line & 1) ? 1 : -1), 0, chromaHeight - 1) : near;
        auto* target = reinterpret_cast<uint32_t*>(dst + static_cast<ptrdiff_t>(dstStride) * line);
        uint32_t* out = curve != nullptr ? toned.data() : target;
        int x = 0;
#if defined(__ARM_NEON)
        if (output == Output::kRgb10 && !p.mono && p.shiftX && p.bits <= 10) {
            x = FastRow(row(0, line), row(1, near), row(1, far), row(2, near), row(2, far), p.width, c, offset, out);
        }
#endif
        const int rest = p.width - x;
        const int half0 = x >> 1;  // x is 0 without FastRow, which is for halved chroma only
        LumaRow(row(0, line) + x, rest, offset, down, y);
        if (!p.mono) {
            ChromaRow(row(1, near) + half0, row(1, far) + half0, rest, p.shiftX, down, half, u);
            ChromaRow(row(2, near) + half0, row(2, far) + half0, rest, p.shiftX, down, half, v);
        }
        Row(y, u, v, rest, c, output, p.bits > 8 ? kDither[line & 3] : kRound, out + x);
        if (curve != nullptr) ApplyCurve(curve, out, p.width, target);
    }
}

}  // namespace

void ConvertRows(const Picture& picture, int matrix, bool fullRange, Output output, Tone tone, uint8_t* dst, int dstStride) {
    const uint16_t* curve = tone != Tone::kKeep && output == Output::kRgb10 ? CurveOf(tone) : nullptr;
    const Coefficients c = MakeCoefficients(matrix, fullRange, picture.bits, output);
    const auto convert = picture.bits == 8 ? Convert<uint8_t> : Convert<uint16_t>;
    convert(picture, c, fullRange, output, curve, dst, dstStride);
}

void ConvertHalf(const Picture& picture, int matrix, bool fullRange, Output output, Tone tone, uint8_t* dst, int dstStride) {
    const uint16_t* curve = tone != Tone::kKeep && output == Output::kRgb10 ? CurveOf(tone) : nullptr;
    const Coefficients c = MakeCoefficients(matrix, fullRange, picture.bits, output);
    const auto halve = picture.bits == 8 ? Halve<uint8_t> : Halve<uint16_t>;
    halve(picture, c, fullRange, output, curve, dst, dstStride);
}

}  // namespace nuvio::av1

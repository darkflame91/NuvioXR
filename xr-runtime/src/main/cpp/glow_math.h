// P7.2 back-glow (D99): the parts without GL or OpenXR calls. Where the glow layer goes, what is taken from the small
// picture (black bars, cuts, smoothing) and the light it throws on the wall. Tested by xr-runtime/src/test/cpp/
// glow_math_test.cpp (run by GlowMathTest on any machine with a C++ compiler).
// Rows follow GL: row 0 is the bottom of the picture.
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace nuvioxr {

// QuadDesc::glowMode. Kotlin twin: XrGlow.Mode.
enum class GlowMode : int32_t { kOff = 0, kNeutral = 1, kPicture = 2 };

// The picture read back from the GPU: enough rows to tell letterbox bars (12.8 % for 2.39:1) from picture.
constexpr int kGlowGridW = 32;
constexpr int kGlowGridH = 36;
// Light on the wall over the whole layer. The glow is at least 1.9 cells of blur, so the shader's smooth (B-spline)
// enlargement of this grid is exact to the eye.
constexpr int kGlowFieldW = 48;
constexpr int kGlowFieldH = 30;

inline float GlowSmoothstep(float a, float b, float x) {
    const float t = std::min(1.0f, std::max(0.0f, (x - a) / (b - a)));
    return t * t * (3.0f - 2.0f * t);
}

inline float GlowSrgbToLinear(float c) { return c <= 0.04045f ? c / 12.92f : std::pow((c + 0.055f) / 1.055f, 2.4f); }

// --- Placement -------------------------------------------------------------------------------------------------------

// Lengths along the film's own surface, in metres.
struct GlowPlacement {
    float pictureW = 0.0f;
    float pictureH = 0.0f;
    float marginX = 0.0f;  // glow beyond the picture's left and right edge
    float marginY = 0.0f;
    float radius = 0.0f;        // > 0: a cylinder around the film's own axis
    float centralAngle = 0.0f;  // of the whole layer
    float gap = 0.0f;           // behind the film
    float totalW() const { return pictureW + 2.0f * marginX; }
    float totalH() const { return pictureH + 2.0f * marginY; }
    bool operator==(const GlowPlacement& o) const {
        return pictureW == o.pictureW && pictureH == o.pictureH && marginX == o.marginX && marginY == o.marginY &&
               radius == o.radius && gap == o.gap;
    }
};

constexpr float kGlowMargin = 0.28f;   // of the picture's sqrt(width * height): 1.42 x 1.75 of a 16:9 picture
constexpr float kGlowMaxAngle = 6.0f;  // rad; a cylinder layer must stay below a full turn

// filmRadius 0 = flat. A curved glow keeps the film's angles on a cylinder that is `gap` larger, so both share one axis.
inline GlowPlacement PlaceGlow(float filmW, float filmH, float filmRadius, float gap) {
    GlowPlacement p;
    if (!(filmW > 0.0f) || !(filmH > 0.0f)) return p;
    p.pictureW = filmW;
    p.pictureH = filmH;
    p.gap = std::max(0.0f, gap);
    p.marginX = p.marginY = kGlowMargin * std::sqrt(filmW * filmH);
    if (filmRadius > 0.0f) {
        p.marginX = std::max(0.0f, std::min(p.marginX, 0.5f * (kGlowMaxAngle * filmRadius - filmW)));
        p.radius = filmRadius + p.gap;
        p.centralAngle = std::min(p.totalW() / filmRadius, kGlowMaxAngle);
    }
    return p;
}

// --- Picture analysis ------------------------------------------------------------------------------------------------

// Smooths the small pictures over time, finds cuts and black bars. All times in seconds.
class GlowAnalyzer {
public:
    static constexpr float kSmoothS = 0.35f;      // time constant of the glow
    static constexpr float kCutSmoothS = 0.10f;   // after a hard cut
    static constexpr float kCutHoldS = 0.35f;
    static constexpr float kCutPauseS = 0.8f;     // a change this soon after another is no cut: flashing pictures stay soft
    static constexpr float kCutChange = 0.09f;    // mean change of the encoded picture that counts as a cut
    static constexpr float kLightSmoothS = 0.12f;
    static constexpr float kDarkFrom = 0.002f;    // dead zone near black (linear luminance)
    static constexpr float kDarkTo = 0.012f;
    static constexpr float kSaturation = 1.25f;
    static constexpr int kBarBlack = 6;           // encoded 8-bit
    static constexpr int kBarContent = 14;
    static constexpr float kBarFoundS = 1.5f;
    static constexpr float kBarLostS = 0.15f;     // picture in both bars (the film's shape changed)
    static constexpr float kBarLostOneS = 4.0f;   // in one only: subtitles
    static constexpr float kBarEaseS = 0.25f;

    void Reset() { *this = GlowAnalyzer(); }
    bool hasPicture() const { return hasPicture_; }
    // Bars per side in grid rows / columns: found, and eased towards it for the glow.
    int barRows() const { return bars_[0].count; }
    int barColumns() const { return bars_[1].count; }
    float easedRows() const { return bars_[0].eased; }
    float easedColumns() const { return bars_[1].eased; }
    int cuts() const { return cuts_; }
    // Smoothed linear picture, kGlowGridH rows of kGlowGridW RGB.
    const float* picture() const { return state_.data(); }
    // Mean linear colour of the whole picture (bars included), only lightly smoothed; for the light a scene receives.
    const float* light() const { return light_; }

    // A new small picture (sRGB-encoded RGBA8), dt after the last one.
    void Push(const uint8_t* rgba, float dt) {
        float change = 0.0f;
        float mean[3] = {0, 0, 0};
        for (int i = 0; i < kCells; ++i) {
            float c[3];
            for (int k = 0; k < 3; ++k) {
                c[k] = Decode(rgba[i * 4 + k]);
                mean[k] += c[k] / kCells;
            }
            const float luma = (0.30f * rgba[i * 4] + 0.59f * rgba[i * 4 + 1] + 0.11f * rgba[i * 4 + 2]) / 255.0f;
            change += std::fabs(luma - luma_[i]) / kCells;
            luma_[i] = luma;
            const float y = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
            const float gate = GlowSmoothstep(kDarkFrom, kDarkTo, y);
            for (int k = 0; k < 3; ++k) target_[i * 3 + k] = gate * std::max(0.0f, y + (c[k] - y) * kSaturation);
        }
        sinceCut_ += dt;
        sinceChange_ += dt;
        if (!hasPicture_) {
            state_ = target_;
            std::memcpy(light_, mean, sizeof(light_));
        } else if (change > kCutChange) {
            if (sinceChange_ >= kCutPauseS) {
                sinceCut_ = 0.0f;
                cuts_++;
            }
            sinceChange_ = 0.0f;
        }
        std::memcpy(lightTarget_, mean, sizeof(lightTarget_));
        hasPicture_ = true;
        FindBars(rgba, 0, dt);
        FindBars(rgba, 1, dt);
        fast_ = sinceCut_ < kCutHoldS ? kCutHoldS - sinceCut_ : 0.0f;
    }

    // Moves the smoothed picture on by dt. False when it has arrived (nothing to redraw).
    bool Advance(float dt) {
        if (!hasPicture_) return false;
        const float a = 1.0f - std::exp(-dt / (fast_ > 0.0f ? kCutSmoothS : kSmoothS));
        fast_ = std::max(0.0f, fast_ - dt);
        float distance = 0.0f;
        for (int i = 0; i < kCells * 3; ++i) {
            const float d = target_[i] - state_[i];
            distance = std::max(distance, std::fabs(d));
            state_[i] += d * a;
        }
        const float b = 1.0f - std::exp(-dt / kLightSmoothS);
        for (int k = 0; k < 3; ++k) light_[k] += (lightTarget_[k] - light_[k]) * b;
        for (Bars& bar : bars_) {
            const float d = static_cast<float>(bar.count) - bar.eased;
            if (std::fabs(d) > 0.01f) {
                bar.eased += d * (1.0f - std::exp(-dt / kBarEaseS));
                distance = 1.0f;
            } else {
                bar.eased = static_cast<float>(bar.count);
            }
        }
        if (distance > 5e-4f) return true;
        state_ = target_;
        return false;
    }

private:
    static constexpr int kCells = kGlowGridW * kGlowGridH;
    struct Bars {
        int count = 0;
        float eased = 0.0f;
        int pending = 0;
        float found = 0.0f;
        float lost = 0.0f;
        float lostOne = 0.0f;
    };

    static float Decode(uint8_t v) {
        static const std::array<float, 256> table = [] {
            std::array<float, 256> t{};
            for (int i = 0; i < 256; ++i) t[i] = GlowSrgbToLinear(i / 255.0f);
            return t;
        }();
        return table[v];
    }

    // axis 0: bars at the bottom and top, 1: at the left and right. A bar is black over its whole length, the same on both
    // sides, and next to a line that is mostly picture. A dark scene has no such line, so it neither finds nor loses bars.
    void FindBars(const uint8_t* rgba, int axis, float dt) {
        const int lines = axis == 0 ? kGlowGridH : kGlowGridW;
        const int length = axis == 0 ? kGlowGridW : kGlowGridH;
        int brightest[kGlowGridH > kGlowGridW ? kGlowGridH : kGlowGridW];
        int lit[kGlowGridH > kGlowGridW ? kGlowGridH : kGlowGridW];
        for (int l = 0; l < lines; ++l) {
            brightest[l] = lit[l] = 0;
            for (int j = 0; j < length; ++j) {
                const uint8_t* p = rgba + 4 * (axis == 0 ? l * kGlowGridW + j : j * kGlowGridW + l);
                const int v = std::max(p[0], std::max(p[1], p[2]));
                brightest[l] = std::max(brightest[l], v);
                if (v > kBarContent) lit[l]++;
            }
        }
        const int most = lines * 3 / 10;
        int low = 0, high = 0;
        while (low < most && brightest[low] <= kBarBlack) ++low;
        while (high < most && brightest[lines - 1 - high] <= kBarBlack) ++high;
        Bars& bar = bars_[axis];

        // Longer bars than now.
        const int both = std::min(low, high);
        // The first line behind the bar may be half bar, so the one after it must be picture too.
        const bool sharp = both > bar.count && std::abs(low - high) <= 1 && both < most &&
                           lit[both + 1] * 10 >= length * 6 && lit[lines - 2 - both] * 10 >= length * 6;
        if (sharp && both == bar.pending) {
            bar.found += dt;
        } else if (sharp || both < bar.pending) {  // another size, or picture where the bar should be
            bar.pending = sharp ? both : 0;
            bar.found = 0.0f;
        }
        if (bar.found >= kBarFoundS) {
            bar.count = bar.pending;
            bar.pending = 0;
            bar.found = 0.0f;
        }

        // Picture inside the present bars.
        bool inLow = false, inHigh = false;
        for (int l = 0; l < bar.count; ++l) {
            inLow |= brightest[l] > kBarContent;
            inHigh |= brightest[lines - 1 - l] > kBarContent;
        }
        bar.lost = inLow && inHigh ? bar.lost + dt : 0.0f;
        bar.lostOne = inLow || inHigh ? bar.lostOne + dt : 0.0f;
        if (bar.lost >= kBarLostS || bar.lostOne >= kBarLostOneS) {
            bar.count = std::min(bar.count, both);
            bar.lost = bar.lostOne = 0.0f;
        }
    }

    bool hasPicture_ = false;
    std::array<float, kCells * 3> state_{};
    std::array<float, kCells * 3> target_{};
    std::array<float, kCells> luma_{};
    float light_[3] = {0, 0, 0};
    float lightTarget_[3] = {0, 0, 0};
    float sinceCut_ = kCutHoldS;
    float sinceChange_ = kCutPauseS;
    float fast_ = 0.0f;
    int cuts_ = 0;
    Bars bars_[2];
};

// --- Light on the wall -----------------------------------------------------------------------------------------------

// The picture's outer band shines on the wall behind it: two Gaussian spreads, so the light falls off as from a near and a
// far source and every colour stays near the part of the picture it comes from. A white picture gives 1 at the middle of its longer edges.
class GlowField {
public:
    void SetPlacement(const GlowPlacement& p) {
        if (p == placement_ && ready_) return;
        placement_ = p;
        ready_ = true;
        const float unit = std::sqrt(std::max(1e-6f, p.pictureW * p.pictureH));
        const float cellX = p.totalW() / kGlowFieldW;
        const float cellY = p.totalH() / kGlowFieldH;
        Kernel(kernels_[0][0], kNear * unit / cellX);
        Kernel(kernels_[0][1], kNear * unit / cellY);
        Kernel(kernels_[1][0], kFar * unit / cellX);
        Kernel(kernels_[1][1], kFar * unit / cellY);
        const float band = kBand * unit;
        for (int y = 0; y < kGlowFieldH; ++y) {
            const float py = (y + 0.5f) * cellY - 0.5f * p.totalH();
            const float coverY = Cover(py, cellY, p.pictureH);
            for (int x = 0; x < kGlowFieldW; ++x) {
                const float px = (x + 0.5f) * cellX - 0.5f * p.totalW();
                const float edge = std::min(0.5f * p.pictureW - std::fabs(px), 0.5f * p.pictureH - std::fabs(py));
                weight_[y * kGlowFieldW + x] = Cover(px, cellX, p.pictureW) * coverY *
                                               (kInner + (1.0f - kInner) * (1.0f - GlowSmoothstep(0.0f, band, edge)));
            }
        }
        gain_ = 1.0f;
        std::vector<float> white(kGlowFieldW * kGlowFieldH * 4);
        Compute(nullptr, 0.0f, 0.0f, 1.0f, white.data());
        const int column = kGlowFieldW / 2;
        const float at = p.marginY / cellY - 0.5f;  // the picture's bottom edge
        const int row = std::min(kGlowFieldH - 2, std::max(0, static_cast<int>(at)));
        const float t = std::min(1.0f, std::max(0.0f, at - row));
        const float edge = white[(row * kGlowFieldW + column) * 4] * (1.0f - t) +
                           white[((row + 1) * kGlowFieldW + column) * 4] * t;
        gain_ = edge > 0.0f ? 1.0f / edge : 0.0f;
    }

    // picture: GlowAnalyzer::picture (null = none). barRows / barColumns: black bars per side to leave out. neutral 0..1: how
    // much of the picture is replaced by even white. out: kGlowFieldH rows of kGlowFieldW RGBA (A unused).
    void Compute(const float* picture, float barRows, float barColumns, float neutral, float* out) {
        const GlowPlacement& p = placement_;
        // The line at a bar's edge is a mixture of both: leave it out as well.
        const float bottom = barRows > 0.0f ? barRows + std::min(1.0f, barRows) : 0.0f;
        const float left = barColumns > 0.0f ? barColumns + std::min(1.0f, barColumns) : 0.0f;
        for (int y = 0; y < kGlowFieldH; ++y) {
            const float v = Along(y, kGlowFieldH, p.totalH(), p.pictureH);
            for (int x = 0; x < kGlowFieldW; ++x) {
                float* e = &emission_[(y * kGlowFieldW + x) * 3];
                const float w = weight_[y * kGlowFieldW + x] * gain_;
                e[0] = e[1] = e[2] = w * neutral;
                if (w <= 0.0f || picture == nullptr || neutral >= 1.0f) continue;
                const float u = Along(x, kGlowFieldW, p.totalW(), p.pictureW);
                float c[3];
                Sample(picture, Within(left, u, kGlowGridW), Within(bottom, v, kGlowGridH), c);
                for (int k = 0; k < 3; ++k) e[k] += w * (1.0f - neutral) * c[k];
            }
        }
        std::memset(out, 0, sizeof(float) * kGlowFieldW * kGlowFieldH * 4);
        for (int i = 0; i < 2; ++i) Blur(kernels_[i], i == 0 ? kNearShare : 1.0f - kNearShare, out);
    }

private:
    static constexpr float kNear = 0.075f;  // of sqrt(width * height)
    static constexpr float kFar = 0.19f;
    static constexpr float kNearShare = 0.5f;
    static constexpr float kBand = 0.26f;
    static constexpr float kInner = 0.1f;

    static float Cover(float centre, float cell, float size) {
        const float from = std::max(centre - 0.5f * cell, -0.5f * size);
        const float to = std::min(centre + 0.5f * cell, 0.5f * size);
        return std::max(0.0f, to - from) / cell;
    }
    // Position 0..1 within the picture of cell i.
    static float Along(int i, int cells, float total, float size) {
        const float at = ((i + 0.5f) / cells - 0.5f) * total / size + 0.5f;
        return std::min(1.0f, std::max(0.0f, at));
    }
    // Grid position of 0..1 across the lines between two bars, never between a bar and the picture.
    static float Within(float bar, float at, int lines) {
        return std::min(lines - 1.0f - bar, std::max(bar, bar + at * (lines - 2.0f * bar) - 0.5f));
    }
    static void Sample(const float* picture, float x, float y, float out[3]) {
        x = std::min(kGlowGridW - 1.0f, std::max(0.0f, x));
        y = std::min(kGlowGridH - 1.0f, std::max(0.0f, y));
        const int x0 = std::min(kGlowGridW - 2, static_cast<int>(x));
        const int y0 = std::min(kGlowGridH - 2, static_cast<int>(y));
        const float fx = x - x0, fy = y - y0;
        const float* a = picture + (y0 * kGlowGridW + x0) * 3;
        const float* b = a + kGlowGridW * 3;
        for (int k = 0; k < 3; ++k) {
            out[k] = (a[k] * (1 - fx) + a[k + 3] * fx) * (1 - fy) + (b[k] * (1 - fx) + b[k + 3] * fx) * fy;
        }
    }
    static void Kernel(std::vector<float>& k, float sigma) {
        const int reach = std::max(1, static_cast<int>(std::ceil(sigma * 3.0f)));
        k.assign(reach + 1, 0.0f);
        float sum = 0.0f;
        for (int i = 0; i <= reach; ++i) {
            k[i] = std::exp(-0.5f * i * i / (sigma * sigma));
            sum += i == 0 ? k[i] : 2.0f * k[i];
        }
        for (float& v : k) v /= sum;
    }
    void Blur(const std::vector<float> kernel[2], float share, float* out) {
        const int rx = static_cast<int>(kernel[0].size()) - 1;
        const int ry = static_cast<int>(kernel[1].size()) - 1;
        rows_.fill(0.0f);
        for (int y = 0; y < kGlowFieldH; ++y) {
            if (weight_[y * kGlowFieldW + kGlowFieldW / 2] <= 0.0f) continue;  // no picture in this row
            const float* in = &emission_[y * kGlowFieldW * 3];
            float* row = &rows_[y * kGlowFieldW * 3];
            for (int d = -rx; d <= rx; ++d) {
                const float k = kernel[0][std::abs(d)];
                const int from = std::max(0, -d), to = std::min(kGlowFieldW, kGlowFieldW - d);
                for (int i = from * 3; i < to * 3; ++i) row[i] += k * in[i + d * 3];
            }
        }
        for (int y = 0; y < kGlowFieldH; ++y) {
            float line[kGlowFieldW * 3] = {};
            for (int s = std::max(0, y - ry); s <= std::min(kGlowFieldH - 1, y + ry); ++s) {
                const float k = kernel[1][std::abs(s - y)] * share;
                if (weight_[s * kGlowFieldW + kGlowFieldW / 2] <= 0.0f) continue;
                const float* in = &rows_[s * kGlowFieldW * 3];
                for (int i = 0; i < kGlowFieldW * 3; ++i) line[i] += k * in[i];
            }
            float* o = out + y * kGlowFieldW * 4;
            for (int x = 0; x < kGlowFieldW; ++x) {
                for (int k = 0; k < 3; ++k) o[x * 4 + k] += line[x * 3 + k];
            }
        }
    }

    GlowPlacement placement_;
    bool ready_ = false;
    float gain_ = 1.0f;
    std::array<float, kGlowFieldW * kGlowFieldH> weight_{};
    std::array<float, kGlowFieldW * kGlowFieldH * 3> emission_{};
    std::array<float, kGlowFieldW * kGlowFieldH * 3> rows_{};
    std::vector<float> kernels_[2][2];  // [near, far][x, y]
};

// --- Fades -----------------------------------------------------------------------------------------------------------

// Eases the on/off fade, the brightness and the change between neutral and picture. Everything at the display's pace.
struct GlowFader {
    static constexpr float kFadeS = 0.6f;
    float fade = 0.0f;  // linear in time
    float neutral = 0.0f;
    float strength = 0.0f;

    // mode kOff: fades out and keeps the colours. ready: there is something to show.
    void Step(GlowMode mode, float wantedStrength, bool ready, float dt) {
        const bool on = mode != GlowMode::kOff && ready;
        const float step = dt / kFadeS;
        if (on) {
            const float wantedNeutral = mode == GlowMode::kNeutral ? 1.0f : 0.0f;
            if (fade <= 0.0f) {  // it starts dark: nothing to ease from
                neutral = wantedNeutral;
                strength = wantedStrength;
            }
            neutral += std::min(step, std::max(-step, wantedNeutral - neutral));
            strength += std::min(step, std::max(-step, wantedStrength - strength));
        }
        fade = std::min(1.0f, std::max(0.0f, fade + (on ? step : -step)));
    }
    float level() const { return strength * GlowSmoothstep(0.0f, 1.0f, fade); }
};

}  // namespace nuvioxr

// Tests of glow_math.h (P7.2 back-glow). A plain program: GlowMathTest compiles and runs it. By hand, from xr-runtime:
//   c++ -std=c++17 -O1 -I src/main/cpp src/test/cpp/glow_math_test.cpp -o /tmp/glow_math_test && /tmp/glow_math_test
#include <cstdio>
#include <functional>

#include "glow_math.h"

using namespace nuvioxr;

static int failures = 0;
#define CHECK(what)                                                 \
    do {                                                            \
        if (!(what)) {                                              \
            printf("FAILED line %d: %s\n", __LINE__, #what);        \
            ++failures;                                             \
        }                                                           \
    } while (0)

static bool Near(float a, float b, float tolerance = 1e-3f) { return std::fabs(a - b) <= tolerance; }

using Picture = std::vector<uint8_t>;
// value(x, y): grey code, y = 0 at the bottom.
static Picture Make(const std::function<int(int, int)>& value) {
    Picture p(kGlowGridW * kGlowGridH * 4, 255);
    for (int y = 0; y < kGlowGridH; ++y) {
        for (int x = 0; x < kGlowGridW; ++x) {
            for (int k = 0; k < 3; ++k) p[(y * kGlowGridW + x) * 4 + k] = static_cast<uint8_t>(value(x, y));
        }
    }
    return p;
}
static Picture Grey(int code) { return Make([=](int, int) { return code; }); }
static Picture Letterbox(int rows, int code) {
    return Make([=](int, int y) { return y < rows || y >= kGlowGridH - rows ? 0 : code; });
}
static void Play(GlowAnalyzer& a, const Picture& p, float seconds) {
    for (float t = 0; t < seconds; t += 1 / 24.0f) {
        a.Push(p.data(), 1 / 24.0f);
        a.Advance(1 / 24.0f);
    }
}
static float Middle(const GlowAnalyzer& a) { return a.picture()[(18 * kGlowGridW + 16) * 3]; }

static void Placement() {
    const GlowPlacement flat = PlaceGlow(3.2f, 1.8f, 0.0f, 0.05f);
    CHECK(flat.radius == 0.0f);
    CHECK(flat.totalW() / 3.2f > 1.4f && flat.totalW() / 3.2f < 1.6f);
    CHECK(Near(flat.marginX, flat.marginY));
    const GlowPlacement wide = PlaceGlow(3.2f, 1.34f, 0.0f, 0.05f);  // follows the shape of the film
    CHECK(wide.pictureH == 1.34f && wide.marginY < flat.marginY);
    const GlowPlacement curved = PlaceGlow(3.2f, 1.8f, 4.0f, 0.05f);
    CHECK(Near(curved.radius, 4.05f));
    CHECK(Near(curved.centralAngle * 4.0f, curved.totalW()));  // the same angles as on the film
    const GlowPlacement round = PlaceGlow(5.9f, 1.8f, 1.0f, 0.05f);  // almost all the way around
    CHECK(round.centralAngle <= kGlowMaxAngle && round.marginX >= 0.0f && round.marginX < round.marginY);
    CHECK(PlaceGlow(0.0f, 1.0f, 0.0f, 0.0f).totalW() == 0.0f);
}

static void SmoothingAndCuts() {
    GlowAnalyzer a;
    CHECK(!a.hasPicture() && !a.Advance(0.01f));
    Play(a, Grey(120), 0.5f);
    CHECK(Near(Middle(a), GlowSrgbToLinear(120 / 255.0f)));  // the first picture shows at once
    // A slow change: about 63 % after the time constant.
    const Picture next = Grey(135);
    Play(a, next, GlowAnalyzer::kSmoothS);
    const float from = GlowSrgbToLinear(120 / 255.0f), to = GlowSrgbToLinear(135 / 255.0f);
    CHECK(a.cuts() == 0);
    CHECK(Near((Middle(a) - from) / (to - from), 0.65f, 0.06f));
    // A cut is there after 0.35 s.
    Play(a, Grey(135), 1.0f);
    Play(a, Grey(220), 0.35f);
    CHECK(a.cuts() == 1);
    CHECK(Middle(a) > 0.95f * GlowSrgbToLinear(220 / 255.0f));
    // It arrives and then stops asking for redraws.
    Play(a, Grey(220), 5.0f);
    CHECK(!a.Advance(0.03f));
    // Flashes at 3 Hz: one cut, then only the slow light.
    GlowAnalyzer flash;
    Play(flash, Grey(10), 1.0f);
    for (int i = 0; i < 9; ++i) Play(flash, Grey(i % 2 == 0 ? 255 : 10), 0.166f);
    CHECK(flash.cuts() == 1);
}

static void NearBlack() {
    GlowAnalyzer a;
    Play(a, Grey(6), 0.2f);
    CHECK(Middle(a) == 0.0f);  // linear 0.0018
    const float light = a.light()[0];
    CHECK(light > 0.0f);  // the scene's light has no dead zone
    GlowAnalyzer b;
    Play(b, Grey(60), 0.2f);
    CHECK(Near(Middle(b), GlowSrgbToLinear(60 / 255.0f)));
}

static void BarDetection() {
    GlowAnalyzer a;
    Play(a, Letterbox(4, 120), 1.0f);
    CHECK(a.barRows() == 0);  // not yet
    Play(a, Letterbox(4, 120), 1.0f);
    CHECK(a.barRows() == 4 && a.barColumns() == 0);
    // Black scenes neither lose nor grow them.
    Play(a, Grey(0), 5.0f);
    CHECK(a.barRows() == 4);
    Play(a, Letterbox(9, 120), 0.5f);
    CHECK(a.barRows() == 4);
    // Subtitles in the lower bar for 3 s.
    Play(a, Make([](int x, int y) { return y == 1 && x > 8 && x < 24 ? 200 : (y < 4 || y >= kGlowGridH - 4 ? 0 : 120); }),
         3.0f);
    CHECK(a.barRows() == 4);
    // The film opens up (IMAX scenes).
    Play(a, Grey(120), 0.3f);
    CHECK(a.barRows() == 0);
    CHECK(a.easedRows() > 0.0f);  // gently
    Play(a, Grey(120), 3.0f);
    CHECK(a.easedRows() == 0.0f);
    // A dark scene with a light in the middle has no straight, lit edge.
    GlowAnalyzer dark;
    Play(dark, Make([](int x, int y) { return std::abs(x - 16) < 5 && std::abs(y - 18) < 10 ? 180 : 0; }), 5.0f);
    CHECK(dark.barRows() == 0 && dark.barColumns() == 0);
    // 4:3 inside 16:9.
    GlowAnalyzer pillar;
    Play(pillar, Make([](int x, int) { return x < 4 || x >= 28 ? 0 : 120; }), 2.0f);
    CHECK(pillar.barRows() == 0 && pillar.barColumns() == 4);
}

static std::vector<float> Field(GlowField& field, const GlowPlacement& p, const float* picture, float bars, float neutral) {
    std::vector<float> out(kGlowFieldW * kGlowFieldH * 4);
    field.SetPlacement(p);
    field.Compute(picture, bars, 0.0f, neutral, out.data());
    return out;
}
static float At(const std::vector<float>& f, int x, int y, int k = 0) { return f[(y * kGlowFieldW + x) * 4 + k]; }

static void Light() {
    const GlowPlacement p = PlaceGlow(3.2f, 1.8f, 0.0f, 0.05f);
    static GlowField field;
    const auto white = Field(field, p, nullptr, 0.0f, 1.0f);
    // 1 at the middle of the picture's lower edge, symmetric, falling outwards.
    const float edge = p.marginY / p.totalH() * kGlowFieldH - 0.5f;
    const int row = static_cast<int>(edge);
    CHECK(At(white, 24, row) < 1.0f && At(white, 24, row + 1) > 1.0f);
    CHECK(Near(At(white, 24, 2), At(white, 23, kGlowFieldH - 3)));
    for (int y = 1; y <= row; ++y) CHECK(At(white, 24, y) > At(white, 24, y - 1));
    // Red left half, blue right half: each side keeps its colour.
    std::vector<float> picture(kGlowGridW * kGlowGridH * 3, 0.0f);
    for (int i = 0; i < kGlowGridW * kGlowGridH; ++i) picture[i * 3 + (i % kGlowGridW < 16 ? 0 : 2)] = 1.0f;
    const auto two = Field(field, p, picture.data(), 0.0f, 0.0f);
    CHECK(At(two, 3, 15, 0) > 20 * At(two, 3, 15, 2) && At(two, 44, 15, 2) > 20 * At(two, 44, 15, 0));
    // Black bars: dark above the picture without the detection, as bright as without bars with it.
    std::vector<float> boxed(kGlowGridW * kGlowGridH * 3, 0.0f);
    for (int y = 5; y < kGlowGridH - 5; ++y) {
        for (int i = 0; i < kGlowGridW * 3; ++i) boxed[y * kGlowGridW * 3 + i] = 1.0f;
    }
    CHECK(At(Field(field, p, boxed.data(), 0.0f, 0.0f), 24, row) < 0.6f);
    CHECK(Near(At(Field(field, p, boxed.data(), 4.0f, 0.0f), 24, row), At(white, 24, row), 0.01f));
}

static void Fades() {
    GlowFader f;
    f.Step(GlowMode::kPicture, 0.3f, false, 0.05f);
    CHECK(f.level() == 0.0f);  // no picture yet
    float last = 0.0f, step = 0.0f;
    for (int i = 0; i < 60; ++i) {
        f.Step(GlowMode::kPicture, 0.3f, true, 1 / 72.0f);
        step = std::max(step, f.level() - last);
        last = f.level();
    }
    CHECK(Near(last, 0.3f) && step < 0.02f);
    f.Step(GlowMode::kNeutral, 0.1f, true, 1 / 72.0f);
    CHECK(f.neutral > 0.0f && f.neutral < 0.1f && f.level() > 0.25f);  // crosses over
    for (int i = 0; i < 60; ++i) f.Step(GlowMode::kNeutral, 0.1f, true, 1 / 72.0f);
    CHECK(f.neutral == 1.0f && Near(f.level(), 0.1f));
    f.Step(GlowMode::kOff, 0.0f, true, 1 / 72.0f);
    CHECK(f.level() > 0.08f && f.neutral == 1.0f);  // keeps its colour while it goes
    for (int i = 0; i < 60; ++i) f.Step(GlowMode::kOff, 0.0f, true, 1 / 72.0f);
    CHECK(f.fade == 0.0f);
}

int main() {
    Placement();
    SmoothingAndCuts();
    NearBlack();
    BarDetection();
    Light();
    Fades();
    if (failures == 0) printf("glow_math: all passed\n");
    return failures == 0 ? 0 : 1;
}

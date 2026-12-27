// P7.3: see camp_model.h.
#include "camp_model.h"

#include <algorithm>
#include <array>
#include <cmath>

#include "camp_director.h"
#include "camp_layout.h"

namespace nuvioxr {
namespace env {
namespace camp {

namespace {

struct V3 {
    float x = 0, y = 0, z = 0;
};
V3 operator+(V3 a, V3 b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
V3 operator-(V3 a, V3 b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
V3 operator*(V3 a, float s) { return {a.x * s, a.y * s, a.z * s}; }
float Dot(V3 a, V3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
V3 Cross(V3 a, V3 b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }
V3 Normal(V3 a) {
    const float l = std::sqrt(Dot(a, a));
    return l > 1e-9f ? a * (1.0f / l) : V3{0, 1, 0};
}
V3 Lerp(V3 a, V3 b, float t) { return a + (b - a) * t; }

// Colours are written as sRGB hex; mixing happens in sRGB, as in a paint program.
struct Rgb {
    float r = 0, g = 0, b = 0;
};
constexpr Rgb Hex(uint32_t v) {
    return {static_cast<float>((v >> 16) & 255) / 255.0f, static_cast<float>((v >> 8) & 255) / 255.0f,
            static_cast<float>(v & 255) / 255.0f};
}
Rgb Lerp(Rgb a, Rgb b, float t) { return {Mix(a.r, b.r, t), Mix(a.g, b.g, t), Mix(a.b, b.b, t)}; }
Rgb Scale(Rgb a, float s) { return {a.r * s, a.g * s, a.b * s}; }

// The night palette. One hue family (blue to teal), the moon's cream and the fire's orange as the only accents.
constexpr Rgb kGroundDark = Hex(0x0E2230);
constexpr Rgb kGroundMid = Hex(0x143440);
constexpr Rgb kGroundMoon = Hex(0x24555A);
constexpr Rgb kGrassRoot = Hex(0x102A36);
constexpr Rgb kGrassTip = Hex(0x2B6261);
constexpr Rgb kGrassMoon = Hex(0x5C9C8E);
constexpr Rgb kGrassAlbedo = Hex(0x93874C);
constexpr Rgb kMist = Hex(0x2C4C68);
// The wood gets darker with depth: moonlight only reaches the first rows, the last ones are a silhouette.
constexpr Rgb kTreeFront = Hex(0x143440);
constexpr Rgb kTreeSecond = Hex(0x0F2836);
constexpr Rgb kTreeThird = Hex(0x0C1F2F);
constexpr Rgb kTreeBack = Hex(0x0A192A);
constexpr Rgb kTreeShade = Hex(0x08141F);  // between the trunks
constexpr Rgb kTreeRim = Hex(0x4A7F8A);
constexpr Rgb kHillNear = Hex(0x203B58);
constexpr Rgb kHillFar = Hex(0x294766);
constexpr Rgb kWoodTop = Hex(0x74767F);
constexpr Rgb kWoodRing = Hex(0x54586A);
constexpr Rgb kBarkDark = Hex(0x1A2230);
constexpr Rgb kBarkLight = Hex(0x36414F);
constexpr Rgb kBarkMoon = Hex(0x587280);
constexpr Rgb kWoodAlbedo = Hex(0xA9825C);
constexpr Rgb kBarkAlbedo = Hex(0x6B4B38);
constexpr Rgb kStone = Hex(0x1D2937);
constexpr Rgb kStoneMoon = Hex(0x50687A);
constexpr Rgb kStoneAlbedo = Hex(0x857468);
constexpr Rgb kCloth = Hex(0x3C465E);
constexpr Rgb kClothShade = Hex(0x2C364C);
constexpr Rgb kClothHem = Hex(0x1C2536);
constexpr Rgb kRope = Hex(0x55606C);
constexpr Rgb kBlack = Hex(0x000000);

uint8_t Byte(float v) { return static_cast<uint8_t>(Clamp01(v) * 255.0f + 0.5f); }
int8_t Signed(float v) { return static_cast<int8_t>(std::lround(std::max(-1.0f, std::min(1.0f, v)) * 127.0f)); }

float Hash(int x, int y) {
    uint32_t h = static_cast<uint32_t>(x) * 374761393u + static_cast<uint32_t>(y) * 668265263u;
    h = (h ^ (h >> 13)) * 1274126177u;
    return static_cast<float>((h ^ (h >> 16)) & 0xFFFFFFu) / 16777216.0f;
}
float Noise(float x, float y) {
    const float fx = std::floor(x), fy = std::floor(y);
    const int ix = static_cast<int>(fx), iy = static_cast<int>(fy);
    float u = x - fx, v = y - fy;
    u = u * u * (3 - 2 * u);
    v = v * v * (3 - 2 * v);
    return Mix(Mix(Hash(ix, iy), Hash(ix + 1, iy), u), Mix(Hash(ix, iy + 1), Hash(ix + 1, iy + 1), u), v);
}

V3 AzimuthDir(float azimuthDeg) {
    return {std::sin(azimuthDeg * kDeg), 0, -std::cos(azimuthDeg * kDeg)};
}
float AngleDiff(float a, float b) {
    float d = std::fmod(a - b, 360.0f);
    if (d > 180.0f) d -= 360.0f;
    if (d < -180.0f) d += 360.0f;
    return d;
}
// How much a spot looks towards the moon from the seat: 1 in its direction, 0 on the other side.
float MoonSide(float x, float z) {
    const float azimuth = std::atan2(x, -z) / kDeg;
    return 0.5f + 0.5f * std::cos(AngleDiff(azimuth, kMoonAzimuth) * kDeg);
}

struct Paint {
    Rgb color;
    Rgb albedo;
    float glow = 0;
    float sway = 0;  // metres
};

class Builder {
public:
    explicit Builder(Model& model) : m_(model), random_(20261225u) {}

    void Build() {
        Stump();
        Campfire();
        Grass();
        Flowers();
        ShoreDetails();
        ScreenFrame();
        Ground();
        Trees();
        Hills();
        Cloth();
        Lake();
        Sky();
        Horizon();
    }

private:
    Model& m_;
    Random random_;
    Chunk open_;

    // --- vertices, triangles, chunks ---
    uint32_t Add(V3 p, V3 n, const Paint& paint, float phase = 0) {
        Vertex v{};
        v.pos[0] = p.x;
        v.pos[1] = p.y;
        v.pos[2] = p.z;
        v.normal[0] = Signed(n.x);
        v.normal[1] = Signed(n.y);
        v.normal[2] = Signed(n.z);
        v.phase = static_cast<int8_t>(std::fmod(std::fabs(phase), 1.0f) * 127.0f);
        v.color[0] = Byte(paint.color.r);
        v.color[1] = Byte(paint.color.g);
        v.color[2] = Byte(paint.color.b);
        v.color[3] = Byte(paint.glow);
        v.albedo[0] = Byte(paint.albedo.r);
        v.albedo[1] = Byte(paint.albedo.g);
        v.albedo[2] = Byte(paint.albedo.b);
        v.albedo[3] = Byte(paint.sway / kSwayMetres);
        m_.vertices.push_back(v);
        return static_cast<uint32_t>(m_.vertices.size() - 1);
    }
    void Tri(uint32_t a, uint32_t b, uint32_t c) {
        m_.indices.push_back(a);
        m_.indices.push_back(b);
        m_.indices.push_back(c);
    }
    void Quad(uint32_t a, uint32_t b, uint32_t c, uint32_t d) {
        Tri(a, b, c);
        Tri(a, c, d);
    }
    void Begin() { open_.first = static_cast<uint32_t>(m_.indices.size()); }
    Chunk Close(float extra = 0.2f) {
        Chunk c = open_;
        c.count = static_cast<uint32_t>(m_.indices.size()) - c.first;
        V3 lo{1e9f, 1e9f, 1e9f}, hi{-1e9f, -1e9f, -1e9f};
        for (uint32_t i = c.first; i < c.first + c.count; ++i) {
            const float* p = m_.vertices[m_.indices[i]].pos;
            lo = {std::min(lo.x, p[0]), std::min(lo.y, p[1]), std::min(lo.z, p[2])};
            hi = {std::max(hi.x, p[0]), std::max(hi.y, p[1]), std::max(hi.z, p[2])};
        }
        const V3 mid = (lo + hi) * 0.5f, half = (hi - lo) * 0.5f;
        c.center[0] = mid.x;
        c.center[1] = mid.y;
        c.center[2] = mid.z;
        c.radius = std::sqrt(Dot(half, half)) + extra;
        return c;
    }
    void End() {
        const Chunk c = Close();
        if (c.count > 0) m_.chunks.push_back(c);
    }

    // Moonlight on a solid thing: soft wrap light from the moon, a little sky light from above.
    static Rgb Moonlit(Rgb dark, Rgb light, V3 n, float floor = 0.12f) {
        float d[3];
        Direction(kMoonAzimuth, 32.0f, d);
        const float moon = Clamp01(Dot(n, {d[0], d[1], d[2]}) * 0.75f + 0.25f);
        const float t = floor + (1.0f - floor) * (0.75f * moon * moon + 0.2f * Clamp01(n.y));
        return Lerp(dark, light, Clamp01(t));
    }

    // Tapered round bar with optional end cap.
    void Bar(V3 a, V3 b, float ra, float rb, int sides, Rgb dark, Rgb light, Rgb albedo, bool cap = false,
             Rgb capColor = {}, float glowA = 0, float glowB = 0) {
        const V3 axis = Normal(b - a);
        const V3 u = Normal(Cross(axis, std::fabs(axis.y) < 0.9f ? V3{0, 1, 0} : V3{1, 0, 0}));
        const V3 v = Cross(axis, u);
        std::vector<uint32_t> ia, ib;
        for (int i = 0; i <= sides; ++i) {
            const float t = 2.0f * kPi * static_cast<float>(i) / static_cast<float>(sides);
            const V3 n = u * std::cos(t) + v * std::sin(t);
            ia.push_back(Add(a + n * ra, n, {Moonlit(dark, light, n), albedo, glowA, 0}));
            ib.push_back(Add(b + n * rb, n, {Moonlit(dark, light, n), albedo, glowB, 0}));
        }
        for (int i = 0; i < sides; ++i) {
            const size_t k = static_cast<size_t>(i);
            Quad(ia[k], ia[k + 1], ib[k + 1], ib[k]);
        }
        if (!cap) return;
        const Paint face{Lerp(capColor, capColor, 0), kWoodAlbedo, glowB, 0};
        const Paint ring{Scale(capColor, 0.72f), Scale(kWoodAlbedo, 0.7f), glowB, 0};
        const uint32_t c = Add(b + axis * 0.004f, axis, ring);
        std::vector<uint32_t> inner, outer;
        for (int i = 0; i <= sides; ++i) {
            const float t = 2.0f * kPi * static_cast<float>(i) / static_cast<float>(sides);
            const V3 n = u * std::cos(t) + v * std::sin(t);
            inner.push_back(Add(b + n * (rb * 0.45f) + axis * 0.004f, axis, face));
            outer.push_back(Add(b + n * (rb * 0.97f) + axis * 0.002f, axis, face));
        }
        for (int i = 0; i < sides; ++i) {
            const size_t k = static_cast<size_t>(i);
            Tri(c, inner[k], inner[k + 1]);
            Quad(inner[k], outer[k], outer[k + 1], inner[k + 1]);
        }
    }

    void Stone(V3 c, V3 r, float turn, int around, int up, uint32_t seed) {
        std::vector<uint32_t> grid;
        for (int j = 0; j <= up; ++j) {
            const float e = (static_cast<float>(j) / static_cast<float>(up)) * kPi - kPi * 0.5f;
            for (int i = 0; i <= around; ++i) {
                const float a = 2.0f * kPi * static_cast<float>(i % around) / static_cast<float>(around);
                const float bump = 1.0f + 0.12f * std::sin(a * 2 + static_cast<float>(seed)) +
                                   0.08f * std::sin(a * 3 + e * 2 + static_cast<float>(seed) * 1.7f);
                // Slightly squared, so that it reads as a stone and not as a ball.
                const float ce = std::pow(std::max(0.0f, std::cos(e)), 0.62f);
                const V3 local{std::cos(a) * ce * r.x * bump, std::sin(e) * r.y, std::sin(a) * ce * r.z * bump};
                const V3 p{local.x * std::cos(turn) - local.z * std::sin(turn), local.y,
                           local.x * std::sin(turn) + local.z * std::cos(turn)};
                const V3 nl = Normal({local.x / (r.x * r.x), local.y / (r.y * r.y), local.z / (r.z * r.z)});
                const V3 n{nl.x * std::cos(turn) - nl.z * std::sin(turn), nl.y,
                           nl.x * std::sin(turn) + nl.z * std::cos(turn)};
                // Two tones with a short soft step between them, as in a cel; a little uneven like chipped rock.
                float m[3];
                Direction(kMoonAzimuth, 42.0f, m);
                const float facing = Dot(n, {m[0], m[1], m[2]}) + 0.10f * std::sin(a * 4 + static_cast<float>(seed) * 2.3f);
                const float lit = 0.22f * Clamp01(n.y) + 0.72f * Smooth(0.30f, 0.52f, facing);
                const float shade = 0.5f + 0.5f * Smooth(-0.6f, 0.3f, local.y / r.y);
                grid.push_back(Add(c + p, n, {Scale(Lerp(kStone, kStoneMoon, lit), shade), Scale(kStoneAlbedo, shade), 0, 0}));
            }
        }
        const uint32_t w = static_cast<uint32_t>(around + 1);
        for (uint32_t j = 0; j < static_cast<uint32_t>(up); ++j) {
            for (uint32_t i = 0; i < static_cast<uint32_t>(around); ++i) {
                Quad(grid[j * w + i], grid[(j + 1) * w + i], grid[(j + 1) * w + i + 1], grid[j * w + i + 1]);
            }
        }
    }

    // --- the seat ---
    static float StumpRadius(float a) {
        return 0.265f * (1.0f + 0.035f * std::sin(3 * a + 1.0f) + 0.025f * std::sin(5 * a + 0.4f) + 0.012f * std::sin(9 * a));
    }
    void Stump() {
        Begin();
        const V3 c{0.0f, 0, 0.06f};
        const float top = -0.74f;
        constexpr int kSides = 72;
        auto at = [&](float a, float r, float y) { return V3{c.x + std::cos(a) * r, y, c.z + std::sin(a) * r}; };
        // Cut face: flat rings, a little off centre as in real wood, a lighter outer wood and a dark bark rim.
        const std::array<float, 15> rings = {0.0f, 0.10f, 0.125f, 0.25f, 0.275f, 0.40f, 0.425f, 0.54f,
                                             0.565f, 0.67f, 0.695f, 0.80f, 0.82f, 0.925f, 1.0f};
        std::vector<uint32_t> before;
        for (size_t band = 0; band + 1 < rings.size(); ++band) {
            const bool line = band % 2 == 1;
            const bool bark = band + 2 == rings.size();
            std::vector<uint32_t> in, out;
            for (int i = 0; i <= kSides; ++i) {
                const float a = 2.0f * kPi * static_cast<float>(i) / kSides;
                auto point = [&](float r) {
                    const float wobble = 1.0f + 0.03f * std::sin(4 * a + r * 9.0f) * (1.0f - r);
                    V3 p = at(a, StumpRadius(a) * r * wobble, top - (r > 0.95f ? 0.012f : 0.0f));
                    p.x += 0.03f * (1.0f - r);
                    p.z -= 0.02f * (1.0f - r);
                    return p;
                };
                const float light = 0.88f + 0.12f * std::cos(a + 0.75f) * Smooth(0.1f, 0.5f, rings[band]);
                Rgb color = Scale(Lerp(kWoodRing, kWoodTop, line ? 0.0f : 0.55f + 0.45f * rings[band]), light);
                Rgb albedo = line ? Scale(kWoodAlbedo, 0.75f) : kWoodAlbedo;
                if (bark) {
                    color = Lerp(kBarkDark, kBarkMoon, 0.35f + 0.35f * std::cos(a + 0.75f));
                    albedo = kBarkAlbedo;
                }
                in.push_back(Add(point(rings[band]), {0, 1, 0}, {color, albedo, 0, 0}));
                out.push_back(Add(point(rings[band + 1]), {0, 1, 0}, {color, albedo, 0, 0}));
            }
            for (size_t i = 0; i < kSides; ++i) Quad(in[i], out[i], out[i + 1], in[i + 1]);
        }
        // Two drying cracks.
        for (float a : {0.7f, 3.5f}) {
            const Paint crack{Hex(0x2A3040), Scale(kBarkAlbedo, 0.5f), 0, 0};
            const float r = StumpRadius(a) * 0.93f;
            const V3 tip = at(a + 0.12f, r * 0.28f, top + 0.002f);
            const uint32_t t0 = Add(tip, {0, 1, 0}, crack), t1 = Add(at(a - 0.028f, r, top + 0.002f), {0, 1, 0}, crack),
                           t2 = Add(at(a + 0.028f, r, top + 0.002f), {0, 1, 0}, crack);
            Tri(t0, t1, t2);
        }
        // Bark: ridges that run down into the roots.
        constexpr int kBark = 96, kRows = 5;
        std::vector<uint32_t> grid;
        for (int j = 0; j <= kRows; ++j) {
            const float t = static_cast<float>(j) / kRows;
            for (int i = 0; i <= kBark; ++i) {
                const float a = 2.0f * kPi * static_cast<float>(i) / kBark;
                const float ridge = 0.5f + 0.5f * std::sin(a * 19.0f + 1.4f * std::sin(a * 4.0f) + t * 1.2f);
                const float roots = 0.5f + 0.5f * std::sin(a * 5.0f + 0.8f);
                const float r = StumpRadius(a) * (1.0f + 0.025f * ridge) + t * t * (0.03f + 0.16f * roots * roots * t);
                const V3 p0 = at(a, r, 0);
                const float y = Mix(top - 0.012f, GroundY(p0.x, p0.z) - 0.03f, t);
                const V3 n = Normal({std::cos(a), 0.25f * t, std::sin(a)});
                Rgb color = Scale(Moonlit(Lerp(kBarkDark, kBarkLight, ridge * 0.8f), kBarkMoon, n, 0.0f),
                                  Mix(1.0f, 0.62f, t));
                grid.push_back(Add({p0.x, y, p0.z}, n, {color, Scale(kBarkAlbedo, 0.6f + 0.5f * ridge), 0, 0}));
            }
        }
        const uint32_t w = kBark + 1;
        for (uint32_t j = 0; j < kRows; ++j) {
            for (uint32_t i = 0; i < kBark; ++i) Quad(grid[j * w + i], grid[(j + 1) * w + i], grid[(j + 1) * w + i + 1], grid[j * w + i + 1]);
        }
        // Three small mushrooms at the foot.
        for (int k = 0; k < 3; ++k) {
            const float a = -2.05f + 0.2f * static_cast<float>(k);
            const float r = 0.44f + 0.045f * static_cast<float>(k % 2);
            const V3 p = at(a, r, 0);
            const float g = GroundY(p.x, p.z), h = 0.075f + 0.03f * static_cast<float>((k + 1) % 2);
            Bar({p.x, g - 0.02f, p.z}, {p.x, g + h, p.z}, 0.011f, 0.008f, 8, Hex(0x59677A), Hex(0x93A6AF), Hex(0xC9B79C));
            Cap({p.x, g + h - 0.008f, p.z}, 0.034f + 0.008f * static_cast<float>((k + 1) % 2), 0.026f);
        }
        End();
    }
    void Cap(V3 c, float r, float h) {  // mushroom cap: a dome with a pale edge
        constexpr int kSides = 18, kUp = 4;
        std::vector<uint32_t> grid;
        for (int j = 0; j <= kUp; ++j) {
            const float e = 0.5f * kPi * static_cast<float>(j) / kUp;
            for (int i = 0; i <= kSides; ++i) {
                const float a = 2.0f * kPi * static_cast<float>(i) / kSides;
                const V3 n = Normal({std::cos(a) * std::cos(e), std::sin(e), std::sin(a) * std::cos(e)});
                const Rgb col = j == 0 ? Hex(0x7A8CA0) : Moonlit(Hex(0x3A2F42), Hex(0x7E6470), n);
                grid.push_back(Add({c.x + std::cos(a) * std::cos(e) * r, c.y + std::sin(e) * h, c.z + std::sin(a) * std::cos(e) * r},
                                   n, {col, Hex(0xB0603C), 0, 0}));
            }
        }
        const uint32_t w = kSides + 1;
        for (uint32_t j = 0; j < kUp; ++j) {
            for (uint32_t i = 0; i < kSides; ++i) Quad(grid[j * w + i], grid[(j + 1) * w + i], grid[(j + 1) * w + i + 1], grid[j * w + i + 1]);
        }
    }

    // --- campfire ---
    void Campfire() {
        Begin();
        const float g = GroundY(kFireX, kFireZ);
        const V3 c{kFireX, g, kFireZ};
        constexpr int kStones = 11;
        for (int i = 0; i < kStones; ++i) {
            const float a = 2.0f * kPi * (static_cast<float>(i) + 0.25f * random_.Unit()) / kStones;
            const float r = 0.47f + 0.03f * random_.Unit();
            const float s = random_.Range(0.095f, 0.14f);
            const float x = c.x + std::cos(a) * r, z = c.z + std::sin(a) * r;
            Stone({x, GroundY(x, z) + s * 0.32f, z}, {s * 1.15f, s * 0.8f, s * 0.92f}, a + 1.57f, 16, 8, static_cast<uint32_t>(i) + 3);
        }
        // Bed of ash and coals.
        constexpr int kSides = 28;
        const uint32_t mid = Add({c.x, g + 0.05f, c.z}, {0, 1, 0}, {Hex(0xFF7A2A), Hex(0x4A4040), 0.75f, 0});
        std::vector<uint32_t> in, out;
        for (int i = 0; i <= kSides; ++i) {
            const float a = 2.0f * kPi * static_cast<float>(i) / kSides;
            const float w = 0.2f + 0.035f * std::sin(a * 5) + 0.02f * std::sin(a * 9 + 1);
            in.push_back(Add({c.x + std::cos(a) * w, g + 0.045f, c.z + std::sin(a) * w}, {0, 1, 0}, {Hex(0x7A2412), Hex(0x4A4040), 0.45f, 0}));
            out.push_back(Add({c.x + std::cos(a) * 0.44f, g + 0.02f, c.z + std::sin(a) * 0.44f}, {0, 1, 0}, {Hex(0x141B24), Hex(0x4A4444), 0, 0}));
        }
        for (size_t i = 0; i < kSides; ++i) {
            Tri(mid, in[i], in[i + 1]);
            Quad(in[i], out[i], out[i + 1], in[i + 1]);
        }
        for (int i = 0; i < 16; ++i) {  // coals
            const float a = random_.Range(0, 2 * kPi), r = 0.2f * std::sqrt(random_.Unit());
            const float s = random_.Range(0.018f, 0.036f);
            const V3 p{c.x + std::cos(a) * r, g + 0.055f, c.z + std::sin(a) * r};
            const Rgb hot = i % 3 == 0 ? Hex(0xFFB054) : (i % 3 == 1 ? Hex(0xF2602A) : Hex(0x9C2E16));
            CoalLump(p, s, hot, i % 3 == 2 ? 0.6f : 1.0f);
        }
        // Logs leaning together over the coals; their inner ends are charred and glow a little.
        for (int i = 0; i < 5; ++i) {
            const float a = 0.5f + 2.0f * kPi * static_cast<float>(i) / 5.0f + random_.Range(-0.15f, 0.15f);
            const V3 foot{c.x + std::cos(a) * 0.37f, g + 0.05f, c.z + std::sin(a) * 0.37f};
            const V3 head{c.x + std::cos(a + 2.7f) * 0.05f, g + 0.25f + 0.03f * static_cast<float>(i % 2), c.z + std::sin(a + 2.7f) * 0.05f};
            const V3 mid2 = Lerp(foot, head, 0.55f);
            Bar(head, mid2, 0.03f, 0.043f, 12, Hex(0x150F12), Hex(0x241C20), Hex(0x3A2A24), false, {}, 0, 0);
            Bar(mid2, foot, 0.043f, 0.05f, 12, kBarkDark, Lerp(kBarkDark, kBarkMoon, 0.55f), kBarkAlbedo, true, Scale(kWoodTop, 0.7f));
        }
        // A fallen trunk behind the fire.
        const V3 l0{-4.55f, 0, 0.35f}, l1{-3.95f, 0, -2.25f};
        const float y0 = GroundY(l0.x, l0.z) + 0.15f, y1 = GroundY(l1.x, l1.z) + 0.14f;
        Trunk({l0.x, y0, l0.z}, {l1.x, y1, l1.z}, 0.20f, 0.155f);
        Bar({-4.22f, GroundY(-4.22f, -1.1f) + 0.2f, -1.1f}, {-4.02f, GroundY(-4, -0.95f) + 0.47f, -0.92f}, 0.045f, 0.030f, 12,
            kBarkDark, Lerp(kBarkDark, kBarkMoon, 0.6f), kBarkAlbedo, true, Scale(kWoodTop, 0.8f));
        End();
    }
    // A lying trunk: uneven outline, long bark ridges, moss on top, a sawn end.
    void Trunk(V3 a, V3 b, float ra, float rb) {
        constexpr int kSides = 60, kRows = 14;
        const V3 axis = Normal(b - a), side = Normal(Cross(axis, {0, 1, 0})), up = Cross(side, axis);
        std::vector<uint32_t> grid;
        for (int j = 0; j <= kRows; ++j) {
            const float t = static_cast<float>(j) / kRows;
            const V3 c = Lerp(a, b, t) + up * (0.02f * std::sin(t * 5.0f + 0.6f));
            const float knot = 0.028f * std::exp(-90.0f * (t - 0.72f) * (t - 0.72f)) + 0.02f * std::exp(-160.0f * (t - 0.2f) * (t - 0.2f));
            for (int i = 0; i <= kSides; ++i) {
                const float w = 2.0f * kPi * static_cast<float>(i) / kSides;
                const V3 n = side * std::cos(w) + up * std::sin(w);
                const float ridge = 0.5f + 0.5f * std::sin(w * 15.0f + 1.3f * std::sin(t * 9.0f + w * 2.0f));
                const float r = Mix(ra, rb, t) * (1.0f + 0.03f * std::sin(w * 3 + t * 4)) + knot + 0.007f * ridge;
                const float moss = Smooth(0.55f, 0.85f, n.y + 0.45f * (Noise(t * 9.0f, w * 1.6f) - 0.5f));
                Rgb color = Lerp(kBarkDark, kBarkMoon, Clamp01(0.12f + 0.30f * ridge) * (0.45f + 0.55f * Clamp01(n.y + 0.2f)));
                color = Lerp(color, Lerp(kGrassRoot, kGrassTip, 0.75f), 0.85f * moss);
                const Rgb albedo = Lerp(Scale(kBarkAlbedo, 0.55f + 0.5f * ridge), kGrassAlbedo, 0.7f * moss);
                grid.push_back(Add(c + n * r, n, {Scale(color, 0.6f + 0.4f * Smooth(-0.8f, 0.1f, n.y)), albedo, 0, 0}));
            }
        }
        const uint32_t w = kSides + 1;
        for (uint32_t j = 0; j < kRows; ++j) {
            for (uint32_t i = 0; i < kSides; ++i) Quad(grid[j * w + i], grid[j * w + i + 1], grid[(j + 1) * w + i + 1], grid[(j + 1) * w + i]);
        }
        const V3 ends[2] = {a, b};
        for (int e = 0; e < 2; ++e) {
            const V3 out = e == 0 ? axis * -1.0f : axis;
            const V3 c = ends[e] + up * (0.02f * std::sin(static_cast<float>(e) * 5.0f + 0.6f)) + out * 0.004f;
            const float r = (e == 0 ? ra : rb) * 0.98f;
            const std::array<float, 7> rings = {0.0f, 0.22f, 0.30f, 0.56f, 0.63f, 0.90f, 1.02f};
            for (size_t k = 0; k + 1 < rings.size(); ++k) {
                const Rgb color = k == 5 ? kBarkDark : Scale(k % 2 == 1 ? kWoodRing : kWoodTop, 0.62f);
                const Paint paint{color, k == 5 ? kBarkAlbedo : Scale(kWoodAlbedo, k % 2 == 1 ? 0.75f : 1.0f), 0, 0};
                uint32_t i0 = 0, o0 = 0;
                for (int i = 0; i <= 36; ++i) {
                    const float q = 2.0f * kPi * static_cast<float>(i) / 36.0f;
                    const V3 d = side * std::cos(q) + up * std::sin(q);
                    const uint32_t i1 = Add(c + d * (r * rings[k]), out, paint), o1 = Add(c + d * (r * rings[k + 1]), out, paint);
                    if (i > 0) Quad(i0, o0, o1, i1);
                    i0 = i1;
                    o0 = o1;
                }
            }
        }
    }
    void CoalLump(V3 c, float s, Rgb hot, float glow) {
        std::vector<uint32_t> grid;
        for (int j = 0; j <= 4; ++j) {
            const float e = kPi * static_cast<float>(j) / 4.0f - kPi * 0.5f;
            for (int i = 0; i <= 8; ++i) {
                const float a = 2.0f * kPi * static_cast<float>(i) / 8.0f;
                const V3 n = Normal({std::cos(a) * std::cos(e), std::sin(e), std::sin(a) * std::cos(e)});
                grid.push_back(Add(c + V3{n.x * s * 1.2f, n.y * s * 0.8f, n.z * s}, n,
                                   {Scale(hot, 0.65f + 0.35f * Clamp01(n.y)), Hex(0x3A3030), glow, 0}));
            }
        }
        for (uint32_t j = 0; j < 4; ++j) {
            for (uint32_t i = 0; i < 8; ++i) Quad(grid[j * 9 + i], grid[(j + 1) * 9 + i], grid[(j + 1) * 9 + i + 1], grid[j * 9 + i + 1]);
        }
    }

    // --- meadow ---
    static Rgb GroundColor(float x, float z) {
        const float r = std::sqrt(x * x + z * z);
        const float side = MoonSide(x, z);
        const float patch = Noise(x * 0.22f + 31, z * 0.22f + 7) * 0.65f + Noise(x * 0.6f + 5, z * 0.6f + 19) * 0.35f;
        Rgb c = Lerp(kGroundDark, kGroundMid, Smooth(0.25f, 0.75f, patch));
        c = Lerp(c, kGroundMoon, 0.55f * side * side * Smooth(0.35f, 0.8f, patch) + 0.15f * side * side);
        c = Lerp(c, kMist, 0.55f * Smooth(16.0f, 46.0f, r));
        const float lake = LakeDistance(x, z);
        c = Lerp(c, Hex(0x0C1D2A), 0.6f * (1.0f - Smooth(0.0f, 1.6f, lake)));
        // Contact shade around the stump, the fire's stones and the screen's feet.
        const float seat = std::sqrt(x * x + (z - 0.06f) * (z - 0.06f));
        const float fire = std::sqrt((x - kFireX) * (x - kFireX) + (z - kFireZ) * (z - kFireZ));
        c = Scale(c, 0.55f + 0.45f * Smooth(0.25f, 0.85f, seat));
        c = Scale(c, 0.6f + 0.4f * Smooth(0.45f, 1.0f, fire));
        return c;
    }
    static V3 GroundNormal(float x, float z) {
        const float e = 0.1f;
        return Normal({GroundY(x - e, z) - GroundY(x + e, z), 2 * e, GroundY(x, z - e) - GroundY(x, z + e)});
    }
    void Ground() {
        constexpr std::array<float, 34> radii = {0.2f, 0.4f, 0.6f, 0.85f, 1.1f, 1.4f, 1.75f, 2.1f, 2.45f, 2.8f, 3.15f, 3.5f,
                                                 3.9f, 4.4f, 5.0f, 5.6f, 6.2f, 6.8f, 7.4f, 8.1f, 9.0f, 10.0f, 11.3f, 13.0f,
                                                 15.0f, 17.5f, 20.5f, 24.0f, 28.0f, 33.0f, 40.0f, 50.0f, 66.0f, 100.0f};
        constexpr int kSectors = 8, kPer = 16;
        for (int s = 0; s < kSectors; ++s) {
            Begin();
            std::vector<uint32_t> last;
            for (float r : radii) {
                std::vector<uint32_t> row;
                for (int i = 0; i <= kPer; ++i) {
                    const float a = 2 * kPi * static_cast<float>(s * kPer + i) / (kSectors * kPer);
                    const float x = std::sin(a) * r, z = -std::cos(a) * r;
                    row.push_back(Add({x, GroundY(x, z), z}, GroundNormal(x, z), {GroundColor(x, z), Scale(kGrassAlbedo, 0.62f), 0, 0}));
                }
                if (!last.empty()) {
                    for (size_t i = 0; i < kPer; ++i) Quad(last[i], last[i + 1], row[i + 1], row[i]);
                }
                last = row;
            }
            End();
        }
    }

    // One blade: a curved, tapering strip of `rows` steps that ends in a point.
    void Blade(V3 foot, float height, float width, float turn, float lean, int rows, Rgb root, Rgb tip, float phase) {
        const V3 out{std::cos(turn), 0, std::sin(turn)};        // where it leans to
        const V3 across{-out.z, 0, out.x};
        // Turned towards the viewer, so that no blade is seen edge-on as a flickering line.
        const V3 view = Normal({foot.x, 0, foot.z});
        const V3 flat{-view.z, 0, view.x};
        const V3 wide = Normal(across * (Dot(across, flat) < 0 ? -0.35f : 0.35f) + flat);
        uint32_t l = 0, r = 0;
        for (int j = 0; j <= rows; ++j) {
            const float t = static_cast<float>(j) / static_cast<float>(rows);
            const float bend = t * t * lean;
            const V3 p = foot + out * (bend * height) + V3{0, height * (t - 0.28f * bend), 0};
            const float w = width * 0.5f * (1.0f - t * t) * (0.75f + 0.6f * t);
            const Rgb c = Lerp(root, tip, t * (0.35f + 0.65f * t));
            // The foot has the ground's own surface, so that it melts into it in any light.
            const Paint paint{c, Lerp(Scale(kGrassAlbedo, 0.62f), kGrassAlbedo, t), 0, 0.045f * t * t};
            const V3 n = Normal(Lerp(V3{0, 1, 0}, V3{0, 1, 0} + out * 0.35f - view * 0.25f, t));
            if (j == rows) {
                Tri(l, r, Add(p, n, paint, phase));
            } else {
                const uint32_t nl = Add(p - wide * w, n, paint, phase), nr = Add(p + wide * w, n, paint, phase);
                if (j > 0) Quad(l, r, nr, nl);
                l = nl;
                r = nr;
            }
        }
    }
    static bool GrassAllowed(float x, float z) {
        const float seat = std::sqrt(x * x + (z - 0.06f) * (z - 0.06f));
        const float fire = std::sqrt((x - kFireX) * (x - kFireX) + (z - kFireZ) * (z - kFireZ));
        if (seat < 0.42f || fire < 0.72f || LakeDistance(x, z) < 0.25f) return false;
        // Not through the fallen trunk.
        const float t = Clamp01((z - 0.35f) / (-2.25f - 0.35f));
        return std::fabs(x - Mix(-4.55f, -3.95f, t)) > 0.2f || z > 0.5f || z < -2.4f;
    }
    struct Tuft {
        float x, z, size;
        int blades, rows;
        float width;
    };
    void Grass() {
        // Tufts gather in patches with calm ground between them: painted meadow, not a lawn. Bigger, fewer and closer
        // to the ground's colour with distance.
        struct Band { float r0, r1, perM2, size; int blades, rows; float width; };
        const std::array<Band, 6> bands = {{{0.42f, 2.1f, 21.0f, 0.17f, 7, 3, 0.017f},
                                            {2.1f, 4.4f, 10.0f, 0.21f, 7, 3, 0.022f},
                                            {4.4f, 8.5f, 4.6f, 0.26f, 6, 2, 0.031f},
                                            {8.5f, 15.0f, 1.45f, 0.36f, 6, 2, 0.050f},
                                            {15.0f, 27.0f, 0.36f, 0.50f, 5, 1, 0.095f},
                                            {0.42f, 6.0f, 34.0f, 0.085f, 3, 1, 0.015f}}};  // short undergrowth in the same patches
        for (const Band& band : bands) {
            const int sectors = band.r1 < 2.0f ? 1 : 10;
            std::vector<std::vector<Tuft>> cells(static_cast<size_t>(sectors));
            const float area = kPi * (band.r1 * band.r1 - band.r0 * band.r0);
            const int count = static_cast<int>(area * band.perM2);
            const bool low = band.size < 0.1f;
            const float stray = low ? -0.25f : 0.04f;  // single tufts outside the patches
            for (int i = 0; i < count; ++i) {
                const float r = std::sqrt(Mix(band.r0 * band.r0, band.r1 * band.r1, random_.Unit()));
                const float a = random_.Unit() * 2 * kPi;
                const float x = std::sin(a) * r, z = -std::cos(a) * r;
                const float patch = Noise(x * 0.55f + 11, z * 0.55f + 3);
                if (!GrassAllowed(x, z) || random_.Unit() > Smooth(0.34f, 0.66f, patch) + stray) continue;
                const float size = band.size * (0.65f + 0.7f * patch) * random_.Range(0.8f, 1.2f);
                cells[static_cast<size_t>(a / (2 * kPi) * static_cast<float>(sectors)) % cells.size()].push_back(
                    {x, z, size, band.blades, band.rows, band.width});
            }
            for (const auto& cell : cells) {
                Begin();
                for (const Tuft& tuft : cell) PlantTuft(tuft);
                End();
            }
        }
    }
    void PlantTuft(const Tuft& tuft) {
        const float r = std::sqrt(tuft.x * tuft.x + tuft.z * tuft.z);
        const Rgb ground = GroundColor(tuft.x, tuft.z);
        const float side = MoonSide(tuft.x, tuft.z);
        const float far = Smooth(5.0f, 26.0f, r);
        const float phase = Noise(tuft.x * 0.15f, tuft.z * 0.15f);
        for (int b = 0; b < tuft.blades; ++b) {
            const float turn = 2 * kPi * (static_cast<float>(b) + random_.Unit()) / static_cast<float>(tuft.blades);
            const float spread = tuft.size * 0.55f * random_.Unit();
            const float x = tuft.x + std::cos(turn) * spread, z = tuft.z + std::sin(turn) * spread;
            const float height = tuft.size * random_.Range(0.6f, 1.15f);
            // A few blades catch the moon; the rest stays close to the ground tone.
            const float moon = tuft.size < 0.14f ? 0.05f : random_.Unit() < 0.16f + 0.2f * side ? 0.35f + 0.5f * side : 0.08f + 0.2f * side;
            Rgb tip = Lerp(kGrassTip, kGrassMoon, moon);
            tip = Lerp(tip, Lerp(ground, kGrassTip, 0.45f), std::max(0.75f * far, tuft.size < 0.14f ? 0.5f : 0.0f));
            Blade({x, GroundY(x, z) - 0.015f, z}, height, tuft.width * random_.Range(0.8f, 1.25f), turn,
                  random_.Range(0.25f, 0.85f), tuft.rows, Scale(ground, 0.94f), tip,
                  phase + 0.05f * random_.Unit());
        }
    }
    void Flowers() {
        Begin();
        for (int cluster = 0; cluster < 13; ++cluster) {
            const float a = random_.Range(-175.0f, 175.0f), r = random_.Range(1.3f, 5.2f);
            const V3 d = AzimuthDir(a);
            const int n = 3 + static_cast<int>(random_.Unit() * 4);
            for (int i = 0; i < n; ++i) {
                const float x = d.x * r + random_.Range(-0.35f, 0.35f), z = d.z * r + random_.Range(-0.35f, 0.35f);
                if (!GrassAllowed(x, z)) continue;
                const float h = random_.Range(0.13f, 0.24f), g = GroundY(x, z);
                const V3 view = Normal({x, 0, z});
                const V3 side{-view.z, 0, view.x};
                const V3 head{x + random_.Range(-0.03f, 0.03f), g + h, z};
                const Paint stalk{Lerp(kGrassRoot, kGrassTip, 0.6f), Scale(kGrassAlbedo, 0.8f), 0, 0.02f};
                const float w = 0.0045f + 0.0012f * r;
                const V3 n1 = Normal(V3{0, 1, 0} - view * 0.6f);
                Tri(Add(V3{x, g - 0.02f, z} - side * w, n1, stalk), Add(V3{x, g - 0.02f, z} + side * w, n1, stalk), Add(head, n1, stalk));
                // Five round petals facing up and a little towards the viewer.
                const V3 up = Cross(side, n1);
                const float size = random_.Range(0.017f, 0.026f) * (1.0f + 0.06f * r);
                const float dim = cluster % 3 == 0 ? 0.8f : 1.0f;
                const Paint petal{Scale(Hex(0x9FB6CE), dim), Hex(0xD8D0D8), 0, 0.02f}, base{Scale(Hex(0x6E88AC), dim), Hex(0xB0A8B8), 0, 0.02f};
                const uint32_t c = Add(head + n1 * 0.002f, n1, base);
                const float turn = random_.Range(0, 6.28f);
                for (int p = 0; p < 5; ++p) {
                    const float t = turn + 2 * kPi * static_cast<float>(p) / 5.0f;
                    auto at = [&](float da, float rr) { return head + (side * std::cos(t + da) + up * std::sin(t + da)) * (size * rr); };
                    const uint32_t q0 = Add(at(-0.5f, 0.72f), n1, petal), q1 = Add(at(-0.22f, 1.0f), n1, petal),
                                   q2 = Add(at(0.22f, 1.0f), n1, petal), q3 = Add(at(0.5f, 0.72f), n1, petal);
                    Tri(c, q0, q1);
                    Tri(c, q1, q2);
                    Tri(c, q2, q3);
                }
                const Paint heart{Hex(0xE8D9A8), Hex(0xFFE09A), 0, 0.02f};
                const uint32_t hc = Add(head + n1 * 0.006f, n1, heart);
                uint32_t prev = 0;
                for (int p = 0; p <= 6; ++p) {
                    const float t = 2 * kPi * static_cast<float>(p) / 6.0f;
                    const uint32_t v = Add(head + n1 * 0.005f + (side * std::cos(t) + up * std::sin(t)) * (size * 0.26f), n1, heart);
                    if (p > 0) Tri(hc, prev, v);
                    prev = v;
                }
            }
        }
        End();
    }

    // --- shore: a light water line, reeds, a few stones ---
    static V3 LakePoint(float along, float across) {
        return {kLakeX + along * kLakeAxisX - across * kLakeAxisZ, kWaterY, kLakeZ + along * kLakeAxisZ + across * kLakeAxisX};
    }
    static float ShoreRadius(float angle) {  // distance from the lake's centre at which LakeDistance is 0
        float lo = 0.5f, hi = 1.5f;
        for (int i = 0; i < 24; ++i) {
            const float mid = 0.5f * (lo + hi);
            const V3 p = LakePoint(std::cos(angle) * kLakeA * mid, std::sin(angle) * kLakeB * mid);
            (LakeDistance(p.x, p.z) < 0 ? lo : hi) = mid;
        }
        return lo;
    }
    // A point of the shore, moved by offset metres at right angles to it (positive: on to the land).
    static V3 ShorePoint(float angle, float offset) {
        const float s = ShoreRadius(angle);
        const V3 p = LakePoint(std::cos(angle) * kLakeA * s, std::sin(angle) * kLakeB * s);
        constexpr float e = 0.05f;
        const V3 n = Normal({LakeDistance(p.x + e, p.z) - LakeDistance(p.x - e, p.z), 0,
                             LakeDistance(p.x, p.z + e) - LakeDistance(p.x, p.z - e)});
        return p + n * offset;
    }
    void ShoreDetails() {
        Begin();
        constexpr int kSteps = 270;
        uint32_t a0 = 0, b0 = 0;
        for (int i = 0; i <= kSteps; ++i) {
            const float angle = 2 * kPi * static_cast<float>(i) / kSteps;
            const float w = 0.05f + 0.11f * Noise(angle * 14, 2);
            const V3 in = ShorePoint(angle, -w), out = ShorePoint(angle, 0.10f);
            const float d = std::sqrt(in.x * in.x + in.z * in.z);
            const Rgb c = Lerp(Hex(0x4F7F92), Hex(0x3A5C78), Smooth(10, 60, d));
            const uint32_t a = Add({in.x, kWaterY + 0.008f, in.z}, {0, 1, 0}, {c, kBlack, 0, 0});
            const uint32_t b = Add({out.x, kWaterY + 0.035f, out.z}, {0, 1, 0}, {Lerp(c, kGroundMid, 0.4f), kBlack, 0, 0});
            if (i > 0) Quad(a0, b0, b, a);
            a0 = a;
            b0 = b;
        }
        End();
        Begin();
        // Reeds in groups on the near shore; the view to the moon's reflection stays open.
        for (float azimuth : {56.0f, 60.0f, 69.0f, 73.0f, 87.0f, 91.0f, 108.0f, 113.0f, 128.0f}) {
            const V3 d = AzimuthDir(azimuth);
            float r = 4.0f;
            while (r < 40.0f && LakeDistance(d.x * r, d.z * r) > 0.1f) r += 0.05f;
            if (r >= 40.0f) continue;
            const int n = 11 + static_cast<int>(random_.Unit() * 7);
            for (int i = 0; i < n; ++i) {
                const float x = d.x * r + random_.Range(-0.55f, 0.55f), z = d.z * r + random_.Range(-0.55f, 0.55f);
                const float h = random_.Range(0.55f, 1.15f), turn = random_.Range(0, 6.28f);
                const float g = std::max(GroundY(x, z), kWaterY) - 0.05f;
                const Rgb tip = Lerp(kGrassTip, kGrassMoon, random_.Range(0.2f, 0.8f));
                Blade({x, g, z}, h, 0.05f, turn, random_.Range(0.1f, 0.5f), 3, Hex(0x0F2733), tip, 0.1f * random_.Unit());
                if (i % 4 != 0) continue;
                const V3 top{x + 0.05f, g + h * 1.12f, z};
                Bar({x, g, z}, top, 0.011f, 0.009f, 5, Hex(0x1C3A44), kGrassMoon, kGrassAlbedo);
                Bar({x + 0.036f, g + h * 0.86f, z}, {x + 0.046f, g + h * 1.03f, z}, 0.028f, 0.026f, 8, Hex(0x1D2028), Hex(0x5B5F66), kBarkAlbedo);
            }
        }
        for (float azimuth : {53.0f, 64.0f, 78.0f, 81.0f, 98.0f, 102.5f}) {
            const V3 d = AzimuthDir(azimuth);
            float r = 4.0f;
            while (r < 40.0f && LakeDistance(d.x * r, d.z * r) > 0.0f) r += 0.05f;
            const float s = random_.Range(0.13f, 0.3f);
            Stone({d.x * r, kWaterY + s * 0.25f, d.z * r}, {s * 1.3f, s * 0.7f, s}, azimuth, 18, 9, static_cast<uint32_t>(azimuth));
        }
        End();
    }

    // --- the projector screen ---
    static constexpr float kMargin = 0.16f;     // cloth around the 16:9 picture
    static constexpr float kPoleX = kScreenWidth * 0.5f + 0.50f;
    static constexpr float kPoleZ = kScreenZ - 0.10f;
    static constexpr float kPoleTop = kScreenCenterY + kScreenHeight * 0.5f + 0.42f;
    static constexpr int kTiesSide = 5, kTiesTop = 9;
    static V3 ClothPoint(float u, float v) {  // u, v: -1..1; the edge is drawn in a little between the ties
        const float hw = kScreenWidth * 0.5f + kMargin, hh = kScreenHeight * 0.5f + kMargin;
        const float sagX = 0.045f * std::fabs(std::sin((v + 1) * 0.5f * (kTiesSide - 1) * kPi));
        const float sagY = 0.045f * std::fabs(std::sin((u + 1) * 0.5f * (kTiesTop - 1) * kPi));
        const float edgeX = u * u * u * u * u * u * u * u, edgeY = v * v * v * v * v * v * v * v;
        return {u * hw - (u < 0 ? -1.0f : 1.0f) * sagX * edgeX, kScreenCenterY + v * hh - (v < 0 ? -1.0f : 1.0f) * sagY * edgeY,
                kScreenZ - 0.03f - 0.02f * (1 - u * u)};
    }
    void Cloth() {
        Begin();
        constexpr int kX = 64, kY = 16;
        std::vector<uint32_t> grid;
        for (int j = 0; j <= kY; ++j) {
            const float v = 2.0f * static_cast<float>(j) / kY - 1.0f;
            for (int i = 0; i <= kX; ++i) {
                const float u = 2.0f * static_cast<float>(i) / kX - 1.0f;
                // Soft folds that run from the ties inwards and fade out.
                const float fold = std::sin((u + 1) * 0.5f * (kTiesTop - 1) * 2 * kPi) * v * v * v * v * 0.5f +
                                   std::sin((v + 1) * 0.5f * (kTiesSide - 1) * 2 * kPi) * u * u * u * u * u * u * 0.5f;
                Rgb c = Lerp(kClothShade, kCloth, Clamp01(0.55f + 0.25f * v + 0.15f * u + 0.18f * fold));
                grid.push_back(Add(ClothPoint(u, v), {0, 0, 1}, {c, Hex(0xC8C4BC), 0, 0}));
            }
        }
        const uint32_t w = kX + 1;
        for (uint32_t j = 0; j < kY; ++j) {
            for (uint32_t i = 0; i < kX; ++i) Quad(grid[j * w + i], grid[j * w + i + 1], grid[(j + 1) * w + i + 1], grid[(j + 1) * w + i]);
        }
        m_.cloth = Close();
    }
    void ScreenFrame() {
        Begin();
        const Rgb dark = Hex(0x1F2732), light = Hex(0x5F7484);
        for (float side : {-1.0f, 1.0f}) {
            const float x = side * kPoleX, g = GroundY(x, kPoleZ);
            Bar({x, g - 0.1f, kPoleZ}, {x, kPoleTop, kPoleZ}, 0.062f, 0.05f, 20, dark, light, kBarkAlbedo, true, kWoodTop);
            for (float y : {kScreenCenterY + kScreenHeight * 0.5f + kMargin + 0.09f, kScreenCenterY - kScreenHeight * 0.5f - kMargin - 0.09f}) {
                Bar({x, y - 0.07f, kPoleZ}, {x, y + 0.07f, kPoleZ}, 0.072f, 0.072f, 20, Hex(0x2B3440), kRope, Hex(0x9A8A6A));  // lashing
            }
            // Guy ropes: outwards to the front and to the back.
            for (float dz : {1.1f, -1.9f}) {
                const float px = x + side * 1.55f, pz = kPoleZ + dz, pg = GroundY(px, pz);
                Bar({x, kPoleTop - 0.18f, kPoleZ}, {px, pg + 0.10f, pz}, 0.011f, 0.011f, 6, Scale(kRope, 0.6f), kRope, Hex(0x9A8A6A));
                Bar({px - side * 0.06f, pg - 0.05f, pz}, {px + side * 0.05f, pg + 0.17f, pz}, 0.022f, 0.026f, 8, dark, light, kBarkAlbedo, true, kWoodTop);
            }
        }
        const float barTop = kScreenCenterY + kScreenHeight * 0.5f + kMargin + 0.09f;
        const float barLow = kScreenCenterY - kScreenHeight * 0.5f - kMargin - 0.09f;
        Bar({-kPoleX - 0.16f, barTop, kPoleZ + 0.03f}, {kPoleX + 0.16f, barTop, kPoleZ + 0.03f}, 0.036f, 0.036f, 14, dark, light, kBarkAlbedo, true, kWoodTop);
        Bar({-kPoleX - 0.12f, barLow, kPoleZ + 0.03f}, {kPoleX + 0.12f, barLow, kPoleZ + 0.03f}, 0.03f, 0.03f, 14, dark, light, kBarkAlbedo, true, kWoodTop);
        // Ties and a dark hem.
        for (int i = 0; i < kTiesTop; ++i) {
            const float u = 2.0f * static_cast<float>(i) / (kTiesTop - 1) - 1.0f;
            for (float v : {-1.0f, 1.0f}) {
                const V3 p = ClothPoint(u, v);
                Bar(p + V3{0, -v * 0.03f, 0.012f}, {p.x, v > 0 ? barTop : barLow, kPoleZ + 0.05f}, 0.011f, 0.011f, 6, kRope, Hex(0x8494A0), Hex(0xB0A080));
            }
        }
        for (int i = 1; i + 1 < kTiesSide; ++i) {
            const float v = 2.0f * static_cast<float>(i) / (kTiesSide - 1) - 1.0f;
            for (float u : {-1.0f, 1.0f}) {
                const V3 p = ClothPoint(u, v);
                Bar(p + V3{-u * 0.03f, 0, 0.012f}, {u * kPoleX, p.y, kPoleZ + 0.05f}, 0.011f, 0.011f, 6, kRope, Hex(0x8494A0), Hex(0xB0A080));
            }
        }
        Hem();
        End();
    }
    void Hem() {
        constexpr int kX = 96, kY = 56;
        const Paint hem{kClothHem, Hex(0x50505A), 0, 0};
        auto strip = [&](bool horizontal, float side, int n) {
            uint32_t a0 = 0, b0 = 0;
            for (int i = 0; i <= n; ++i) {
                const float t = 2.0f * static_cast<float>(i) / static_cast<float>(n) - 1.0f;
                V3 out = horizontal ? ClothPoint(t, side) : ClothPoint(side, t);
                V3 in = out;
                const float w = 0.045f;
                if (horizontal) {
                    in.y -= side * w;
                    in.x *= 1.0f - w / (kScreenWidth * 0.5f);
                } else {
                    in.x -= side * w;
                    in.y = kScreenCenterY + (in.y - kScreenCenterY) * (1.0f - w / (kScreenHeight * 0.5f));
                }
                out.z += 0.008f;
                in.z += 0.008f;
                const uint32_t a = Add(out, {0, 0, 1}, hem), b = Add(in, {0, 0, 1}, hem);
                if (i > 0) Quad(a0, a, b, b0);
                a0 = a;
                b0 = b;
            }
        };
        strip(true, 1, kX);
        strip(true, -1, kX);
        strip(false, 1, kY);
        strip(false, -1, kY);
    }

    // --- forest ---
    static float Skyline(float azimuth) {  // taller and lower groups along the wood
        return 0.72f + 0.55f * Noise(azimuth * 0.055f + 40.0f, 1.5f);
    }
    struct TreeStyle {
        Rgb body, base, rim;
        float rimWidth;
        int tiers;
        float sway;
    };
    // A spruce as a paper cut: tiers with a hanging, slightly upturned edge, and a rim of light on the moon's side.
    void Spruce(float azimuth, float radius, float height, float width, const TreeStyle& style) {
        const V3 d = AzimuthDir(azimuth);
        const V3 right{-d.z, 0, d.x};
        const V3 foot{d.x * radius, GroundY(d.x * radius, d.z * radius) - 0.3f, d.z * radius};
        const float moonSide = AngleDiff(kMoonAzimuth, azimuth) >= 0 ? 1.0f : -1.0f;
        const float moonNear = 0.5f + 0.5f * std::cos(AngleDiff(kMoonAzimuth, azimuth) * kDeg);
        const float phase = random_.Unit();
        const float tilt = random_.Range(-0.02f, 0.02f);
        auto at = [&](float x, float y, float forward) {
            return foot + right * (x + tilt * y) + V3{0, y, 0} - d * forward;
        };
        auto paint = [&](float y, Rgb c) {
            const float up = y / height;
            const Rgb shaded = Lerp(style.base, c, Smooth(0.10f, 0.52f, up));
            return Paint{shaded, kBlack, 0, style.sway * up * up};
        };
        const V3 n = d * -1.0f;
        // Trunk.
        {
            const float w = width * 0.045f, y = height * 0.16f;
            Quad(Add(at(-w, 0, 0), n, paint(0, style.body), phase), Add(at(w, 0, 0), n, paint(0, style.body), phase),
                 Add(at(w, y, 0), n, paint(y, style.body), phase), Add(at(-w, y, 0), n, paint(y, style.body), phase));
        }
        const float skirt = 0.09f + 0.05f * random_.Unit();  // height of the lowest branches
        float apex = height;
        for (int i = 0; i < style.tiers; ++i) {
            const float f = static_cast<float>(i + 1) / static_cast<float>(style.tiers);
            const float low = height * Mix(1.0f, skirt, std::pow(f, 0.92f));
            const float tier = apex - low;
            for (float side : {-1.0f, 1.0f}) {
                const float w = width * 0.5f * std::pow(f, 0.88f) * random_.Range(0.84f, 1.12f);
                const float drop = random_.Range(-0.05f, 0.05f) * tier;
                struct P { float x, y; };
                const std::array<P, 4> edge = {{{0, apex}, {w * 0.30f, apex - tier * 0.52f}, {w * 0.68f, apex - tier * 0.86f}, {w, low + drop + tier * 0.03f}}};
                const std::array<P, 2> under = {{{w * 0.55f, low + tier * 0.03f}, {0, low + tier * 0.2f}}};
                const uint32_t mid = Add(at(0, low + tier * 0.45f, 0), n, paint(low + tier * 0.45f, style.body), phase);
                uint32_t prev = 0;
                for (size_t k = 0; k < 6; ++k) {
                    const P p = k < 4 ? edge[k] : under[k - 4];
                    const uint32_t v = Add(at(side * p.x, p.y, 0), n, paint(p.y, style.body), phase);
                    if (k > 0) Tri(mid, prev, v);
                    prev = v;
                }
                if (side != moonSide || style.rimWidth <= 0.0f) continue;
                const float rw = style.rimWidth * width * (0.35f + 0.65f * f);
                const float strength = (0.35f + 0.65f * moonNear) * (0.6f + 0.4f * (1.0f - f));
                uint32_t po = 0, pi = 0;
                for (size_t k = 0; k < 4; ++k) {
                    const P p = edge[k];
                    const float t = static_cast<float>(k) / 3.0f;
                    const float in = rw * std::sin(kPi * (0.12f + 0.80f * t));
                    const Rgb lit = Lerp(style.body, style.rim, strength);
                    const uint32_t o = Add(at(side * p.x, p.y, 0.12f), n, paint(p.y, lit), phase);
                    const uint32_t q = Add(at(side * std::max(0.0f, p.x - in), p.y - in * 0.25f, 0.12f), n, paint(p.y, lit), phase);
                    if (k > 0) Quad(po, o, q, pi);
                    po = o;
                    pi = q;
                }
            }
            apex = low + tier * 0.42f;
        }
    }
    // A leafy tree: a crown of overlapping round clumps, each with a crescent of moonlight on the moon's side.
    void Leafy(float azimuth, float radius, float height, const TreeStyle& style) {
        const V3 d = AzimuthDir(azimuth);
        const V3 right{-d.z, 0, d.x};
        const V3 foot{d.x * radius, GroundY(d.x * radius, d.z * radius) - 0.3f, d.z * radius};
        const float moonSide = AngleDiff(kMoonAzimuth, azimuth) >= 0 ? 1.0f : -1.0f;
        const float moonNear = 0.5f + 0.5f * std::cos(AngleDiff(kMoonAzimuth, azimuth) * kDeg);
        const float phase = random_.Unit();
        const V3 n = d * -1.0f;
        auto at = [&](float x, float y, float forward) { return foot + right * x + V3{0, y, 0} - d * forward; };
        auto paint = [&](float y, Rgb c) {
            const float up = y / height;
            return Paint{Lerp(style.base, c, Smooth(0.10f, 0.60f, up)), kBlack, 0, style.sway * up * up};
        };
        const float w = height * 0.028f;
        Quad(Add(at(-w, 0, 0), n, paint(0, style.body), phase), Add(at(w, 0, 0), n, paint(0, style.body), phase),
             Add(at(w, height * 0.5f, 0), n, paint(height * 0.3f, style.body), phase), Add(at(-w, height * 0.5f, 0), n, paint(height * 0.3f, style.body), phase));
        // Wide clumps below, a smaller one on top.
        struct Clump { float x, y, r; };
        const std::array<Clump, 8> clumps = {{{-0.24f, 0.38f, 0.14f}, {0.25f, 0.41f, 0.14f}, {0.0f, 0.42f, 0.18f}, {-0.17f, 0.56f, 0.16f},
                                              {0.18f, 0.58f, 0.15f}, {0.02f, 0.64f, 0.18f}, {-0.08f, 0.78f, 0.14f}, {0.08f, 0.85f, 0.13f}}};
        for (size_t k = 0; k < clumps.size(); ++k) {
            const float r = clumps[k].r * height * random_.Range(0.85f, 1.12f);
            const float cx = clumps[k].x * height + random_.Range(-0.03f, 0.03f) * height, cy = std::min(clumps[k].y * height, height - r * 0.9f);
            const Rgb leaves = Scale(style.body, random_.Range(0.84f, 1.10f));
            const float forward = 0.03f * static_cast<float>(k), seed = random_.Range(0, 6.28f);
            constexpr int kSides = 16;
            auto edge = [&](int i) {
                const float a = 2 * kPi * static_cast<float>(i % kSides) / kSides;
                const float q = r * (1.0f + 0.07f * std::sin(a * 5 + seed) + 0.04f * std::sin(a * 3 + seed * 2));
                return std::array<float, 3>{cx + std::cos(a) * q, cy + std::sin(a) * q * 0.88f, a};
            };
            const uint32_t mid = Add(at(cx, cy, forward), n, paint(cy, leaves), phase);
            uint32_t prev = 0, po = 0, pi = 0;
            for (int i = 0; i <= kSides; ++i) {
                const auto e = edge(i);
                const uint32_t v = Add(at(e[0], e[1], forward), n, paint(e[1], Scale(leaves, e[1] < cy ? 0.86f : 1.0f)), phase);
                if (i > 0) Tri(mid, prev, v);
                prev = v;
            }
            if (style.rimWidth <= 0.0f) continue;
            const Rgb lit = Lerp(style.body, style.rim, (0.35f + 0.50f * moonNear) * Smooth(0.2f, 0.7f, cy / height));
            for (int i = -3; i <= 4; ++i) {  // about 150 degrees round the upper side towards the moon
                const int side = moonSide > 0 ? i + kSides + 2 : kSides / 2 - i + kSides - 2;
                const auto e = edge(side);
                const float in = 1.0f - 0.17f * std::cos(static_cast<float>(i * 2 - 1) / 7.0f * kPi * 0.5f);
                const uint32_t o = Add(at(e[0], e[1], forward + 0.015f), n, paint(e[1], lit), phase);
                const uint32_t q = Add(at(cx + (e[0] - cx) * in, cy + (e[1] - cy) * in, forward + 0.015f), n, paint(e[1], lit), phase);
                if (i > -3) Quad(po, o, q, pi);
                po = o;
                pi = q;
            }
        }
    }
    // A closed wood in rows, near to far. The rows are planted by metres, not by degrees, so that the far shore is as thick
    // as the near edge; every tree has its own height, width, number of tiers and tone.
    void Trees() {
        constexpr int kSectors = 12;
        struct Row { float spacing, out, scatter, h0, h1, leafy; TreeStyle style; };
        const std::array<Row, 5> rows = {{
            {13.0f, -4.5f, 2.0f, 2.2f, 4.6f, 0.35f, {kTreeFront, kGroundDark, kTreeRim, 0.08f, 6, 0.10f}},  // young ones before the wood
            {2.3f, 0.0f, 1.6f, 5.0f, 10.5f, 0.11f, {kTreeFront, kTreeShade, kTreeRim, 0.075f, 7, 0.22f}},
            {2.2f, 4.5f, 1.5f, 8.0f, 13.5f, 0.06f, {kTreeSecond, kTreeShade, Lerp(kTreeRim, kTreeSecond, 0.45f), 0.06f, 7, 0.18f}},
            {2.3f, 9.0f, 1.6f, 10.5f, 16.0f, 0.0f, {kTreeThird, kTreeShade, Lerp(kTreeRim, kTreeThird, 0.75f), 0.05f, 6, 0.10f}},
            {2.2f, 13.5f, 1.5f, 12.5f, 18.5f, 0.0f, {kTreeBack, kTreeShade, kTreeBack, 0.0f, 6, 0.0f}},
        }};
        for (size_t k = 0; k < rows.size(); ++k) {
            const Row& row = rows[k];
            if (k > 0) Undergrowth(row.out - 0.6f, 1.2f + 0.10f * row.out, Lerp(row.style.base, row.style.body, 0.75f), row.style.base);
            float az = -180.0f;
            for (int s = 0; s < kSectors; ++s) {
                Begin();
                const float end = -180.0f + 360.0f * static_cast<float>(s + 1) / kSectors;
                while (az < end) {
                    const float edge = TreelineRadius(az);
                    // Across the lake the wood stands lower and less deep: the sky opens there, and the hills stay behind it.
                    const float far = Smooth(40.0f, 60.0f, edge);
                    const float r = edge + row.out * Mix(1.0f, 0.75f, far) + random_.Range(-row.scatter, row.scatter);
                    const V3 d = AzimuthDir(az);
                    const float u = random_.Unit();
                    const float h = Mix(row.h0, row.h1, u) * Skyline(az) * Mix(1.0f, 0.86f, far);
                    TreeStyle style = row.style;
                    const float tone = random_.Range(0.86f, 1.14f);
                    style.body = Scale(style.body, tone);
                    if (random_.Unit() < 0.35f) --style.tiers;
                    const bool young = k == 0;
                    if (!young || LakeDistance(d.x * r, d.z * r) > 1.5f) {
                        if (random_.Unit() < row.leafy) {
                            Leafy(az, r, h * 0.72f, style);
                        } else {
                            // From slim firs to broad old spruces.
                            const float slim = Mix(0.27f, 0.50f, random_.Unit() * random_.Unit()) * Mix(1.12f, 0.95f, u);
                            Spruce(az, r, h, h * slim, style);
                        }
                    }
                    // Along the edge, also where it runs back to the far end of the lake.
                    const float back = (TreelineRadius(az + 0.5f) - TreelineRadius(az - 0.5f)) / kDeg;
                    az += row.spacing * random_.Range(0.55f, 1.45f) / std::hypot(edge, back) / kDeg;
                }
                End();
            }
        }
        DarkWood();
    }
    // Behind the last row: the dark inside of the wood with a jagged top, so that no horizon shows between the trees.
    void DarkWood() {
        Begin();
        constexpr int kSteps = 600;
        uint32_t a0 = 0, b0 = 0;
        for (int i = 0; i <= kSteps; ++i) {
            const int k = i % kSteps;
            const float az = -180.0f + 360.0f * static_cast<float>(k) / kSteps;
            const V3 d = AzimuthDir(az);
            const float edge = TreelineRadius(az), far = Smooth(40.0f, 60.0f, edge);
            const float r = edge + 16.0f * Mix(1.0f, 0.75f, far);
            const float h = (k % 2 == 0 ? 12.0f + 3.0f * Hash(k, 7) : 9.5f + 1.5f * Hash(k, 8)) * Skyline(az) * Mix(1.0f, 0.86f, far);
            const V3 p{d.x * r, GroundY(d.x * r, d.z * r) - 0.4f, d.z * r};
            const uint32_t a = Add(p, d * -1.0f, {kTreeShade, kBlack, 0, 0});
            const uint32_t b = Add(p + V3{0, h, 0}, d * -1.0f, {Lerp(kTreeShade, kTreeBack, 0.8f), kBlack, 0, 0});
            if (i > 0) Quad(a0, a, b, b0);
            a0 = a;
            b0 = b;
        }
        End();
    }
    // Bushes that close the gaps under the trees: rounded tops of uneven size.
    void Undergrowth(float out, float height, Rgb body, Rgb base) {
        Begin();
        constexpr int kSteps = 720;
        uint32_t a0 = 0, b0 = 0;
        for (int i = 0; i <= kSteps; ++i) {
            const float az = -180.0f + 360.0f * static_cast<float>(i % kSteps) / kSteps;
            const V3 d = AzimuthDir(az);
            const float edge = TreelineRadius(az);
            const float r = edge + out * Mix(1.0f, 0.75f, Smooth(40.0f, 60.0f, edge));
            const float arc = az * kDeg * 34.0f + out * 3.7f;  // about metres along the edge
            const float bump = 0.55f * std::fabs(std::sin(arc * 0.83f)) + 0.45f * std::fabs(std::sin(arc * 0.47f + 1.0f));
            const float h = height * (0.45f + 0.8f * bump * (0.5f + Noise(arc * 0.35f, out)));
            const V3 p{d.x * r, GroundY(d.x * r, d.z * r) - 0.4f, d.z * r};
            const uint32_t a = Add(p, d * -1.0f, {base, kBlack, 0, 0});
            const uint32_t b = Add(p + V3{0, 0.4f + h, 0}, d * -1.0f, {body, kBlack, 0, 0});
            if (i > 0) Quad(a0, a, b, b0);
            a0 = a;
            b0 = b;
        }
        End();
    }
    static constexpr float kHillRadius = 100.0f;
    static float HillTop(float azimuth, int ridge) {  // tangent of the elevation
        const float a = azimuth * kDeg;
        const float open = 1.0f - 0.38f * std::exp(-0.0016f * AngleDiff(azimuth, kMoonAzimuth + 4) * AngleDiff(azimuth, kMoonAzimuth + 4));
        return open * (ridge == 0 ? 0.125f + 0.03f * std::sin(a * 2 + 0.7f) + 0.018f * std::sin(a * 5 + 1.9f) + 0.008f * std::sin(a * 11)
                          : 0.16f + 0.040f * std::sin(a * 3 - 0.5f) + 0.022f * std::sin(a * 7 + 0.3f) + 0.007f * std::sin(a * 17));
    }
    void Hills() {
        Begin();
        constexpr int kSteps = 192;
        for (int ridge = 0; ridge < 2; ++ridge) {
            const float r = ridge == 0 ? kHillRadius : kHillRadius + 6.0f;
            uint32_t a0 = 0, b0 = 0, c0 = 0;
            for (int i = 0; i <= kSteps; ++i) {
                const float az = -180.0f + 360.0f * static_cast<float>(i % kSteps) / kSteps;
                const V3 d = AzimuthDir(az);
                const float side = MoonSide(d.x, d.z);
                const Rgb body = Lerp(Scale(ridge == 0 ? kHillNear : kHillFar, 0.86f), ridge == 0 ? kHillNear : kHillFar, side);
                const float top = r * HillTop(az, ridge);
                const uint32_t a = Add({d.x * r, -4.0f, d.z * r}, {0, 1, 0}, {Lerp(body, Hex(0x3A5E7C), 0.7f), kBlack, 0, 0});
                const uint32_t b = Add({d.x * r, top * 0.55f, d.z * r}, {0, 1, 0}, {Lerp(body, Hex(0x3A5E7C), 0.25f), kBlack, 0, 0});
                const uint32_t c = Add({d.x * r, top, d.z * r}, {0, 1, 0}, {body, kBlack, 0, 0});
                if (i > 0) {
                    Quad(a0, a, b, b0);
                    Quad(b0, b, c, c0);
                }
                a0 = a;
                b0 = b;
                c0 = c;
            }
        }
        End();
    }

    // --- lake, sky ---
    // Seen at this flat angle the raised shore line appears up to this far out on the water, and it is what reads as the
    // shore: the moon's path must end there.
    static constexpr float kPathInset = 0.35f;
    void Lake() {
        constexpr uint32_t kSteps = 160;
        std::vector<float>& v = m_.lakeVertices;
        std::vector<uint32_t>& out = m_.lakeIndices;
        // The centre, a ring just inside the shore line, and one 25 cm past the shore, so that no gap opens under the bank.
        v = {kLakeX, kWaterY, kLakeZ};
        for (float offset : {-kPathInset, 0.25f}) {
            for (uint32_t i = 0; i <= kSteps; ++i) {
                const V3 p = ShorePoint(2 * kPi * static_cast<float>(i) / kSteps, offset);
                v.insert(v.end(), {p.x, kWaterY, p.z});
            }
        }
        for (uint32_t k = 1; k <= kSteps; ++k) out.insert(out.end(), {0u, k + 1, k});
        m_.lakeWaterIndices = static_cast<uint32_t>(out.size());
        for (uint32_t k = 1; k <= kSteps; ++k) {
            const uint32_t far = k + kSteps + 1;
            out.insert(out.end(), {k, k + 1, far + 1, k, far + 1, far});
        }
    }
    void AddSprite(V3 p, float size, SpriteKind kind, uint8_t id, Rgb color, float brightness, float phase) {
        const uint32_t first = static_cast<uint32_t>(m_.sprites.size());
        for (int k = 0; k < 4; ++k) {
            Sprite s{};
            s.pos[0] = p.x;
            s.pos[1] = p.y;
            s.pos[2] = p.z;
            s.size = size;
            s.corner[0] = k == 0 || k == 3 ? -127 : 127;
            s.corner[1] = k < 2 ? -127 : 127;
            s.kind = kind;
            s.id = id;
            s.color[0] = Byte(color.r);
            s.color[1] = Byte(color.g);
            s.color[2] = Byte(color.b);
            s.color[3] = Byte(brightness);
            s.phase = phase;
            m_.sprites.push_back(s);
        }
        for (uint32_t k : {0u, 1u, 2u, 0u, 2u, 3u}) m_.spriteIndices.push_back(first + k);
    }
    uint32_t CloudVertex(float az, float el, float brightness) {
        float d[3];
        Direction(az, el, d);
        Sprite s{};
        for (int i = 0; i < 3; ++i) s.pos[i] = d[i] * 100.0f;
        s.kind = kCloud;
        s.id = 255;
        const Rgb c = Hex(0x7FA6C4);
        s.color[0] = Byte(c.r);
        s.color[1] = Byte(c.g);
        s.color[2] = Byte(c.b);
        s.color[3] = Byte(brightness);
        m_.sprites.push_back(s);
        return static_cast<uint32_t>(m_.sprites.size() - 1);
    }
    // A lens with a level underside and low round humps on top; fades out downwards and towards the tips.
    void Cloud(float az, float el, float length, float height, float light) {
        constexpr int kSteps = 40;
        const float seed = az * 0.37f;
        uint32_t a0 = 0, b0 = 0;
        for (int i = 0; i <= kSteps; ++i) {
            const float t = static_cast<float>(i) / kSteps, u = 2 * t - 1;
            const float body = std::pow(std::max(0.0f, 1 - u * u), 0.8f);
            const float humps = 0.55f + 0.45f * std::fabs(std::sin(t * 7.0f + seed)) * std::fabs(std::sin(t * 3.1f + seed * 2));
            const float fade = Smooth(0.0f, 0.25f, 1 - std::fabs(u));
            const float x = az + u * length * 0.5f;
            const uint32_t a = CloudVertex(x, el - height * 0.35f * body, 0.02f * light * fade);
            const uint32_t b = CloudVertex(x, el + height * body * humps, 0.13f * light * fade);
            if (i > 0) {
                for (uint32_t k : {a0, a, b, a0, b, b0}) m_.spriteIndices.push_back(k);
            }
            a0 = a;
            b0 = b;
        }
    }
    void Sky() {
        // Stars: ids 0..kTwinkleSide-1 away from the screen, then kTwinkleFront near it, then the ones that never twinkle.
        constexpr int kStars = 620;
        int side = 0, front = 0, quiet = 0;
        for (int guard = 0; guard < 20000 && side + front + quiet < kStars; ++guard) {
            const float az = random_.Range(-180, 180);
            const float el = std::asin(random_.Range(0.13f, 1.0f)) / kDeg;
            const float da = AngleDiff(az, kMoonAzimuth) * std::cos(el * kDeg);
            const float de = el - kMoonElevation;
            if (da * da + de * de < 64.0f) continue;
            // Loose drifts of stars instead of an even spread.
            const float density = 0.22f + 0.78f * Smooth(0.35f, 0.75f, Noise(az * 0.045f + 9, el * 0.06f));
            if (random_.Unit() > density) continue;
            int id = 255;
            const bool nearFilm = std::fabs(az) < 45 && el < 45;
            const float rank = random_.Unit();
            if (rank < 0.45f && nearFilm && front < kTwinkleFront) {
                id = kTwinkleSide + front++;
            } else if (rank < 0.45f && !nearFilm && side < kTwinkleSide) {
                id = side++;
            } else {
                ++quiet;
            }
            const float mag = std::pow(random_.Unit(), 3.4f);
            const float size = 0.085f + 0.095f * mag;  // metres at 100 m: 0.05 to 0.10 degrees; sprite.vert widens the small ones
            const Rgb tint = random_.Unit() < 0.2f ? Hex(0xFFE9C8) : (random_.Unit() < 0.5f ? Hex(0xCFE0FF) : Hex(0xF2F5FF));
            float d[3];
            Direction(az, el, d);
            AddSprite({d[0] * 100, d[1] * 100, d[2] * 100}, size, kStar, static_cast<uint8_t>(id), tint,
                      0.35f + 0.65f * mag, random_.Unit());
        }
        // Thin flat clouds, azimuth and elevation of the middle, length and height in degrees.
        struct Streak { float az, el, length, height, light; };
        const std::array<Streak, 11> streaks = {{{kMoonAzimuth + 11, 21.5f, 30, 1.5f, 1.0f}, {kMoonAzimuth + 23, 24.5f, 17, 1.0f, 0.7f},
                                                 {kMoonAzimuth - 14, 27.5f, 20, 1.0f, 0.6f},
                                                 {104, 19, 34, 2.0f, 0.55f}, {122, 24, 20, 1.2f, 0.4f}, {-52, 22.5f, 28, 1.5f, 0.4f},
                                                 {-66, 26.5f, 16, 0.9f, 0.3f}, {-108, 20, 32, 1.8f, 0.4f}, {165, 21, 36, 1.9f, 0.4f},
                                                 {178, 26, 20, 1.0f, 0.3f}, {-150, 24, 18, 1.1f, 0.3f}}};
        for (const Streak& c : streaks) Cloud(c.az, c.el, c.length, c.height, c.light);
        const V3 fire{kFireX, GroundY(kFireX, kFireZ), kFireZ};
        for (int i = 0; i < 9; ++i) {
            AddSprite(fire + V3{random_.Range(-0.1f, 0.1f), 0.3f, random_.Range(-0.1f, 0.1f)}, 0.011f, kSpark,
                      static_cast<uint8_t>(i), Hex(0xFFA24A), 0.9f, random_.Unit());
        }
        for (int i = 0; i < kFireflies; ++i) AddSprite({0, 0, 0}, 0.018f, kFirefly, static_cast<uint8_t>(i), Hex(0xD9F27A), 1.0f, 0);
        AddSprite(fire + V3{0, 0.32f, 0}, 0.85f, kFireGlow, 255, Hex(0xFF7A30), 0.4f, 0);
        // Flames: three tongues in three flat layers, the inner ones nearer to the viewer.
        const V3 view = Normal({-fire.x, 0, -fire.z});
        const V3 right{view.z, 0, -view.x};
        struct Tongue { float x, z, h, w; };
        const std::array<Tongue, 5> tongues = {{{0.0f, 0.0f, 0.62f, 0.135f}, {-0.105f, 0.03f, 0.42f, 0.095f}, {0.11f, 0.02f, 0.46f, 0.10f},
                                                {-0.05f, 0.09f, 0.30f, 0.085f}, {0.065f, 0.10f, 0.27f, 0.075f}}};
        for (size_t t = 0; t < tongues.size(); ++t) {
            for (int layer = 0; layer < 3; ++layer) {
                const Tongue& g = tongues[t];
                const V3 base = fire + right * g.x + view * (g.z + 0.02f * static_cast<float>(layer) + 0.012f * static_cast<float>(t)) + V3{0, 0.06f, 0};
                const std::array<float, 3> hs = {1.0f, 0.70f, 0.40f}, ws = {1.0f, 0.68f, 0.38f};
                constexpr int kRows = 14;
                const uint32_t first = static_cast<uint32_t>(m_.flames.size());
                for (int j = 0; j <= kRows; ++j) {
                    for (int s : {0, 255}) {
                        FlameVertex v{};
                        v.base[0] = base.x;
                        v.base[1] = base.y;
                        v.base[2] = base.z;
                        v.height = g.h * hs[static_cast<size_t>(layer)];
                        v.halfWidth = g.w * ws[static_cast<size_t>(layer)];
                        v.side = static_cast<uint8_t>(s);
                        v.up = static_cast<uint8_t>(255 * j / kRows);
                        v.layer = static_cast<uint8_t>(layer);
                        v.phase = static_cast<uint8_t>(t * 53);
                        m_.flames.push_back(v);
                    }
                    if (j > 0) {
                        const uint32_t k = first + static_cast<uint32_t>(j) * 2;
                        for (uint32_t q : {k - 2, k - 1, k + 1, k - 2, k + 1, k}) m_.flameIndices.push_back(q);
                    }
                }
            }
        }
    }
    void Horizon() {
        // Read the skyline back from the trees themselves: highest vertex per direction, with the mirror's tangent.
        m_.horizon.assign(Model::kHorizonTexels * 2, 0.0f);
        const float below = 2.0f * -kWaterY;  // eye height above the water, twice: from the eye's height to the mirrored top
        for (size_t i = 0; i + 2 < m_.indices.size(); i += 3) {
            const Vertex* v[3] = {&m_.vertices[m_.indices[i]], &m_.vertices[m_.indices[i + 1]], &m_.vertices[m_.indices[i + 2]]};
            const float r = std::hypot(v[0]->pos[0], v[0]->pos[2]);
            if (r < 24.0f || r > kHillRadius - 1.0f || std::fabs(v[0]->normal[1]) > 1) continue;  // upright cards of the wood only
            float az[3], h[3];
            for (int k = 0; k < 3; ++k) {
                az[k] = std::atan2(v[k]->pos[0], -v[k]->pos[2]) / (2 * kPi) + 0.5f;
                h[k] = (v[k]->pos[1] + below) / std::hypot(v[k]->pos[0], v[k]->pos[2]);
            }
            const float lo = std::min({az[0], az[1], az[2]}), hi = std::max({az[0], az[1], az[2]});
            if (hi - lo > 0.5f) continue;
            const int n = Model::kHorizonTexels;
            for (int t = std::max(0, static_cast<int>(lo * n)); t <= std::min(n - 1, static_cast<int>(hi * n)); ++t) {
                const float a = Clamp01(((static_cast<float>(t) + 0.5f) / n - lo) / std::max(hi - lo, 1e-6f)) * (hi - lo) + lo;
                float top = 0;
                for (int e = 0; e < 3; ++e) {  // highest crossing of the triangle's edges at this azimuth
                    const int f = (e + 1) % 3;
                    const float span = az[f] - az[e];
                    if (std::fabs(span) < 1e-7f) continue;
                    const float u = (a - az[e]) / span;
                    if (u >= 0 && u <= 1) top = std::max(top, Mix(h[e], h[f], u));
                }
                float& texel = m_.horizon[static_cast<size_t>(t) * 2];
                texel = std::max(texel, top);
            }
        }
        for (int t = 0; t < Model::kHorizonTexels; ++t) {
            const float az = 360.0f * (static_cast<float>(t) + 0.5f) / Model::kHorizonTexels - 180.0f;
            m_.horizon[static_cast<size_t>(t) * 2 + 1] = std::max(HillTop(az, 0), HillTop(az, 1)) + below / (kHillRadius + 2.0f);
        }
    }
};

}  // namespace

Model BuildModel() {
    Model model;
    model.vertices.reserve(140000);
    model.indices.reserve(340000);
    Builder(model).Build();
    return model;
}

}  // namespace camp
}  // namespace env
}  // namespace nuvioxr

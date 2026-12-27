// P7.3 "Camp projector" surroundings: where everything stands. Pure numbers and small functions, shared by the model
// (camp_model), the random events (camp_director), the scene (camp_scene) and their host tests. Scene space of
// env_scene.h: metres, origin = the seated eye, -Z towards the screen. Azimuth: degrees to the right of -Z.
#pragma once

#include <algorithm>
#include <cmath>

namespace nuvioxr {
namespace env {
namespace camp {

constexpr float kPi = 3.14159265f;
constexpr float kDeg = kPi / 180.0f;

// Film area. Keep equal to the CAMP row in EnvironmentSpec.kt. 7.2 m at 7.0 m = 54 degrees wide; centre 6.7 degrees up.
constexpr float kScreenZ = -7.0f;
constexpr float kScreenCenterY = 0.825f;
constexpr float kScreenWidth = 7.2f;
constexpr float kScreenHeight = 4.05f;

// Ground: the stump stands on a gentle rise, the meadow is a little lower, the lake lower still.
constexpr float kSeatGroundY = -1.2f;
constexpr float kMeadowY = -1.85f;
constexpr float kWaterY = -2.5f;

// Campfire: 73 degrees to the left, 3 m away (Quest 2 shows about 48 degrees to each side).
constexpr float kFireX = -2.87f;
constexpr float kFireZ = -0.88f;

// The bay of the lake (below) lies under the moon: move both together, camp_test MoonPath.
constexpr float kMoonAzimuth = 42.0f;
constexpr float kMoonElevation = 16.0f;
constexpr float kMoonRadiusDeg = 1.9f;

// Lake: a long ellipse from beside the viewer away to the front right, and a narrower bay on its left side that reaches
// under the moon. Both have a wavering edge. All feet and ropes of the screen stand on the meadow before it (camp_test).
constexpr float kLakeX = 35.7f, kLakeZ = -10.0f, kLakeA = 40.0f, kLakeB = 18.0f;
constexpr float kLakeAxisX = 0.6427876f, kLakeAxisZ = -0.7660444f;  // unit vector of the long axis: azimuth 40
constexpr float kBayX = 31.1f, kBayZ = -30.6f, kBayA = 23.1f, kBayB = 6.6f;
constexpr float kBayAxisX = 0.7205511f, kBayAxisZ = -0.6934025f;    // azimuth 46.1
constexpr float kBayBlend = 4.0f;                                   // metres over which the two shores round into one
// The moon's path on the water ends between these tangents below the horizon (lake.frag), before the near shore.
constexpr float kMoonPathFadeStart = 0.090f, kMoonPathEnd = 0.104f;

inline float Clamp01(float v) { return std::min(1.0f, std::max(0.0f, v)); }
inline float Mix(float a, float b, float t) { return a + (b - a) * t; }
inline float Smooth(float a, float b, float v) {
    const float t = Clamp01((v - a) / (b - a));
    return t * t * (3.0f - 2.0f * t);
}

inline float EllipseDistance(float x, float z, float cx, float cz, float ax, float az, float longR, float shortR) {
    const float dx = x - cx, dz = z - cz;
    const float a = (dx * ax + dz * az) / longR, b = (dz * ax - dx * az) / shortR;
    const float angle = std::atan2(b, a);
    const float edge = 1.0f + 0.022f * std::sin(5.0f * angle + 0.6f) + 0.014f * std::sin(11.0f * angle + 2.0f) +
                       0.006f * std::sin(23.0f * angle);
    return (std::sqrt(a * a + b * b) - edge) * 0.5f * (longR + shortR);
}

// Approximate distance to the lake's edge in metres: negative on the water.
inline float LakeDistance(float x, float z) {
    const float lake = EllipseDistance(x, z, kLakeX, kLakeZ, kLakeAxisX, kLakeAxisZ, kLakeA, kLakeB);
    const float bay = EllipseDistance(x, z, kBayX, kBayZ, kBayAxisX, kBayAxisZ, kBayA, kBayB);
    const float h = std::max(kBayBlend - std::fabs(lake - bay), 0.0f) / kBayBlend;
    return std::min(lake, bay) - h * h;
}

inline float GroundY(float x, float z) {
    const float r = std::sqrt(x * x + z * z);
    float y = Mix(kSeatGroundY, kMeadowY, Smooth(0.8f, 6.5f, r));
    // Low swells, none near the seat or under the screen.
    y += 0.10f * Smooth(9.0f, 16.0f, r) * std::sin(x * 0.21f + 1.3f) * std::cos(z * 0.17f);
    const float lake = LakeDistance(x, z);
    if (lake <= 0.0f) return kWaterY - 0.05f - 0.4f * Smooth(0.0f, 2.0f, -lake);
    const float bank = kWaterY + 0.07f * std::min(lake / 0.3f, 1.0f);  // a small step, so that the shore is a clear line
    return Mix(bank, y, Smooth(0.0f, 5.0f, lake));
}

// Farthest water in this direction, 0 = none.
inline float LakeExit(float azimuthDeg) {
    const float x = std::sin(azimuthDeg * kDeg), z = -std::cos(azimuthDeg * kDeg);
    float last = 0;
    for (float r = 6; r < 90; r += 0.5f) {
        if (LakeDistance(x * r, z * r) < 0.0f) last = r;
    }
    return last;
}
// Wavering front edge of the wood, behind the lake where there is one.
inline float TreelineRadius(float azimuthDeg) {
    const float edge = 31.5f + 4.0f * std::sin(azimuthDeg * kDeg * 3 + 0.5f) + 2.5f * std::sin(azimuthDeg * kDeg * 7);
    return std::max(edge, LakeExit(azimuthDeg) + 2.5f);
}

inline void Direction(float azimuthDeg, float elevationDeg, float out[3]) {
    const float a = azimuthDeg * kDeg, e = elevationDeg * kDeg;
    out[0] = std::sin(a) * std::cos(e);
    out[1] = std::sin(e);
    out[2] = -std::cos(a) * std::cos(e);
}

// True when the point, seen from the seat, is on or within marginDeg of the film area.
inline bool BehindOrBeforeFilm(float x, float y, float z, float marginDeg) {
    if (z >= -0.01f) return false;
    const float ax = std::fabs(std::atan2(x, -z)) / kDeg;
    const float edge = std::atan2(kScreenWidth * 0.5f, -kScreenZ) / kDeg + marginDeg;
    const float d = std::sqrt(x * x + z * z);
    const float el = std::atan2(y, d) / kDeg;
    const float low = std::atan2(kScreenCenterY - kScreenHeight * 0.5f, -kScreenZ) / kDeg - marginDeg;
    const float high = std::atan2(kScreenCenterY + kScreenHeight * 0.5f, -kScreenZ) / kDeg + marginDeg;
    return ax < edge && el > low && el < high;
}

// True when the point lies beside the screen and its poles, also for a head up to 35 cm to either side of the seat.
constexpr float kPoleEdgeX = kScreenWidth * 0.5f + 0.57f;
inline bool BesideScreen(float x, float z, float margin = 0.02f) {
    if (z >= -0.01f) return true;
    for (float head : {-0.35f, 0.35f}) {
        if ((std::fabs(x) - head) / -z < (kPoleEdgeX - head) / (0.1f - kScreenZ) + margin) return false;
    }
    return true;
}

// The first kTwinkleSide star indices are eligible to twinkle and lie away from the screen, the next kTwinkleFront are
// eligible and lie above or beside it. All later stars never twinkle.
constexpr int kTwinkleSide = 110;
constexpr int kTwinkleFront = 40;

}  // namespace camp
}  // namespace env
}  // namespace nuvioxr

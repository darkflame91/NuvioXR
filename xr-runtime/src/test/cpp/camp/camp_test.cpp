// P7.3 host test of the camp scene's pure code: random events (camp_director) and geometry (camp_model). Run: run.sh.
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

#include "camp_director.h"
#include "camp_layout.h"
#include "camp_model.h"

using namespace nuvioxr::env::camp;

namespace {

int failures = 0;
void Check(bool ok, const char* what, double value = 0) {
    if (ok) return;
    ++failures;
    std::printf("FAILED: %s (%g)\n", what, value);
}

constexpr float kDt = 1.0f / 72.0f;

struct Night {
    CampDirector::Counts counts;
    double minGap[4] = {1e9, 1e9, 1e9, 1e9};  // twinkle, ripple, gust, firefly
    float maxFly = 0, maxTwinkle = 0, maxRipple = 0, maxGust = 0, maxStep = 0;
    double anyFlySeconds = 0, firstFly = -1;
    int mostFlies = 0;
};

Night Run(float paused, double hours, uint64_t seed) {
    CampDirector director(seed);
    Night night;
    int before[4] = {};
    double last[4] = {-1, -1, -1, -1};
    CampState old = director.state();
    const long steps = static_cast<long>(hours * 3600.0 / kDt);
    for (long i = 1; i <= steps; ++i) {
        const double t = static_cast<double>(i) * kDt;
        const int flies = director.counts().fireflies;
        director.Step(t, kDt, paused);
        Check(director.counts().fireflies - flies <= 1, "at most one firefly is set up per frame", t);
        const CampState& s = director.state();
        const auto& c = director.counts();
        const int now[4] = {c.twinkles, c.ripples, c.gusts, c.fireflyGroups};
        for (int k = 0; k < 4; ++k) {
            if (now[k] == before[k]) continue;
            if (last[k] >= 0) night.minGap[k] = std::min(night.minGap[k], t - last[k]);
            last[k] = t;
            before[k] = now[k];
        }
        int lit = 0;
        for (int f = 0; f < kFireflies; ++f) {
            const auto& fly = s.fireflies[f];
            night.maxStep = std::max(night.maxStep, std::fabs(fly.glow - old.fireflies[f].glow));
            if (fly.glow <= 0.0f) continue;
            ++lit;
            if (night.firstFly < 0 && fly.glow > 0.3f) night.firstFly = t;
            night.maxFly = std::max(night.maxFly, fly.glow);
            Check(BesideScreen(fly.x, fly.z), "a firefly comes before the screen", t);
            Check(fly.y > GroundY(fly.x, fly.z), "a firefly is under the ground", t);
        }
        night.anyFlySeconds += lit > 0 ? kDt : 0;
        night.mostFlies = std::max(night.mostFlies, lit);
        for (int k = 0; k < kTwinkles; ++k) night.maxTwinkle = std::max(night.maxTwinkle, s.twinkles[k].amount);
        for (int k = 0; k < kRipples; ++k) {
            night.maxRipple = std::max(night.maxRipple, s.ripples[k].strength);
            if (s.ripples[k].strength > 0) Check(LakeDistance(s.ripples[k].x, s.ripples[k].z) < 0, "a ripple is on land");
        }
        night.maxGust = std::max(night.maxGust, s.gust);
        night.maxStep = std::max(night.maxStep, std::fabs(s.gust - old.gust));
        old = s;
        if (failures > 20) break;
    }
    night.counts = director.counts();
    return night;
}

void Events() {
    const CampRates rates;
    const double hours = 60;
    const Night play = Run(0, hours, 1), pause = Run(1, hours, 2);
    const EventRates* all[4] = {&rates.twinkle, &rates.ripple, &rates.gust, &rates.firefly};
    const char* names[4] = {"twinkle", "ripple", "gust", "firefly"};
    const int playing[4] = {play.counts.twinkles, play.counts.ripples, play.counts.gusts, play.counts.fireflyGroups};
    const int paused[4] = {pause.counts.twinkles, pause.counts.ripples, pause.counts.gusts, pause.counts.fireflyGroups};
    for (int k = 0; k < 4; ++k) {
        const double p = hours * 3600 / playing[k], q = hours * 3600 / paused[k];
        std::printf("%-8s playing: every %5.1f s (closest %5.1f)   paused: every %5.1f s (closest %5.1f)\n", names[k], p, play.minGap[k], q, pause.minGap[k]);
        Check(std::fabs(p / all[k]->playing.meanGap - 1) < 0.15, "average gap while playing", p);
        Check(std::fabs(q / all[k]->paused.meanGap - 1) < 0.15, "average gap while paused", q);
        Check(play.minGap[k] >= all[k]->playing.minGap * 0.99, "smallest gap while playing", play.minGap[k]);
        Check(pause.minGap[k] >= all[k]->paused.minGap * 0.99, "smallest gap while paused", pause.minGap[k]);
        Check(playing[k] * 2 < paused[k], "rarer while playing");
    }
    std::printf("fireflies: %.1f / %.1f in a group, at most %d / %d lit at once, some lit %.0f %% of a film, %.0f %% of a pause; brightest %.2f / %.2f\n",
                static_cast<double>(play.counts.fireflies) / play.counts.fireflyGroups, static_cast<double>(pause.counts.fireflies) / pause.counts.fireflyGroups,
                play.mostFlies, pause.mostFlies, play.anyFlySeconds / (hours * 36), pause.anyFlySeconds / (hours * 36), play.maxFly, pause.maxFly);
    Check(play.maxFly <= rates.firefly.playing.strength + 1e-4, "dimmer while playing", play.maxFly);
    Check(static_cast<double>(play.counts.fireflies) / play.counts.fireflyGroups > 1.8, "a few fireflies at a time");
    Check(play.anyFlySeconds / (hours * 3600) < 0.25, "most of a film has no firefly", play.anyFlySeconds / (hours * 3600));
    double latest = 0;
    for (uint64_t seed = 100; seed < 140; ++seed) {
        for (float paused : {0.0f, 1.0f}) {
            const Night start = Run(paused, 60.0 / 3600.0, seed);
            Check(start.firstFly > 0, "a firefly beside the screen within the first minute", static_cast<double>(seed));
            latest = std::max(latest, start.firstFly);
        }
    }
    std::printf("first firefly at the latest after %.0f s\n", latest);
    Check(play.maxTwinkle <= rates.twinkle.playing.strength + 1e-4, "twinkle while playing", play.maxTwinkle);
    Check(play.maxRipple <= rates.ripple.playing.strength + 1e-4, "ripple while playing", play.maxRipple);
    Check(play.maxGust <= rates.gust.playing.strength + 1e-4, "gust while playing", play.maxGust);
    Check(play.maxStep < 0.06f && pause.maxStep < 0.06f, "nothing jumps from one frame to the next", std::max(play.maxStep, pause.maxStep));
}

// A group of which no firefly finds a place does not count; it is tried again soon and the first one stays promised.
void NoPlace() {
    for (uint64_t seed = 1; seed <= 10; ++seed) {
        CampDirector director(seed);
        director.rates().groupLifeMinS = director.rates().groupLifeMaxS = NAN;  // no path can fit
        double t = 0;
        for (int i = 0; i < static_cast<int>(60 / kDt); ++i) director.Step(t += kDt, kDt, 0);
        const auto& c = director.counts();
        Check(c.fireflies == 0 && c.fireflyGroups == 0 && c.besideGroups == 0, "an empty group counts", c.fireflyGroups);
        Check(c.fireflySearches > 10 && c.fireflySearches <= 61, "tried again after about a second", c.fireflySearches);
        director.rates().groupLifeMinS = CampRates().groupLifeMinS;
        director.rates().groupLifeMaxS = CampRates().groupLifeMaxS;
        for (int i = 0; i < static_cast<int>(3 / kDt) && c.fireflyGroups == 0; ++i) director.Step(t += kDt, kDt, 0);
        Check(c.fireflyGroups == 1 && c.besideGroups == 1, "the early first group is lost", static_cast<double>(seed));
    }
}

void Fire() {
    CampDirector director(3);
    double t = 0;
    auto run = [&](float seconds, float paused) {
        float lo = 1e9f, hi = -1e9f, step = 0, before = director.state().fireLight;
        for (int i = 0; i < static_cast<int>(seconds / kDt); ++i) {
            director.Step(t += kDt, kDt, paused);
            const float light = director.state().fireLight;
            lo = std::min(lo, light);
            hi = std::max(hi, light);
            step = std::max(step, std::fabs(light - before));
            before = light;
        }
        return std::vector<float>{lo, hi, step};
    };
    auto embers = run(30, 0);
    Check(embers[1] < 0.09f && embers[0] >= 0, "embers give almost no light", embers[1]);
    run(8, 1);
    auto fire = run(30, 1);
    Check(fire[0] > 0.7f && fire[1] < 1.25f, "a steady fire while paused", fire[0]);
    Check(fire[2] < 0.05f, "soft flicker", fire[2]);
    run(12, 0);
    Check(director.state().fire < CampRates().firePlaying + 0.01f, "burns down again", director.state().fire);
}

void Same() {
    CampDirector a(7), b(7), c(8);
    bool equal = true, differs = false;
    for (int i = 1; i < 72 * 600; ++i) {
        for (CampDirector* d : {&a, &b, &c}) d->Step(i * kDt, kDt, 1);
        equal = equal && std::memcmp(&a.state(), &b.state(), sizeof(CampState)) == 0;
        differs = differs || std::memcmp(&a.state(), &c.state(), sizeof(CampState)) != 0;
    }
    Check(equal && differs, "the seed alone decides");
    // A long sleep of the headset arrives as one step: no burst of events.
    const int before = a.counts().twinkles + a.counts().ripples + a.counts().gusts + a.counts().fireflyGroups;
    a.Step(9999, 5000, 1);
    Check(a.counts().twinkles + a.counts().ripples + a.counts().gusts + a.counts().fireflyGroups - before <= 4, "no burst after a sleep");
}

void Geometry() {
    const Model m = BuildModel();
    const size_t triangles = (m.indices.size() + m.lakeIndices.size() + m.spriteIndices.size() + m.flameIndices.size()) / 3 + 12;
    const size_t bytes = m.vertices.size() * sizeof(Vertex) + m.indices.size() * 4 + m.sprites.size() * sizeof(Sprite) + m.flames.size() * sizeof(FlameVertex);
    std::printf("model: %zu triangles, %zu vertices, %.1f MB, %zu chunks\n", triangles, m.vertices.size(), static_cast<double>(bytes) / 1048576, m.chunks.size());
    Check(triangles < 112000, "triangle budget", static_cast<double>(triangles));
    for (uint32_t i : m.indices) Check(i < m.vertices.size(), "index");
    uint32_t end = 0;
    for (const Chunk& c : m.chunks) {
        Check(c.first == end, "chunks follow each other");
        end = c.first + c.count;
    }
    // Nothing may stand between the seat and the film (the compositor would draw the film over it).
    int before = 0;
    for (const Vertex& v : m.vertices) {
        if (v.pos[2] > kScreenZ + 0.001f && BehindOrBeforeFilm(v.pos[0], v.pos[1], v.pos[2], 0.0f)) ++before;
        Check(std::isfinite(v.pos[0]) && std::isfinite(v.pos[1]) && std::isfinite(v.pos[2]), "finite");
    }
    Check(before == 0, "vertices before the film", before);
    // No empty horizon: a closed wood hides the hills or nearly so all round, and most of them across the lake.
    float least = 1e9f, leastFar = 1e9f;
    for (int t = 0; t < Model::kHorizonTexels; ++t) {
        const float azimuth = 360.0f * (static_cast<float>(t) + 0.5f) / Model::kHorizonTexels - 180.0f;
        const float ratio = m.horizon[static_cast<size_t>(t) * 2] / m.horizon[static_cast<size_t>(t) * 2 + 1];
        float& low = LakeExit(azimuth) > 45.0f ? leastFar : least;
        low = std::min(low, ratio);
    }
    std::printf("wood against hills, lowest place: %.2f, across the lake %.2f\n", static_cast<double>(least), static_cast<double>(leastFar));
    Check(least > 0.9f, "a gap in the wood", static_cast<double>(least));
    Check(leastFar > 0.6f, "a gap in the wood across the lake", static_cast<double>(leastFar));
    const double fire = -std::atan2(kFireX, -kFireZ) / kDeg;
    Check(fire > 65 && fire < 80, "the campfire is outside the view", fire);
}

// The moon's path is drawn only on the lake's inner triangles (lake.frag, uPath): from wherever the head may be, their
// edge must not show beyond the shore line's outer edge (0.10 m out, up to 35 mm above the water).
void MoonPath() {
    const Model m = BuildModel();
    Check(m.lakeWaterIndices > 0 && m.lakeWaterIndices < m.lakeIndices.size(), "the lake's two parts");
    double farthest = -1e9;
    for (uint32_t i = 0; i < m.lakeWaterIndices; ++i) {
        const size_t v = m.lakeIndices[i] * size_t{3};
        const float x = m.lakeVertices[v], z = m.lakeVertices[v + 2];
        if (std::fabs(std::atan2(x, -z) / kDeg - kMoonAzimuth) > 8.0f) continue;
        Check(LakeDistance(x, z) < 0, "the moon's path reaches land", LakeDistance(x, z));
        for (float ex : {-0.33f, 0.0f, 0.33f}) {
            for (float ey : {-0.3f, 0.0f, 0.3f}) {
                for (float ez : {-0.3f, 0.0f, 0.3f}) {
                    const float t = (ey - (kWaterY + 0.035f)) / (ey - kWaterY);  // where the sight line is at the line's height
                    farthest = std::max(farthest, static_cast<double>(LakeDistance(ex + (x - ex) * t, ez + (z - ez) * t)));
                }
            }
        }
    }
    std::printf("moon's path edge as seen, metres past the shore: %.2f\n", farthest);
    Check(farthest < 0.10, "the moon's path shows beyond the shore line", farthest);
    // The path itself (its widest dashes, lake.frag) lies on the inner triangles' outline for every head position.
    const uint32_t ring = m.lakeWaterIndices / 3;
    auto onWater = [&](float x, float z) {
        bool in = false;
        for (uint32_t i = 1, j = ring; i <= ring; j = i++) {
            const float xi = m.lakeVertices[i * 3], zi = m.lakeVertices[i * 3 + 2];
            const float xj = m.lakeVertices[j * 3], zj = m.lakeVertices[j * 3 + 2];
            if ((zi > z) != (zj > z) && x < (xj - xi) * (z - zi) / (zj - zi) + xi) in = !in;
        }
        return in;
    };
    double worst = 1.0;
    for (float ex : {-0.33f, -0.03f, 0.03f, 0.33f}) {
        for (float ey : {-0.3f, 0.0f, 0.3f}) {
            for (float ez : {-0.3f, 0.0f, 0.3f}) {
                int wet = 0, all = 0;
                for (float slope = 0.055f; slope < kMoonPathEnd - 0.004f; slope += 0.004f) {
                    const float mirror = std::tan(kMoonElevation * kDeg), along = (slope - mirror) / mirror;
                    const float reach = 0.046f * std::exp(-along * along * 2.2f) + 0.007f;
                    for (float k = -1.6f; k <= 1.61f; k += 0.2f) {
                        const float a = kMoonAzimuth * kDeg + k * reach, d = (ey - kWaterY) / slope;
                        ++all;
                        if (onWater(ex + std::sin(a) * d, ez - std::cos(a) * d)) ++wet;
                    }
                }
                worst = std::min(worst, static_cast<double>(wet) / all);
            }
        }
    }
    std::printf("moon's path on water, worst head position: %.1f %%\n", worst * 100);
    Check(worst > 0.95, "the moon's path is not on the water", worst);
    // Clear of the screen's frame, also with the head 30 cm to the side.
    const float frame = std::atan2(kPoleEdgeX + 0.3f, -kScreenZ - 0.3f) / kDeg;
    Check(kMoonAzimuth - kMoonRadiusDeg > frame + 5.0f, "the moon is too near the screen", frame);
}

// Every foot of the screen stands on the meadow with a wide strip of it before the water, from wherever the head may be.
void Shore() {
    double nearest = 1e9, strip = 1e9;
    for (float side : {-1.0f, 1.0f}) {
        const float pole = side * (kScreenWidth * 0.5f + 0.50f), z = kScreenZ - 0.10f;
        const float feet[3][2] = {{pole, z}, {pole + side * 1.55f, z + 1.1f}, {pole + side * 1.55f, z - 1.9f}};
        for (const auto& foot : feet) {
            for (float r = 0; r < 12; r += 0.1f) {
                bool wet = false;
                for (int k = 0; k < 72; ++k) {
                    wet = wet || LakeDistance(foot[0] + r * std::cos(static_cast<float>(k) * 5 * kDeg), foot[1] + r * std::sin(static_cast<float>(k) * 5 * kDeg)) < 0;
                }
                if (!wet) continue;
                nearest = std::min(nearest, static_cast<double>(r));
                break;
            }
            Check(GroundY(foot[0], foot[1]) > kMeadowY - 0.15f, "a foot stands below the meadow", GroundY(foot[0], foot[1]));
            for (float ex : {-0.33f, -0.03f, 0.03f, 0.33f}) {
                for (float ey : {-0.3f, 0.0f, 0.3f}) {
                    for (float ez : {-0.3f, 0.0f, 0.3f}) {
                        const float dx = foot[0] - ex, dz = foot[1] - ez, away = std::hypot(dx, dz);
                        const float down = std::atan2(ey - GroundY(foot[0], foot[1]), away);
                        for (float r = away; r < 70; r += 0.2f) {
                            const float x = ex + dx / away * r, w = ez + dz / away * r;
                            if (LakeDistance(x, w) > 0) continue;
                            strip = std::min(strip, static_cast<double>((down - std::atan2(ey - kWaterY, r)) / kDeg));
                            break;
                        }
                    }
                }
            }
        }
    }
    std::printf("shore: nearest foot of the screen %.1f m from the water; ground seen between foot and water at least %.1f degrees%s\n", nearest,
                strip, strip > 1e8 ? " (no water behind any foot)" : "");
    Check(nearest > 5.0, "the screen stands too near to the water", nearest);
    Check(strip > 4.0, "too little ground behind a foot of the screen", strip);
}

}  // namespace

int main() {
    Events();
    NoPlace();
    Fire();
    Same();
    Geometry();
    Shore();
    MoonPath();
    std::printf(failures == 0 ? "camp: all checks passed\n" : "camp: %d checks FAILED\n", failures);
    return failures == 0 ? 0 : 1;
}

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
    float maxFly = 0, maxFrontFly = 0, maxTwinkle = 0, maxRipple = 0, maxGust = 0, maxStep = 0;
    double anyFlySeconds = 0;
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
        director.Step(t, kDt, paused);
        const CampState& s = director.state();
        const auto& c = director.counts();
        const int now[4] = {c.twinkles, c.ripples, c.gusts, c.fireflies};
        for (int k = 0; k < 4; ++k) {
            if (now[k] == before[k]) continue;
            if (last[k] >= 0) night.minGap[k] = std::min(night.minGap[k], t - last[k]);
            last[k] = t;
            before[k] = now[k];
        }
        bool any = false;
        for (int f = 0; f < kFireflies; ++f) {
            const auto& fly = s.fireflies[f];
            night.maxStep = std::max(night.maxStep, std::fabs(fly.glow - old.fireflies[f].glow));
            if (fly.glow <= 0.0f) continue;
            any = true;
            night.maxFly = std::max(night.maxFly, fly.glow);
            if (std::fabs(std::atan2(fly.x, -fly.z)) < 40.0f * kDeg) night.maxFrontFly = std::max(night.maxFrontFly, fly.glow);
            Check(!BehindOrBeforeFilm(fly.x, fly.y, fly.z, 0.5f), "a firefly crosses the film", t);
            Check(fly.y > GroundY(fly.x, fly.z), "a firefly is under the ground", t);
        }
        night.anyFlySeconds += any ? kDt : 0;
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
    const int playing[4] = {play.counts.twinkles, play.counts.ripples, play.counts.gusts, play.counts.fireflies};
    const int paused[4] = {pause.counts.twinkles, pause.counts.ripples, pause.counts.gusts, pause.counts.fireflies};
    for (int k = 0; k < 4; ++k) {
        const double p = hours * 3600 / playing[k], q = hours * 3600 / paused[k];
        std::printf("%-8s playing: every %5.1f s (closest %5.1f)   paused: every %5.1f s (closest %5.1f)\n", names[k], p, play.minGap[k], q, pause.minGap[k]);
        Check(std::fabs(p / all[k]->playing.meanGap - 1) < 0.15, "average gap while playing", p);
        Check(std::fabs(q / all[k]->paused.meanGap - 1) < 0.15, "average gap while paused", q);
        Check(play.minGap[k] >= all[k]->playing.minGap * 0.99, "smallest gap while playing", play.minGap[k]);
        Check(pause.minGap[k] >= all[k]->paused.minGap * 0.99, "smallest gap while paused", pause.minGap[k]);
        Check(playing[k] * 2 < paused[k], "rarer while playing");
    }
    std::printf("firefly visible %.2f %% of a film, %.1f %% of a pause; brightest %.2f / %.2f, before the screen %.2f / %.2f\n",
                play.anyFlySeconds / (hours * 36), pause.anyFlySeconds / (hours * 36), play.maxFly, pause.maxFly, play.maxFrontFly, pause.maxFrontFly);
    Check(play.maxFly <= rates.firefly.playing.strength + 1e-4, "dimmer while playing", play.maxFly);
    Check(play.maxFrontFly <= rates.firefly.playing.strength * rates.frontStrengthPlaying + 1e-4, "dimmest before the screen", play.maxFrontFly);
    Check(play.maxTwinkle <= rates.twinkle.playing.strength + 1e-4, "twinkle while playing", play.maxTwinkle);
    Check(play.maxRipple <= rates.ripple.playing.strength + 1e-4, "ripple while playing", play.maxRipple);
    Check(play.maxGust <= rates.gust.playing.strength + 1e-4, "gust while playing", play.maxGust);
    const double frontShare = static_cast<double>(play.counts.frontFireflies) / play.counts.fireflies;
    const double frontPaused = static_cast<double>(pause.counts.frontFireflies) / pause.counts.fireflies;
    Check(frontShare < 0.12 && frontShare < frontPaused, "fewer fireflies before the screen while playing", frontShare);
    Check(play.maxStep < 0.06f && pause.maxStep < 0.06f, "nothing jumps from one frame to the next", std::max(play.maxStep, pause.maxStep));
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
    const int before = a.counts().twinkles + a.counts().ripples + a.counts().gusts + a.counts().fireflies;
    a.Step(9999, 5000, 1);
    Check(a.counts().twinkles + a.counts().ripples + a.counts().gusts + a.counts().fireflies - before <= 4, "no burst after a sleep");
}

void Geometry() {
    const Model m = BuildModel();
    const size_t triangles = (m.indices.size() + m.lakeIndices.size() + m.spriteIndices.size() + m.flameIndices.size()) / 3 + 12;
    const size_t bytes = m.vertices.size() * sizeof(Vertex) + m.indices.size() * 4 + m.sprites.size() * sizeof(Sprite) + m.flames.size() * sizeof(FlameVertex);
    std::printf("model: %zu triangles, %zu vertices, %.1f MB, %zu chunks\n", triangles, m.vertices.size(), static_cast<double>(bytes) / 1048576, m.chunks.size());
    Check(triangles < 80000, "triangle budget", static_cast<double>(triangles));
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
    const double fire = -std::atan2(kFireX, -kFireZ) / kDeg;
    Check(fire > 65 && fire < 80, "the campfire is outside the view", fire);
}

}  // namespace

int main() {
    Events();
    Fire();
    Same();
    Geometry();
    std::printf(failures == 0 ? "camp: all checks passed\n" : "camp: %d checks FAILED\n", failures);
    return failures == 0 ? 0 : 1;
}

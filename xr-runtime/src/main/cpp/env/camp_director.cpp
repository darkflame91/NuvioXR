// P7.3: see camp_director.h.
#include "camp_director.h"

#include <algorithm>
#include <cmath>

#include "camp_layout.h"

namespace nuvioxr {
namespace env {
namespace camp {

namespace {
constexpr float kRippleLifeS = 9.0f;

float Strength(const EventRates& r, float paused) { return Mix(r.playing.strength, r.paused.strength, paused); }

// 0 -> 1 -> 0 with soft ends.
float Swell(float t) {
    if (t <= 0.0f || t >= 1.0f) return 0.0f;
    const float s = std::sin(t * kPi);
    return s * s;
}
}  // namespace

uint32_t Random::Next() {  // splitmix64
    uint64_t z = (state_ += 0x9E3779B97F4A7C15ull);
    z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ull;
    z = (z ^ (z >> 27)) * 0x94D049BB133111EBull;
    return static_cast<uint32_t>((z ^ (z >> 31)) >> 32);
}

float Random::Unit() { return static_cast<float>(Next() >> 8) * (1.0f / 16777216.0f); }

CampDirector::CampDirector(uint64_t seed, const CampRates& rates) : rates_(rates), random_(seed) {
    for (Clock* clock : {&twinkleClock_, &rippleClock_, &gustClock_, &fireflyClock_}) {
        clock->rest = random_.Range(0.3f, 1.0f);
        clock->random = -std::log(1.0f - random_.Unit());
    }
    state_.fire = rates_.firePlaying;
}

bool CampDirector::Tick(Clock& clock, const EventRates& rates, float dt, float paused) {
    // Rates blend on a logarithmic scale: halfway between 300 s and 100 s is about 170 s.
    const float minGap = std::exp(Mix(std::log(rates.playing.minGap), std::log(rates.paused.minGap), paused));
    const float meanGap = std::exp(Mix(std::log(rates.playing.meanGap), std::log(rates.paused.meanGap), paused));
    if (clock.rest > 0.0f) {
        clock.rest -= dt / minGap;
        return false;
    }
    clock.random -= dt / std::max(meanGap - minGap, 0.01f);
    if (clock.random > 0.0f) return false;
    clock.rest = 1.0f;
    clock.random = -std::log(1.0f - random_.Unit());
    return true;
}

void CampDirector::Step(double timeS, float dtS, float paused) {
    const float dt = std::min(0.1f, std::max(0.0f, dtS));
    paused = Clamp01(paused);

    // Campfire. The level follows `paused` a little later, as a fire would; the flicker is a sum of slow and quick waves.
    const float target = Mix(rates_.firePlaying, rates_.firePaused, paused);
    const float tau = target > state_.fire ? rates_.fireRiseS : rates_.fireFallS;
    state_.fire += (target - state_.fire) * (1.0f - std::exp(-dt / tau));
    const double t = timeS;
    const float quick = static_cast<float>(0.45 * std::sin(t * 7.3) + 0.30 * std::sin(t * 11.9 + 1.7) +
                                           0.25 * std::sin(t * 17.7 + 0.4));
    const float slow = static_cast<float>(0.6 * std::sin(t * 1.9 + 0.8) + 0.4 * std::sin(t * 3.1));
    const float breath = static_cast<float>(0.6 * std::sin(t * 0.55) + 0.4 * std::sin(t * 0.93 + 2.0));
    const float level = state_.fire;
    state_.fireLight = level * (1.0f + 0.10f * quick * level + 0.08f * slow) + 0.012f * breath * (1.0f - level);
    state_.ember = Mix(0.34f + 0.08f * breath, 0.95f + 0.05f * slow, level);

    // Running events.
    for (int i = 0; i < kRipples; ++i) {
        CampState::Ripple& r = state_.ripples[i];
        if (rippleStrength_[i] <= 0.0f) continue;
        r.age += dt;
        const float life = r.age / kRippleLifeS;
        r.strength = rippleStrength_[i] * Smooth(0.0f, 0.08f, life) * (1.0f - Smooth(0.15f, 1.0f, life));
        if (life >= 1.0f) rippleStrength_[i] = r.strength = 0.0f;
    }
    if (gustDuration_ > 0.0f) {
        gustT_ += dt;
        state_.gust = gustStrength_ * Swell(gustT_ / gustDuration_);
        if (gustT_ >= gustDuration_) gustDuration_ = state_.gust = 0.0f;
    }
    for (int i = 0; i < kTwinkles; ++i) {
        TwinkleRun& run = runs_[i];
        if (run.duration <= 0.0f) continue;
        run.t += dt;
        state_.twinkles[i].amount = run.strength * Swell(run.t / run.duration);
        if (run.t >= run.duration) {
            run.duration = state_.twinkles[i].amount = 0.0f;
            state_.twinkles[i].star = -1;
        }
    }
    for (int i = 0; i < kFireflies; ++i) {
        FireflyPath& path = paths_[i];
        CampState::Firefly& fly = state_.fireflies[i];
        if (path.duration <= 0.0f) continue;
        path.t += dt;
        const float u = path.t / path.duration;
        if (u >= 1.0f) {
            path.duration = fly.glow = 0.0f;
            continue;
        }
        float p[3];
        FireflyPosition(path, path.t, p);
        fly.x = p[0];
        fly.y = p[1];
        fly.z = p[2];
        const float ends = Smooth(0.0f, 0.18f, u) * (1.0f - Smooth(0.75f, 1.0f, u));
        fly.glow = path.strength *
                   (path.pulses > 0 ? Swell(u * path.pulses - std::floor(u * path.pulses))
                                    : ends * (0.72f + 0.28f * std::sin(path.t * 2.1f + path.phase)));
    }

    // New ones.
    if (Tick(twinkleClock_, rates_.twinkle, dt, paused)) StartTwinkle(paused);
    if (Tick(rippleClock_, rates_.ripple, dt, paused)) StartRipple(paused);
    if (Tick(gustClock_, rates_.gust, dt, paused)) StartGust(paused);
    if (Tick(fireflyClock_, rates_.firefly, dt, paused)) StartFirefly(paused);
}

void CampDirector::ForceEvents(float paused) {
    StartTwinkle(paused);
    StartRipple(paused);
    StartGust(paused);
    StartFirefly(paused);
}

void CampDirector::StartTwinkle(float paused) {
    int slot = -1;
    for (int i = 0; i < kTwinkles; ++i) {
        if (runs_[i].duration <= 0.0f) slot = i;
    }
    if (slot < 0) return;
    int star = static_cast<int>(random_.Unit() * (kTwinkleSide + kTwinkleFront));
    float strength = Strength(rates_.twinkle, paused);
    if (star >= kTwinkleSide) {
        if (random_.Unit() < Mix(rates_.frontKeepPlaying, rates_.frontKeepPaused, paused)) {
            strength *= Mix(rates_.frontStrengthPlaying, rates_.frontStrengthPaused, paused);
        } else {
            star = static_cast<int>(random_.Unit() * kTwinkleSide);
        }
    }
    for (const CampState::Twinkle& other : state_.twinkles) {
        if (other.star == star) return;
    }
    runs_[slot] = {0.0f, random_.Range(0.9f, 1.8f), strength * random_.Range(0.6f, 1.0f)};
    state_.twinkles[slot].star = star;
    state_.twinkles[slot].amount = 0.0f;
    ++counts_.twinkles;
    if (star >= kTwinkleSide) ++counts_.frontTwinkles;
}

void CampDirector::StartRipple(float paused) {
    int slot = -1;
    for (int i = 0; i < kRipples; ++i) {
        if (rippleStrength_[i] <= 0.0f) slot = i;
    }
    if (slot < 0) return;
    // On open water, nearer to the viewer than the middle. The lake never reaches the screen's side of kLakeNearDeg.
    for (int attempt = 0; attempt < 24; ++attempt) {
        const float azimuth = random_.Range(50.0f, 112.0f) * kDeg;
        const float distance = random_.Range(9.0f, 24.0f);
        const float x = std::sin(azimuth) * distance, z = -std::cos(azimuth) * distance;
        if (LakeDistance(x, z) > -2.5f) continue;
        state_.ripples[slot].x = x;
        state_.ripples[slot].z = z;
        state_.ripples[slot].age = 0.0f;
        state_.ripples[slot].strength = 0.0f;
        rippleStrength_[slot] = Strength(rates_.ripple, paused) * random_.Range(0.6f, 1.0f);
        ++counts_.ripples;
        return;
    }
}

void CampDirector::StartGust(float paused) {
    if (gustDuration_ > 0.0f) return;
    gustT_ = 0.0f;
    gustDuration_ = random_.Range(6.0f, 10.0f);
    gustStrength_ = Strength(rates_.gust, paused) * random_.Range(0.6f, 1.0f);
    ++counts_.gusts;
}

void CampDirector::FireflyPosition(const FireflyPath& path, float t, float out[3]) {
    const float w = path.wobble;
    out[0] = path.x + path.vx * t + w * std::sin(t * 0.9f + path.phase) - w * std::sin(path.phase);
    out[1] = path.y + 0.6f * w * (std::sin(t * 1.3f + path.phase * 2.0f) - std::sin(path.phase * 2.0f));
    out[2] = path.z + path.vz * t + w * std::cos(t * 0.7f + path.phase) - w * std::cos(path.phase);
}

void CampDirector::StartFirefly(float paused) {
    int slot = -1;
    for (int i = 0; i < kFireflies; ++i) {
        if (paths_[i].duration <= 0.0f) slot = i;
    }
    if (slot < 0) return;
    float azimuth = random_.Range(-150.0f, 150.0f);
    float strength = Strength(rates_.firefly, paused);
    bool front = std::fabs(azimuth) < rates_.frontDeg;
    if (front) {
        if (random_.Unit() < Mix(rates_.frontKeepPlaying, rates_.frontKeepPaused, paused)) {
            strength *= Mix(rates_.frontStrengthPlaying, rates_.frontStrengthPaused, paused);
        } else {
            azimuth = (azimuth < 0.0f ? -1.0f : 1.0f) * random_.Range(rates_.frontDeg + 6.0f, 120.0f);
            front = false;
        }
    }
    FireflyPath path;
    const float distance = front ? random_.Range(3.0f, 5.5f) : random_.Range(2.5f, 9.0f);
    path.x = std::sin(azimuth * kDeg) * distance;
    path.z = -std::cos(azimuth * kDeg) * distance;
    const float ground = std::max(GroundY(path.x, path.z), kWaterY);
    // Before the screen it stays low in the grass, so the film never cuts it off.
    path.y = ground + (front ? random_.Range(0.25f, 0.4f) : random_.Range(0.35f, 1.5f));
    path.phase = random_.Range(0.0f, 2.0f * kPi);
    path.strength = strength;
    if (random_.Unit() < 0.45f) {
        path.pulses = random_.Unit() < 0.5f ? 1 : 2;
        path.duration = 2.6f * static_cast<float>(path.pulses);
    } else {
        path.duration = random_.Range(5.0f, 9.0f);
        const float heading = random_.Range(0.0f, 2.0f * kPi), speed = random_.Range(0.06f, 0.18f);
        path.vx = std::cos(heading) * speed;
        path.vz = std::sin(heading) * speed;
        path.wobble = front ? 0.05f : random_.Range(0.08f, 0.2f);
        for (int i = 0; i <= 16; ++i) {
            float p[3];
            FireflyPosition(path, path.duration * static_cast<float>(i) / 16.0f, p);
            const bool low = p[1] < GroundY(p[0], p[2]) + 0.15f;
            const bool enters = !front && p[2] < 0.0f && std::fabs(std::atan2(p[0], -p[2])) < rates_.frontDeg * kDeg;
            // Would reach the grass, the film or, at full brightness, the space before the screen: stay in one place.
            if (low || enters || BehindOrBeforeFilm(p[0], p[1], p[2], 2.0f)) {
                path.vx = path.vz = path.wobble = 0.0f;
                path.pulses = 1;
                path.duration = 2.6f;
                break;
            }
        }
    }
    paths_[slot] = path;
    ++counts_.fireflies;
    if (front) ++counts_.frontFireflies;
}

}  // namespace camp
}  // namespace env
}  // namespace nuvioxr

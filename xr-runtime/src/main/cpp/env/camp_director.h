// P7.3: everything that moves in the camp scene and when. Pure code (no GL, no clock): Step() gets the time, state() is
// what the scene draws. Same seed and same steps = same night. Host test: xr-runtime/src/test/cpp/camp/run.sh.
#pragma once

#include <cstdint>

namespace nuvioxr {
namespace env {
namespace camp {

// ALL rates of the rare events, in seconds. The gap between two events is `minGap` plus a random (exponential) part, so
// that the average is `meanGap`. `strength` scales the brightness or the amplitude.
struct EventRate {
    float minGap;
    float meanGap;
    float strength;
};
struct EventRates {
    EventRate playing;
    EventRate paused;
};
struct CampRates {
    EventRates twinkle{{6.0f, 16.0f, 0.45f}, {1.5f, 5.0f, 1.0f}};
    EventRates ripple{{90.0f, 240.0f, 0.45f}, {25.0f, 70.0f, 1.0f}};
    EventRates gust{{120.0f, 300.0f, 0.45f}, {45.0f, 110.0f, 1.0f}};
    // One event = a small group of fireflies near one spot, see StartFireflies. The first group comes within 40 s.
    EventRates firefly{{45.0f, 80.0f, 0.55f}, {12.0f, 28.0f, 1.0f}};
    int groupMinPlaying = 2, groupMaxPlaying = 3, groupMinPaused = 3, groupMaxPaused = 5;
    float groupLifeMinS = 14.0f, groupLifeMaxS = 24.0f;
    // Share of the groups beside the screen, where they can be seen without turning the head; the first one always.
    float besidePlaying = 0.65f, besidePaused = 0.7f;
    // Twinkles in front of or beside the screen (|azimuth| < frontDeg): this share is kept, at this strength.
    float frontDeg = 42.0f;
    float frontKeepPlaying = 0.2f, frontStrengthPlaying = 0.4f;
    float frontKeepPaused = 0.8f, frontStrengthPaused = 0.8f;
    // Campfire level (0..1): embers while playing, a small fire while paused; time constants of the change in seconds.
    float firePlaying = 0.05f, firePaused = 1.0f;
    float fireRiseS = 1.4f, fireFallS = 2.2f;
};

constexpr int kRipples = 3;
constexpr int kFireflies = 8;   // also in sprite.vert
constexpr int kTwinkles = 4;

struct CampState {
    float fire = 0.05f;       // flame height, 0..1
    float fireLight = 0.0f;   // light on the surroundings, 0..about 1.2, with flicker
    float ember = 0.4f;       // glow of the coals, slow breathing
    float gust = 0.0f;        // 0..1, swells and dies away
    struct Ripple { float x = 0, z = 0, age = 0, strength = 0; } ripples[kRipples];       // strength 0 = none
    struct Firefly { float x = 0, y = 0, z = 0, glow = 0; } fireflies[kFireflies];        // glow 0 = none
    struct Twinkle { int star = -1; float amount = 0; } twinkles[kTwinkles];              // -1 = none
};

class Random {
public:
    explicit Random(uint64_t seed) : state_(seed) {}
    uint32_t Next();
    float Unit();                                                    // 0 <= v < 1
    float Range(float a, float b) { return a + (b - a) * Unit(); }
private:
    uint64_t state_;
};

class CampDirector {
public:
    explicit CampDirector(uint64_t seed, const CampRates& rates = CampRates());
    // timeS only drives the flicker; dtS must be the time since the last step. paused: 0 = playing .. 1 = paused.
    void Step(double timeS, float dtS, float paused);
    const CampState& state() const { return state_; }

    // Preview and tests: start one event of each kind now. Fireflies appear over the next steps.
    void ForceEvents(float paused);
    // Tests only: change the rates on the way.
    CampRates& rates() { return rates_; }

    // Counters for tests.
    struct Counts { int twinkles = 0, ripples = 0, gusts = 0, fireflyGroups = 0, fireflies = 0, besideGroups = 0, frontTwinkles = 0, fireflySearches = 0; };
    const Counts& counts() const { return counts_; }

private:
    struct Clock {
        float rest = 1.0f;    // share of minGap still to wait
        float random = 0.0f;  // then: exponential amount still to wait
    };
    struct FireflyPath {
        float t = 0, duration = 0, strength = 0;           // t < 0: its turn comes later
        float x = 0, y = 0, z = 0, vx = 0, vz = 0, wobble = 0, phase = 0;
        float period = 4, offset = 0;                      // of its blinking, seconds
    };
    struct TwinkleRun { float t = 0, duration = 0, strength = 0; };
    // A group on its way: one firefly is set up per step.
    struct Group {
        int count = 0, next = 0, slots[kFireflies] = {};
        float spot[3] = {}, spread = 0, life = 0, strength = 0, paused = 0;
        bool beside = false, placed = false;
    };

    bool Tick(Clock& clock, const EventRates& rates, float dt, float paused);
    void StartTwinkle(float paused);
    void StartRipple(float paused);
    void StartGust(float paused);
    void StartFireflies(float paused);
    void SetUpFirefly();
    void RetryFireflies(float paused);
    bool FireflySpot(bool beside, float out[3]);
    static void FireflyPosition(const FireflyPath& path, float t, float out[3]);

    CampRates rates_;
    Random random_;
    CampState state_;
    Counts counts_;
    Clock twinkleClock_, rippleClock_, gustClock_, fireflyClock_;
    FireflyPath paths_[kFireflies];
    TwinkleRun runs_[kTwinkles];
    float rippleStrength_[kRipples] = {0, 0, 0};
    Group group_;
    bool firstGroup_ = true;
    float gustT_ = 0, gustDuration_ = 0, gustStrength_ = 0;
};

}  // namespace camp
}  // namespace env
}  // namespace nuvioxr

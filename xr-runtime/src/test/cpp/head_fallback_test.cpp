// Run by GlowMathTest, or by hand:
//   c++ -std=c++17 -O1 -I src/main/cpp src/test/cpp/head_fallback_test.cpp -o /tmp/hf && /tmp/hf
#include "head_fallback.h"

#include <cmath>
#include <cstdio>
#include <initializer_list>

using namespace nuvioxr;

struct Q { float x, y, z, w; };
struct V { float x, y, z; };
struct P { Q orientation; V position; };
struct F { float angleLeft, angleRight, angleUp, angleDown; };
struct View { P pose; F fov; };

static int failures = 0;
#define CHECK(c) do { if (!(c)) { printf("%s:%d: %s\n", __FILE__, __LINE__, #c); ++failures; } } while (0)

static V Rotate(const Q& q, const V& v) {
    const V c{q.y * v.z - q.z * v.y, q.z * v.x - q.x * v.z, q.x * v.y - q.y * v.x};
    const V d{q.y * c.z - q.z * c.y, q.z * c.x - q.x * c.z, q.x * c.y - q.y * c.x};
    return {v.x + 2 * (q.w * c.x + d.x), v.y + 2 * (q.w * c.y + d.y), v.z + 2 * (q.w * c.z + d.z)};
}
static V Apply(const P& p, const V& v) {
    const V r = Rotate(p.orientation, v);
    return {r.x + p.position.x, r.y + p.position.y, r.z + p.position.z};
}
static bool Near(const V& a, const V& b) {
    return std::fabs(a.x - b.x) < 1e-4f && std::fabs(a.y - b.y) < 1e-4f && std::fabs(a.z - b.z) < 1e-4f;
}

int main() {
    // A head turned about a slanted axis, away from the origin: there and back is where it was.
    const float s = std::sin(0.6f), c = std::cos(0.6f), n = std::sqrt(1 + 4 + 0.25f);
    const P head{{s * 1 / n, s * 2 / n, s * -0.5f / n, c}, {0.3f, 1.5f, -0.7f}};
    const P back = InversePose(head);
    for (const V& v : {V{0, 0, 0}, V{0, 0.5f, -5.25f}, V{2, -1, 3}}) {
        CHECK(Near(Apply(back, Apply(head, v)), v));
        CHECK(Near(Apply(head, Apply(back, v)), v));
    }
    // Turned left by 90 degrees: the screen in front of the old "ahead" is to the right of the head.
    const P left{{0, std::sqrt(0.5f), 0, std::sqrt(0.5f)}, {0, 0, 0}};
    CHECK(Near(Apply(InversePose(left), {0, 0, -5}), {5, 0, 0}));

    View views[2] = {{{{0, 0, 0, 0}, {9, 9, 9}}, {-0.9f, 0.8f, 0.7f, -0.8f}}, {{{0, 0, 0, 0}, {9, 9, 9}}, {0, 0, 0, 0}}};
    DefaultViews(views, 2);
    CHECK(views[0].pose.orientation.w == 1.0f && views[1].pose.position.x > views[0].pose.position.x);
    CHECK(views[0].fov.angleLeft == -0.9f);                                 // the runtime's own is kept
    CHECK(views[1].fov.angleRight > 0.7f && views[1].fov.angleDown < 0.0f);  // none given
    CHECK(Near(HeadOf(views, 2, views[0].pose).position, {0, 0, 0}));

    // OH5: a screen turned 90 degrees to the left (and raised) is straight ahead of the default views aimed at it.
    CHECK(HeadingOf(V{0, 0.5f, -5}) == 0.0f);
    const float yaw = HeadingOf(V{-5, 0.5f, 0});
    CHECK(std::fabs(yaw - 1.5707963f) < 1e-4f);
    DefaultViews(views, 2, yaw);
    const P aimed = HeadOf(views, 2, views[0].pose);
    CHECK(Near(Apply(InversePose(aimed), {-5, 0, 0}), {0, 0, -5}));
    CHECK(Near(views[1].pose.position, Apply(aimed, {0.0315f, 0, 0})));  // the right eye stays on the right
    if (failures == 0) printf("head_fallback: all passed\n");
    return failures == 0 ? 0 : 1;
}

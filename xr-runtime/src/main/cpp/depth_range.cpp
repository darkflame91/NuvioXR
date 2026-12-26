#include "depth_range.h"

#include <GLES2/gl2ext.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <string>

#include "resource_counters.h"

#define RANGE_LOG(level, ...) __android_log_print(level, "NuvioXR", __VA_ARGS__)

namespace nuvioxr {

namespace {

constexpr const char* kVertex = R"(#version 300 es
out highp vec2 vUv;
void main() {
    vUv = vec2(gl_VertexID == 1 ? 2.0 : 0.0, gl_VertexID == 2 ? 2.0 : 0.0);
    gl_Position = vec4(vUv * 2.0 - 1.0, 0.0, 1.0);
}
)";

// Common to all passes.
constexpr const char* kPrelude = R"(precision highp float;
precision highp int;
precision highp sampler2D;
in vec2 vUv;
uniform vec4 uA;
uniform vec4 uB;
#define GUIDE 10.0  // how strongly a change of colour separates two surfaces
)";

// 1a. The picture as it is coded (matching works better on that than on light), averaged over the texels of an output pixel;
// a = luma.
// uA = source rect, uB = (steps per axis, size of an output pixel in the picture).
constexpr const char* kCapture = R"(
#ifdef OES
uniform samplerExternalOES uTex;
uniform mat4 uTransform;
#else
uniform sampler2D uTex;
#endif
out vec4 o;
void main() {
    int n = int(uB.x);
    vec3 sum = vec3(0.0);
    for (int j = 0; j < n; ++j) {
        for (int i = 0; i < n; ++i) {
            vec2 at = vUv + ((vec2(float(i), float(j)) + 0.5) / float(n) - 0.5) * uB.yz;
            at = uA.xy + clamp(at, 0.0, 1.0) * uA.zw;
#ifdef OES
            vec3 c = texture(uTex, (uTransform * vec4(at, 0.0, 1.0)).xy).rgb;
#else
            vec3 c = pow(textureLod(uTex, at, 0.0).rgb, vec3(1.0 / 2.2));
#endif
            sum += c;
        }
    }
    sum /= float(n * n);
    o = vec4(sum, dot(sum, vec3(0.299, 0.587, 0.114)));
}
)";

// 1b. (local contrast, gradient across, gradient down, luma). uA.xy = 1 / size.
constexpr const char* kFeature = R"(
uniform sampler2D uT0;
out vec4 o;
float l(float x, float y) { return textureLod(uT0, vUv + vec2(x, y) * uA.xy, 0.0).a; }
float m(float x, float y) { return textureLod(uT0, vUv + vec2(x, y) * uA.xy, 1.0).a; }
void main() {
    float c = l(0.0, 0.0);
    // A small neighbourhood: a wide one carries the outline of a near object into the background beside it.
    vec4 around = vec4(m(-1.5, -1.5), m(1.5, -1.5), m(-1.5, 1.5), m(1.5, 1.5));
    float mean = dot(around, vec4(0.25));
    around -= mean;
    float gx = l(1.0, 0.0) - l(-1.0, 0.0), gy = l(0.0, 1.0) - l(0.0, -1.0);
    float spread = sqrt(dot(around, around) * 0.25 + (gx * gx + gy * gy) * 0.25 + (c - mean) * (c - mean));
    float gain = 0.25 / (spread + 0.02);
    o = vec4(0.5 + vec3((c - mean) * gain, gx * gain * 0.7, gy * gain * 0.7), c);
}
)";

// 2. Difference between the views for 16 of the 32 planes. uT0 = the eye to warp, uT1 = the reference.
// uA = (first plane, 1 / width, sign: +1 when the right eye is warped, 0).
constexpr const char* kVolume = R"(
uniform sampler2D uT0;
uniform sampler2D uT1;
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
layout(location = 2) out vec4 o2;
layout(location = 3) out vec4 o3;
vec4 here;
float cost(float plane) {
    float x = vUv.x - uA.z * plane * uA.y;
    vec4 d = abs(here - textureLod(uT1, vec2(x, vUv.y), 1.0));
    float c = min(dot(d, vec4(1.5, 1.8, 1.0, 0.4)), 1.0);
    // Outside the picture nothing is known: the edge's colour stands in, a little worse than a real match.
    return x < 0.0 || x > 1.0 ? c * 0.7 + 0.06 : c;
}
vec4 four(float p) { return vec4(cost(p), cost(p + 1.0), cost(p + 2.0), cost(p + 3.0)); }
void main() {
    here = textureLod(uT0, vUv, 1.0);
    o0 = four(uA.x);
    o1 = four(uA.x + 4.0);
    o2 = four(uA.x + 8.0);
    o3 = four(uA.x + 12.0);
}
)";

// 3. One direction of the edge-aware smoothing. uA.xy = step. uT0..3 = the volume, uT4 = the small picture of the eye to warp.
constexpr const char* kAggregate = R"(
uniform sampler2D uT0;
uniform sampler2D uT1;
uniform sampler2D uT2;
uniform sampler2D uT3;
uniform sampler2D uT4;
layout(location = 0) out vec4 o0;
layout(location = 1) out vec4 o1;
layout(location = 2) out vec4 o2;
layout(location = 3) out vec4 o3;
void main() {
    vec3 here = textureLod(uT4, vUv, 1.0).rgb;
    float sum = 0.0;
    o0 = o1 = o2 = o3 = vec4(0.0);
    for (int i = -2; i <= 2; ++i) {
        vec2 at = vUv + uA.xy * float(i);
        float w = exp(-dot(abs(textureLod(uT4, at, 1.0).rgb - here), vec3(GUIDE)) - abs(float(i)) * 0.18);
        sum += w;
        o0 += textureLod(uT0, at, 0.0) * w;
        o1 += textureLod(uT1, at, 0.0) * w;
        o2 += textureLod(uT2, at, 0.0) * w;
        o3 += textureLod(uT3, at, 0.0) * w;
    }
    o0 /= sum;
    o1 /= sum;
    o2 /= sum;
    o3 /= sum;
}
)";

// 4a. The best plane for the eye to warp (r, with g = how clearly it wins) and for the reference (b, a). Parallax in shares of
// the width. uT0..7 = the volume. uA as in kVolume.
constexpr const char* kPick = R"(
uniform sampler2D uT0;
uniform sampler2D uT1;
uniform sampler2D uT2;
uniform sampler2D uT3;
uniform sampler2D uT4;
uniform sampler2D uT5;
uniform sampler2D uT6;
uniform sampler2D uT7;
out vec4 o;
float c[32];
// The point itself and ever larger surroundings, which decide where it has no texture of its own.
#define PUT(T, k) { vec4 v = textureLod(T, vUv, 0.0) + textureLod(T, vUv, 2.0) * 0.5 + textureLod(T, vUv, 3.0) * 0.35 + textureLod(T, vUv, 4.0) * 0.25; \
        c[k] = v.x; c[k + 1] = v.y; c[k + 2] = v.z; c[k + 3] = v.w; }
#define SEEN(T, k) for (int i = 0; i < 4; ++i) { \
        vec2 at = vec2(vUv.x + uA.z * (uA.x + float(k + i)) * uA.y, vUv.y); \
        c[k + i] = at.x < 0.0 || at.x > 1.0 ? 9.0 : textureLod(T, at, 1.0)[i]; }
vec2 best() {
    int k = 0;
    float least = c[0];
    for (int i = 1; i < 32; ++i) if (c[i] < least) { least = c[i]; k = i; }
    float second = 9.0;
    for (int i = 0; i < 32; ++i) if (abs(i - k) > 2) second = min(second, c[i]);
    float at = float(k);
    if (k > 0 && k < 31) {
        float a = c[k - 1], b = c[k + 1];
        // Equal sides of a V rather than a parabola: a truncated absolute difference is one near its minimum.
        float side = max(a, b) - least;
        if (side > 1e-4 && a < 8.0 && b < 8.0) at += clamp((a - b) * 0.5 / side, -0.5, 0.5);
    }
    return vec2((uA.x + at) * uA.y, clamp((second - least) / (second + 0.02) * 4.0, 0.0, 1.0) * smoothstep(0.0, 0.03, second - least));
}
void main() {
    PUT(uT0, 0) PUT(uT1, 4) PUT(uT2, 8) PUT(uT3, 12) PUT(uT4, 16) PUT(uT5, 20) PUT(uT6, 24) PUT(uT7, 28)
    vec2 mine = best();
    SEEN(uT0, 0) SEEN(uT1, 4) SEEN(uT2, 8) SEEN(uT3, 12) SEEN(uT4, 16) SEEN(uT5, 20) SEEN(uT6, 24) SEEN(uT7, 28)
    o = vec4(mine, best());
}
)";

// 4b. Points the other eye does not confirm (hidden from it, or no texture) take the background's value beside them.
// uT0 = picked, uA as in kVolume. Out: (parallax * trust, trust).
constexpr const char* kClean = R"(
uniform sampler2D uT0;
out vec4 o;
float trust(vec2 at, out float d) {
    vec4 v = textureLod(uT0, at, 0.0);
    d = v.r;
    float x = at.x - uA.z * d;
    float seen = textureLod(uT0, vec2(x, at.y), 0.0).b;
    float off = abs(seen - d) / uA.y;
    return at.x < 0.0 || at.x > 1.0 ? 0.0 : v.g * (1.0 - smoothstep(0.8, 1.8, off));
}
void main() {
    float d;
    float t = trust(vUv, d);
    vec2 best = vec2(d, t);
    if (t < 0.35) {
        // The nearest trusted point on each side; the farther of the two is the background.
        vec2 side[2];
        for (int s = 0; s < 2; ++s) {
            side[s] = vec2(0.0);
            for (int i = 1; i <= 10; ++i) {
                float e;
                float u = trust(vUv + vec2((s == 0 ? -1.0 : 1.0) * float(i) * uA.y, 0.0), e);
                if (u >= 0.35) { side[s] = vec2(e, u * (1.0 - float(i) * 0.05)); break; }
            }
        }
        vec2 f = side[0].y > 0.0 && (side[1].y <= 0.0 || side[0].x > side[1].x) ? side[0] : side[1];
        if (f.y > 0.0) best = vec2(f.x, f.y * 0.5);
        else best.y = t * 0.2;
    }
    o = vec4(best.x * best.y, best.y, 0.0, 0.0);
}
)";

// The difference of the two eyes' mean colours, once per picture instead of per point. Level 4 of the small pictures is
// 30 x 7..22 texels and each sample averages 2 x 2 of them, so the whole picture counts. (Not the smallest level: drivers halve
// odd sizes by dropping texels, so the last one shows mostly the middle.) An edge, which the parallax alone makes different in
// the two eyes, then weighs next to nothing.
constexpr const char* kRefineVertex = R"(#version 300 es
out highp vec2 vUv;
flat out highp float vApart;
uniform highp sampler2D uT1;
uniform highp sampler2D uT3;
void main() {
    vUv = vec2(gl_VertexID == 1 ? 2.0 : 0.0, gl_VertexID == 2 ? 2.0 : 0.0);
    gl_Position = vec4(vUv * 2.0 - 1.0, 0.0, 1.0);
    highp vec3 sum = vec3(0.0);
    for (int j = 0; j < 8; ++j) {
        for (int i = 0; i < 15; ++i) {
            highp vec2 at = (vec2(float(i), float(j)) + 0.5) / vec2(15.0, 8.0);
            sum += textureLod(uT1, at, 4.0).rgb - textureLod(uT3, at, 4.0).rgb;
        }
    }
    sum = abs(sum) / 120.0;
    vApart = max(sum.r, max(sum.g, sum.b));
}
)";

// 5. To the size of the small picture: neighbours that look like this point count most; holes are filled from ever larger
// surroundings. uT0 = cleaned (with levels), uT1 = the small picture of the eye to warp, uT2 = the map of the picture before,
// uT3 (in the vertex shader) = the small picture of the reference. uA = (1 / size of uT0, keep the past 1/0). Out: (parallax, trust, luma, difference of
// the eyes' mean colours).
constexpr const char* kRefine = R"(
uniform sampler2D uT0;
uniform sampler2D uT1;
uniform sampler2D uT2;
flat in float vApart;
out vec4 o;
void main() {
    vec4 here = textureLod(uT1, vUv, 0.0);
    vec2 sum = vec2(0.0);
    for (int i = 0; i < 5; ++i) {
        vec2 way = i == 0 ? vec2(0.0) : i < 3 ? vec2(float(i * 2 - 3), 0.0) : vec2(0.0, float(i * 2 - 7));
        vec2 at = vUv + way * uA.xy;
        float w = exp(-dot(abs(textureLod(uT1, at, 1.0).rgb - here.rgb), vec3(GUIDE)) - dot(way, way) * 0.22);
        sum += textureLod(uT0, at, 0.0).rg * w;
    }
    // Weak evidence: the surroundings, then the whole picture; with none at all the parallax counts for nothing.
    vec2 all = sum + textureLod(uT0, vUv, 2.0).rg * 0.5 + textureLod(uT0, vUv, 4.0).rg * 0.08 + textureLod(uT0, vUv, 6.0).rg * 0.02;
    float d = all.x / max(all.y, 1e-4);
    float t = clamp(all.y * 6.0, 0.0, 1.0);
    float apart = vApart;
    if (uA.z > 0.5) {
        // Steady where the picture is: small changes of a point that still looks the same are noise.
        vec4 old = textureLod(uT2, vUv, 0.0);
        float same = (1.0 - smoothstep(0.02, 0.06, abs(old.b - here.a))) * (1.0 - smoothstep(0.0015, 0.004, abs(old.r - d)));
        d = mix(d, old.r, 0.6 * same);
        t = mix(t, old.g, 0.6 * same);
        // Slowly: an object that flies past close by covers one eye for a picture or two (seen up to 0.42).
        apart = mix(old.a, apart, 0.1);
    }
    // Eyes of quite different colour (test cards) are no pair of views: what seems to match does so by chance.
    t *= 1.0 - smoothstep(0.1, 0.2, apart);
    o = vec4(d, t, here.a, apart);
}
)";

// 6a. How far each point has to move: the wanted parallax minus the present one, nothing past the picture's edge.
// uT0 = the map, uA = (gain, far share, near limit), uB = (1 / size, sign). Near objects are widened by one point first, so
// that the soft edge of the map lies on the background and the object's rim keeps its depth.
constexpr const char* kMap = R"(
uniform sampler2D uT0;
out vec4 o;
float rangeMap(float parallax) {  // TWIN: DepthRange.map (Kotlin)
    float g = uA.x;
    float u = parallax / uA.y;
    if (u >= 0.0) {
        if (g < 1.0) return uA.y * (u <= 0.5 ? g * u / (1.0 - (1.0 - g) * u) : u * 2.0 * g / (1.0 + g));
        return uA.y * (u >= 1.0 ? u : g * u / (1.0 + (g - 1.0) * u));
    }
    float near = -u / (1.0 - u);
    float t = g * near;
    float soft = 0.75 * uA.z;
    if (g > 1.0 && t > soft) t = max(near, soft + (uA.z - soft) * (1.0 - exp(-(t - soft) / (uA.z - soft))));
    return -uA.y * t / (1.0 - t);
}
void main() {
    vec2 nearest = vec2(9.0, 0.0);
    for (int i = -1; i <= 1; ++i) {
        vec2 v = textureLod(uT0, vUv + vec2(float(i) * uB.x, 0.0), 0.0).rg;
        if (v.x < nearest.x) nearest = v;
    }
    float s = uB.z * (rangeMap(nearest.x) - nearest.x) * nearest.y;
    float room = 0.5 * min(vUv.x, 1.0 - vUv.x);
    o = vec4(clamp(s, -room, room), nearest.x, 0.0, 1.0);
}
)";

// 6b. Turned round: for each output point the source that lands there, the nearest object if there are several. uT0 = 6a.
// uA = (first offset to try, step, count, 1 = the first hit is the nearest one). Between two points that move apart the gap is
// filled with what lies beside it.
constexpr const char* kInvert = R"(
uniform sampler2D uT0;
out vec4 o;
void main() {
    float from = uA.x;
    vec2 v = textureLod(uT0, vec2(clamp(vUv.x + from, 0.0, 1.0), vUv.y), 0.0).rg;
    float f = from + v.x;
    vec2 found = vec2(0.0, 9.0);
    int n = int(uA.z);
    for (int i = 1; i <= n; ++i) {
        float to = uA.x + uA.y * float(i);
        vec2 w = textureLod(uT0, vec2(clamp(vUv.x + to, 0.0, 1.0), vUv.y), 0.0).rg;
        float g = to + w.x;
        if ((f <= 0.0) != (g <= 0.0)) {
            float k = f / (f - g);
            float d = mix(v.y, w.y, k);
            if (d < found.y) found = vec2(mix(from, to, k), d);
            if (uA.w > 0.5) break;
        }
        from = to;
        f = g;
        v = w;
    }
    o = vec4(found.x, 0.0, 0.0, 1.0);
}
)";

// kMap's rangeMap. TWIN: DepthRange.map (Kotlin).
float RangeMap(float parallax, const DepthRangeParams& p) {
    const float g = p.gain, u = parallax / p.farShare;
    if (u >= 0.0f) {
        if (g < 1.0f) return p.farShare * (u <= 0.5f ? g * u / (1.0f - (1.0f - g) * u) : u * 2.0f * g / (1.0f + g));
        return p.farShare * (u >= 1.0f ? u : g * u / (1.0f + (g - 1.0f) * u));
    }
    const float near = -u / (1.0f - u), soft = 0.75f * p.nearLimit, room = p.nearLimit - soft;
    float t = g * near;
    if (g > 1.0f && t > soft) t = std::max(near, soft + room * (1.0f - std::exp(-(t - soft) / room)));
    return -p.farShare * t / (1.0f - t);
}

GLuint Compile(GLenum type, const char* name, const std::string& source) {
    const GLuint shader = glCreateShader(type);
    const char* text = source.c_str();
    glShaderSource(shader, 1, &text, nullptr);
    glCompileShader(shader);
    GLint ok = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (ok == GL_TRUE) return shader;
    char log[1024] = {};
    glGetShaderInfoLog(shader, sizeof(log) - 1, nullptr, log);
    RANGE_LOG(ANDROID_LOG_ERROR, "depth range: shader %s failed: %s", name, log);
    glDeleteShader(shader);
    return 0;
}

bool HalfFloatTargets() {
    GLint major = 0, minor = 0;
    glGetIntegerv(GL_MAJOR_VERSION, &major);
    glGetIntegerv(GL_MINOR_VERSION, &minor);
    if (major > 3 || (major == 3 && minor >= 2)) return true;
    GLint count = 0;
    glGetIntegerv(GL_NUM_EXTENSIONS, &count);
    for (GLint i = 0; i < count; ++i) {
        const char* e = reinterpret_cast<const char*>(glGetStringi(GL_EXTENSIONS, i));
        if (e != nullptr && (strcmp(e, "GL_EXT_color_buffer_half_float") == 0 || strcmp(e, "GL_EXT_color_buffer_float") == 0)) return true;
    }
    return false;
}

}  // namespace

bool DepthRangeRenderer::Build(Pass& pass, const char* name, const char* fragment, const char* defines, const char* vertex) {
    const bool oes = strstr(defines, "OES") != nullptr;
    const std::string source = std::string("#version 300 es\n") +
                               (oes ? "#extension GL_OES_EGL_image_external_essl3 : require\n" : "") + defines + kPrelude + fragment;
    const GLuint vs = Compile(GL_VERTEX_SHADER, name, vertex != nullptr ? vertex : kVertex);
    const GLuint fs = Compile(GL_FRAGMENT_SHADER, name, source);
    if (vs == 0 || fs == 0) {
        if (vs != 0) glDeleteShader(vs);
        if (fs != 0) glDeleteShader(fs);
        return false;
    }
    pass.program = glCreateProgram();
    Resources().glPrograms++;
    glAttachShader(pass.program, vs);
    glAttachShader(pass.program, fs);
    glLinkProgram(pass.program);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = GL_FALSE;
    glGetProgramiv(pass.program, GL_LINK_STATUS, &ok);
    if (ok != GL_TRUE) {
        char log[1024] = {};
        glGetProgramInfoLog(pass.program, sizeof(log) - 1, nullptr, log);
        RANGE_LOG(ANDROID_LOG_ERROR, "depth range: program %s failed: %s", name, log);
        return false;  // Destroy frees it
    }
    pass.a = glGetUniformLocation(pass.program, "uA");
    pass.b = glGetUniformLocation(pass.program, "uB");
    pass.transform = glGetUniformLocation(pass.program, "uTransform");
    glUseProgram(pass.program);
    const GLint tex = glGetUniformLocation(pass.program, "uTex");
    if (tex >= 0) glUniform1i(tex, 0);
    for (int i = 0; i < 8; ++i) {
        const GLint t = glGetUniformLocation(pass.program, ("uT" + std::to_string(i)).c_str());
        if (t >= 0) glUniform1i(t, i);
    }
    glUseProgram(0);
    return true;
}

void DepthRangeRenderer::InitStep() {
    if (ready_ || failed_) return;
    const struct {
        Pass* pass;
        const char* name;
        const char* fragment;
        const char* defines;
        const char* vertex = nullptr;
    } kPasses[] = {
            {&captureOes_, "capture", kCapture, "#define OES 1\n"}, {&capture2d_, "capture2d", kCapture, ""},
            {&feature_, "feature", kFeature, ""},                   {&volume_, "volume", kVolume, ""},
            {&aggregate_, "aggregate", kAggregate, ""},             {&pick_, "pick", kPick, ""},
            {&clean_, "clean", kClean, ""},                         {&refine_, "refine", kRefine, "", kRefineVertex},
            {&map_, "map", kMap, ""},                               {&invert_, "invert", kInvert, ""},
    };
    constexpr int kCount = sizeof(kPasses) / sizeof(kPasses[0]);
    if (built_ == 0) {
        if (!HalfFloatTargets()) {
            RANGE_LOG(ANDROID_LOG_WARN, "depth range: no half-float render targets, depth strength unavailable");
            failed_ = true;
            return;
        }
        glGenVertexArrays(1, &vao_);
        glGenFramebuffers(1, &framebuffer_);
        Resources().glVertexArrays++;
        Resources().glFramebuffers++;
    }
    const auto& next = kPasses[built_++];
    if (!Build(*next.pass, next.name, next.fragment, next.defines, next.vertex)) {
        Destroy();
        failed_ = true;
        return;
    }
    ready_ = built_ == kCount;
}

void DepthRangeRenderer::FreeTextures() {
    const auto free = [](GLuint& t) {
        if (t == 0) return;
        glDeleteTextures(1, &t);
        Resources().glTextures--;
        t = 0;
    };
    for (int e = 0; e < 2; ++e) {
        free(small_[e]);
        free(features_[e]);
        free(parallax_[e]);
        for (GLuint& t : volumes_[e]) free(t);
    }
    free(picked_);
    free(cleaned_);
    free(forward_);
    free(shift_);
    width_ = height_ = 0;
    Reset();
}

void DepthRangeRenderer::Destroy() {
    FreeTextures();
    for (Pass* p : {&captureOes_, &capture2d_, &feature_, &volume_, &aggregate_, &pick_, &clean_, &refine_, &map_, &invert_}) {
        if (p->program != 0) {
            glDeleteProgram(p->program);
            Resources().glPrograms--;
        }
        *p = Pass{};
    }
    if (framebuffer_ != 0) {
        glDeleteFramebuffers(1, &framebuffer_);
        Resources().glFramebuffers--;
    }
    if (vao_ != 0) {
        glDeleteVertexArrays(1, &vao_);
        Resources().glVertexArrays--;
    }
    if (query_ != 0) glDeleteQueries(1, &query_);
    framebuffer_ = vao_ = query_ = 0;
    timer_ = Timer::kIdle;
    built_ = 0;
    ready_ = failed_ = false;
}

void DepthRangeRenderer::BeginTimer() {
#ifdef GL_TIME_ELAPSED_EXT
    if (timer_ != Timer::kIdle || untimed_++ < kTimedEvery) return;
    if (query_ == 0) {
        GLint count = 0;
        glGetIntegerv(GL_NUM_EXTENSIONS, &count);
        bool found = false;
        for (GLint i = 0; i < count && !found; ++i) {
            const char* e = reinterpret_cast<const char*>(glGetStringi(GL_EXTENSIONS, i));
            found = e != nullptr && strcmp(e, "GL_EXT_disjoint_timer_query") == 0;
        }
        if (!found) {
            untimed_ = -(1 << 30);  // never again
            return;
        }
        glGenQueries(1, &query_);
    }
    untimed_ = 0;
    glBeginQuery(GL_TIME_ELAPSED_EXT, query_);
    timer_ = Timer::kRunning;
#endif
}

void DepthRangeRenderer::EndTimer() {
#ifdef GL_TIME_ELAPSED_EXT
    if (timer_ == Timer::kRunning) {
        glEndQuery(GL_TIME_ELAPSED_EXT);
        timer_ = Timer::kPending;
    } else if (timer_ == Timer::kPending) {  // a later picture: read it if it is there, never wait
        GLuint done = GL_FALSE;
        glGetQueryObjectuiv(query_, GL_QUERY_RESULT_AVAILABLE, &done);
        if (done != GL_TRUE) return;
        GLuint ns = 0;  // up to 4.2 s
        GLint disjoint = 0;
        glGetQueryObjectuiv(query_, GL_QUERY_RESULT, &ns);
        glGetIntegerv(GL_GPU_DISJOINT_EXT, &disjoint);
        if (disjoint == 0 && ns > 0) gpuMs_ = ns / 1e6f;
        timer_ = Timer::kIdle;
    }
#endif
}

GLuint DepthRangeRenderer::Texture(GLenum format, int32_t w, int32_t h, int levels, bool linear) {
    GLuint t = 0;
    glGenTextures(1, &t);
    Resources().glTextures++;
    glBindTexture(GL_TEXTURE_2D, t);
    glTexStorage2D(GL_TEXTURE_2D, levels, format, w, h);
    const GLint min = levels > 1 ? (linear ? GL_LINEAR_MIPMAP_NEAREST : GL_NEAREST_MIPMAP_NEAREST) : (linear ? GL_LINEAR : GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, min);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, linear ? GL_LINEAR : GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    return t;
}

bool DepthRangeRenderer::Allocate(int32_t height) {
    if (width_ == kWidth && height_ == height) return true;
    FreeTextures();
    const int32_t w = kWidth, h = height, w2 = w / 2, h2 = h / 2;
    for (int e = 0; e < 2; ++e) {
        small_[e] = Texture(GL_RGBA8, w, h, 5, true);  // the last two for kRefineVertex
        features_[e] = Texture(GL_RGBA8, w, h, 2, true);
        parallax_[e] = Texture(GL_RGBA16F, w, h, 1, true);
        for (GLuint& t : volumes_[e]) t = Texture(GL_RGBA8, w2, h2, e == 0 ? 5 : 1, true);
    }
    picked_ = Texture(GL_RGBA16F, w2, h2, 1, false);
    cleaned_ = Texture(GL_RG16F, w2, h2, 7, true);
    forward_ = Texture(GL_RG16F, w, h, 1, true);
    shift_ = Texture(GL_R16F, w, h, 1, true);
    width_ = w;
    height_ = h;
    return true;
}

void DepthRangeRenderer::Target(const GLuint* textures, int count, int32_t w, int32_t h) {
    static const GLenum kBuffers[] = {GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1, GL_COLOR_ATTACHMENT2, GL_COLOR_ATTACHMENT3};
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffer_);
    for (int i = 0; i < 4; ++i) {
        glFramebufferTexture2D(GL_FRAMEBUFFER, kBuffers[i], GL_TEXTURE_2D, i < count ? textures[i] : 0, 0);
    }
    glDrawBuffers(count, kBuffers);
    glViewport(0, 0, w, h);
    // Every pass covers its target, so the old contents need not be loaded. A clear says so on every driver (after an
    // invalidate, ANGLE on the Mac dropped the draw).
    if (count > 0) glClear(GL_COLOR_BUFFER_BIT);
}

void DepthRangeRenderer::Bind(int unit, GLuint texture, GLenum target) {
    glActiveTexture(GL_TEXTURE0 + unit);
    glBindTexture(target, texture);
}

void DepthRangeRenderer::Draw(const Pass& pass, const float* a, const float* b) {
    glUseProgram(pass.program);
    if (a != nullptr && pass.a >= 0) glUniform4fv(pass.a, 1, a);
    if (b != nullptr && pass.b >= 0) glUniform4fv(pass.b, 1, b);
    glBindVertexArray(vao_);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    glBindVertexArray(0);
}

void DepthRangeRenderer::Capture(int eye, bool external, GLuint texture, const float transform[16], const float srcRect[4],
                                 int32_t srcWidth, int32_t srcHeight, float aspect) {
    if (!ready_ || texture == 0) return;
    const float a = std::clamp(aspect > 0.0f ? aspect : 16.0f / 9.0f, 1.0f, 4.0f);
    if (!Allocate(std::clamp(static_cast<int32_t>(std::lround(kWidth / a / 8.0f)) * 8, 120, 360))) return;
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    // Two texels per linear sample and axis. At most two samples: the matching looks at averages of 2 x 2 output pixels, so
    // with 4K the gaps between them change nothing (offline: depthpreview), and 16 samples cost over 1 ms.
    const float texels = std::max(srcWidth / static_cast<float>(width_), srcHeight / static_cast<float>(height_));
    const float steps = std::clamp(std::ceil(texels / 2.0f - 0.01f), 1.0f, 2.0f);
    const float pixel[4] = {steps, 1.0f / width_, 1.0f / height_, 0.0f};
    const Pass& pass = external ? captureOes_ : capture2d_;
    const GLenum target = external ? GL_TEXTURE_EXTERNAL_OES : GL_TEXTURE_2D;
    Target(&small_[eye], 1, width_, height_);
    Bind(0, texture, target);
    glUseProgram(pass.program);
    if (pass.transform >= 0) glUniformMatrix4fv(pass.transform, 1, GL_FALSE, transform);
    Draw(pass, srcRect, pixel);
    Bind(0, 0, target);
    Bind(0, small_[eye]);
    glGenerateMipmap(GL_TEXTURE_2D);
    const float texel[4] = {1.0f / width_, 1.0f / height_, 0.0f, 0.0f};
    Target(&features_[eye], 1, width_, height_);
    Draw(feature_, texel);
    Bind(0, features_[eye]);
    glGenerateMipmap(GL_TEXTURE_2D);
    Bind(0, 0);
    Target(nullptr, 0, width_, height_);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}

void DepthRangeRenderer::Measure(int eye) {
    if (!ready_ || width_ == 0) return;
    const int32_t w2 = width_ / 2, h2 = height_ / 2;
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    float a[4] = {static_cast<float>(kFirstPlane), 1.0f / w2, eye == 1 ? 1.0f : -1.0f, 0.0f};
    // 2.
    Bind(0, features_[eye]);
    Bind(1, features_[1 - eye]);
    for (int g = 0; g < 2; ++g) {
        const float first[4] = {a[0] + g * 16, a[1], a[2], 0.0f};
        Target(&volumes_[0][g * 4], 4, w2, h2);
        Draw(volume_, first);
    }
    // 3.
    Bind(4, small_[eye]);
    for (int pass = 0; pass < 2; ++pass) {
        const float step[4] = {pass == 0 ? 1.0f / w2 : 0.0f, pass == 0 ? 0.0f : 1.0f / h2, 0.0f, 0.0f};
        for (int g = 0; g < 2; ++g) {
            Target(&volumes_[1 - pass][g * 4], 4, w2, h2);
            for (int i = 0; i < 4; ++i) Bind(i, volumes_[pass][g * 4 + i]);
            Draw(aggregate_, step);
        }
    }
    for (int i = 0; i < 8; ++i) {
        Bind(i, volumes_[0][i]);
        glGenerateMipmap(GL_TEXTURE_2D);
    }
    // 4.
    Target(&picked_, 1, w2, h2);
    Draw(pick_, a);
    Target(&cleaned_, 1, w2, h2);
    Bind(0, picked_);
    Draw(clean_, a);
    Bind(0, cleaned_);
    glGenerateMipmap(GL_TEXTURE_2D);
    // 5.
    const int next = 1 - current_;
    const float past[4] = {1.0f / w2, 1.0f / h2, measured_ && warpedEye_ == eye ? 1.0f : 0.0f, 0.0f};
    Target(&parallax_[next], 1, width_, height_);
    Bind(1, small_[eye]);
    Bind(2, parallax_[current_]);
    Bind(3, small_[1 - eye]);
    Draw(refine_, past);
    current_ = next;
    warpedEye_ = eye;
    measured_ = true;
    for (int i = 7; i >= 0; --i) Bind(i, 0);
    Target(nullptr, 0, width_, height_);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}

void DepthRangeRenderer::MakeShift(const DepthRangeParams& p) {
    if (!ready_ || !measured_) return;
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    const float sign = warpedEye_ == 1 ? 1.0f : -1.0f;
    const float range[4] = {p.gain, p.farShare, p.nearLimit, 0.0f};
    const float texel[4] = {1.0f / width_, 1.0f / height_, sign, 0.0f};
    Target(&forward_, 1, width_, height_);
    Bind(0, parallax_[current_]);
    Draw(map_, range, texel);
    // How far points can move at most, both ways; their sources lie that far on the other side.
    float least = 0.0f, most = 0.0f;
    for (int k = 0; k <= kPlanes * 2; ++k) {
        const float parallax = (kFirstPlane + k * 0.5f) * 2.0f / width_;
        const float move = sign * (RangeMap(parallax, p) - parallax);
        least = std::min(least, move);
        most = std::max(most, move);
    }
    const float point = 1.0f / width_;
    float first = -least + point, last = -most - point;
    const bool nearIsFirst = p.gain < 1.0f;  // then the move grows steadily with the nearness
    if (nearIsFirst && sign > 0.0f) std::swap(first, last);  // near objects move to the right in the right eye
    const int count = static_cast<int>(std::ceil(std::fabs(first - last) * width_));
    const float search[4] = {first, (last - first) / count, static_cast<float>(count), nearIsFirst ? 1.0f : 0.0f};
    Target(&shift_, 1, width_, height_);
    Bind(0, forward_);
    Draw(invert_, search);
    Bind(0, 0);
    Target(nullptr, 0, width_, height_);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}

}  // namespace nuvioxr

#include "quad_renderer.h"

#include <algorithm>
#include <string>

namespace nuvioxr {

namespace {

constexpr const char* kVertexShader = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uMvp;
uniform mat4 uTexTransform;
// Source region in content UV space (u0, v0, uScale, vScale): {0, 0, 1, 1} = whole frame. Per-eye regions for stereo
// content (Phase 3) are passed here by the copy pass.
uniform vec4 uSrcRect;
uniform float uCurve;
out vec2 vUv;
out vec2 vLocal;
#ifdef NUVIO_REPROJECT
// P5.1 fisheye: smooth over the picture, so it is solved per vertex of a grid (under 0.1 px error at 128 columns).
uniform vec4 uProj;
out vec3 vFisheye;
void fisheye() {
    float lon = (aUv.x - 0.5) * uProj.y;
    float lat = (aUv.y - 0.5) * 3.14159265358979;
    vec3 d = vec3(sin(lon) * cos(lat), sin(lat), cos(lon) * cos(lat));
    float s = length(d.xy);
    float theta = atan(s, d.z);
    float perSine = s > 1e-4 ? theta / s : 1.0;
    vFisheye = vec3(0.5 + d.xy * perSine / uProj.z, theta / (0.5 * uProj.z));
}
#endif
void main() {
#ifdef NUVIO_REPROJECT
    fisheye();
#endif
    // P2.3 curved screens: uCurve = central angle (rad); the unit quad (model scale w, h, w) bends into a cylinder
    // section whose front centre stays at the origin and whose edges come towards +Z (arc length preserved).
    vec3 p = vec3(aPos, 0.0);
    if (uCurve > 0.0) {
        float a = aPos.x * uCurve;
        p = vec3(sin(a) / uCurve, aPos.y, (1.0 - cos(a)) / uCurve);
    }
    gl_Position = uMvp * vec4(p, 1.0);
    vec2 uv = uSrcRect.xy + aUv * uSrcRect.zw;
    vUv = (uTexTransform * vec4(uv, 0.0, 1.0)).xy;
    vLocal = aUv;
}
)";

// P2.1 multiview variant (GL_OVR_multiview2): one draw renders both eyes into a 2-layer array swapchain image; the
// per-eye MVP is picked by gl_ViewID_OVR. Fragment shaders are shared with the per-eye variant.
constexpr const char* kVertexShaderMultiview = R"(#version 300 es
#extension GL_OVR_multiview2 : require
layout(num_views = 2) in;
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uMvp[2];
uniform mat4 uTexTransform;
// P3.1: per-view source region (left, right); mono quads pass the same rect twice.
uniform vec4 uSrcRect[2];
uniform float uCurve;
out vec2 vUv;
out vec2 vLocal;
void main() {
    // P2.3 curved screens: uCurve = central angle (rad); the unit quad (model scale w, h, w) bends into a cylinder
    // section whose front centre stays at the origin and whose edges come towards +Z (arc length preserved).
    vec3 p = vec3(aPos, 0.0);
    if (uCurve > 0.0) {
        float a = aPos.x * uCurve;
        p = vec3(sin(a) / uCurve, aPos.y, (1.0 - cos(a)) / uCurve);
    }
    gl_Position = uMvp[gl_ViewID_OVR] * vec4(p, 1.0);
    vec4 src = uSrcRect[gl_ViewID_OVR];
    vec2 uv = src.xy + aUv * src.zw;
    vUv = (uTexTransform * vec4(uv, 0.0, 1.0)).xy;
    vLocal = aUv;
}
)";

// sRGB EOTF (exact piecewise). SDR video from MediaCodec arrives BT.709/BT.1886-encoded; decoding it as sRGB and letting
// the sRGB target re-encode shows the code values unchanged (what a phone or TV app does). HDR: color_glsl.inc (P2.2).
#define NUVIO_TO_LINEAR \
    "vec3 toLinear(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }\n"

constexpr const char* kCheckerFragment = "#version 300 es\n"
                                         "precision mediump float;\n"
                                         "in vec2 vUv;\nin vec2 vLocal;\n"
                                         "uniform int uLinearOut;\n"
                                         "out vec4 oColor;\n" NUVIO_TO_LINEAR R"(
void main() {
    // 16 x 9 cells, white border, centre cross, colored corners: red = top-left, green = top-right,
    // blue = bottom-left, yellow = bottom-right (so a mirrored or upside-down quad is obvious).
    vec2 cells = vec2(16.0, 9.0);
    vec2 cell = floor(vLocal * cells);
    float chk = mod(cell.x + cell.y, 2.0);
    vec3 c = mix(vec3(0.18), vec3(0.62), chk);
    vec2 f = fract(vLocal * cells);
    if (min(f.x, f.y) < 0.04) c = vec3(0.9);
    if (abs(vLocal.x - 0.5) < 0.002 || abs(vLocal.y - 0.5) < 0.003) c = vec3(1.0, 0.0, 1.0);
    vec2 corner = step(vec2(0.5), vLocal);
    if (cell.x < 1.0 || cell.x >= cells.x - 1.0) {
        if (cell.y < 1.0 || cell.y >= cells.y - 1.0) {
            if (corner.x < 0.5 && corner.y > 0.5) c = vec3(1.0, 0.1, 0.1);
            else if (corner.x > 0.5 && corner.y > 0.5) c = vec3(0.1, 1.0, 0.1);
            else if (corner.x < 0.5 && corner.y < 0.5) c = vec3(0.2, 0.3, 1.0);
            else c = vec3(1.0, 1.0, 0.1);
        }
    }
    if (vLocal.x < 0.004 || vLocal.x > 0.996 || vLocal.y < 0.007 || vLocal.y > 0.993) c = vec3(1.0);
    oColor = vec4(uLinearOut == 1 ? toLinear(c) : c, 1.0);
}
)";

// External texture (video, UI panel). P2.2: colour handling per ExternalTexture::color (color_glsl.inc): SDR keeps
// the plain sRGB decode used since P0.6 (code values shown as they are, so SDR is unchanged); PQ / HLG are linearized,
// tone mapped, gamut mapped BT.2020 -> BT.709 and written as linear light for the sRGB target. On the compositor-layer
// path this runs once per new video frame in the copy pass (before the mips), not per eye per display frame.
// uRaw = 1 (YUV diagnostic only): writes the raw sample (implicit R'G'B', or Y'CbCr codes with GL_EXT_YUV_target).
// P3.5 2D to 3D (ARCHITECTURE-render-zipdepth.md ZD-4): backward depth-image-based warp of one eye's view. uSynth =
// (signed P/2 in eye-image widths: left -, right +; convergence nearness c; 1 = on; unused), uSynthDir = vUv change per
// +1 of vLocal.x (texture transform column 0 x source-rect width), uDepth = nearness map (row 0 = picture bottom).
// Solves x_s = x - s * (c - z(x_s)) by 3 fixed-point steps; parallax fades to the screen plane at the left/right 3 %.
// uSynth.z == 0 (default) returns vUv unchanged.
// P3.6 depth strength: uSynth.w = 1: uDepth is DepthRangeRenderer::shift(), which already holds the way to the source;
// uSynthDir.z = texture width in texels: linear filtering between two texels softens, two more samples make a Catmull-Rom
// filter of it (nothing changes where the shift is a whole texel).
// P5.1: the reprojection variant (NUVIO_REPROJECT) has its own synthUv (projection_glsl.inc) and masks the output outside
// the fisheye's image circle; the plain variant's FRAME_MASK changes nothing.
#define NUVIO_SYNTH_UV \
    "#ifndef NUVIO_REPROJECT\n" \
    "#define FRAME_MASK(c) (c)\n" \
    "#define SHIFTED_WIDTH (uSynth.w > 0.5 ? uSynthDir.z : 0.0)\n" \
    "uniform highp vec4 uSynth;\n" \
    "uniform highp vec4 uSynthDir;\n" \
    "uniform mediump sampler2D uDepth;\n" \
    "highp vec2 synthUv() {\n" \
    "    if (uSynth.z < 0.5) return vUv;\n" \
    "    highp float x = vLocal.x;\n" \
    "    if (uSynth.w > 0.5) {\n" \
    "        highp float to = clamp(x + texture(uDepth, vLocal).r, 0.0, 1.0);\n" \
    "        return vUv + uSynthDir.xy * (to - x);\n" \
    "    }\n" \
    "    highp float edge = smoothstep(0.0, 0.03, x) * smoothstep(0.0, 0.03, 1.0 - x);\n" \
    "    highp float xs = x;\n" \
    "    for (int i = 0; i < 3; ++i) {\n" \
    "        highp float z = texture(uDepth, vec2(clamp(xs, 0.0, 1.0), vLocal.y)).r;\n" \
    "        xs = x - uSynth.x * (uSynth.y - z) * edge;\n" \
    "    }\n" \
    "    xs = clamp(xs, 0.0, 1.0);\n" \
    "    return vUv + uSynthDir.xy * (xs - x);\n" \
    "}\n" \
    "#else\n" \
    "#define FRAME_MASK(c) ((c) * gMask)\n" \
    "#define SHIFTED_WIDTH 0.0\n" \
    "// NUVIO_PROJECTION\n" \
    "#endif\n"

// PQ2 (D115): HDR is computed finer than the 8 bits it is stored in, so a little noise goes with it, another one for every picture
// (uDither, 0..63); the steps of dark gradients dissolve. White noise of up to 1.5 codes, not the usual half: the compositor takes
// the mean of several texels and rounds to 8 bits once more, which leaves nothing of finer noise. lin: linear light; the noise is
// one of code values, so it is scaled by the slope of the sRGB curve. Black stays black. Plain SDR is only copied and gets none.
#define NUVIO_DITHER \
    "uniform highp float uDither;\n" \
    "highp vec3 dither(highp vec3 lin) {\n" \
    "    highp vec3 h = fract((gl_FragCoord.xyx + 17.13 * uDither) * 0.1031);\n" \
    "    h += dot(h, h.yzx + 33.33);\n" \
    "    highp vec3 noise = 3.0 * fract((h.xxy + h.yzz) * h.zyx) - 1.5;\n" \
    "    highp vec3 slope = max(vec3(0.0774), 2.2749 * pow(lin, vec3(0.58333)));\n" \
    "    return clamp(lin + step(vec3(1e-6), lin) * noise * slope / 255.0, 0.0, 1.0);\n" \
    "}\n"

#define NUVIO_EXTERNAL_COMMON \
    "in vec2 vUv;\nin vec2 vLocal;\n" \
    "uniform int uLinearOut;\n" \
    "uniform int uRaw;\n" \
    "uniform int uTexAlpha;\n" \
    "uniform vec4 uColor;\n" \
    "out vec4 oColor;\n" NUVIO_TO_LINEAR NUVIO_SYNTH_UV NUVIO_SHARPEN_UNIFORMS NUVIO_DITHER

// PQ3 "Picture sharpness" (D115), only in the programs of Sharpened(): the sample minus a part of its four neighbours, as far away
// as a pixel of the headset's screen needs it (uSharpStep = vUv per step across and down), which gives back the contrast that
// the compositor's scaling takes. uSharp = amount, limit: next to a hard edge the change ends at a share of the darkest of the five
// samples (and of the room below white), so edges grow no halo. In light, roughly (code values squared, for PQ twice): the mean
// brightness of fine detail stays as it is. uSharpEdge: the samples stay inside this eye's part of the film (min, max vUv).
#define NUVIO_SHARPEN_UNIFORMS \
    "#ifdef NUVIO_SHARPEN\n" \
    "uniform highp vec4 uSharpStep;\n" \
    "uniform highp vec4 uSharpEdge;\n" \
    "uniform highp vec2 uSharp;\n" \
    "#endif\n"

#define NUVIO_SHARPEN_TAP(AT, SAMPLE, TO_RGB) \
    "        uv = clamp(" AT ", uSharpEdge.xy, uSharpEdge.zw);\n" \
    "        s = " SAMPLE ";\n" \
    "        near = " TO_RGB ";\n" \
    "        near *= near;\n" \
    "        if (pq) near *= near;\n" \
    "        around += near;\n" \
    "        low = min(low, near);\n" \
    "        high = max(high, near);\n"

#define NUVIO_SHARPEN_STEP(SAMPLE, TO_RGB) \
    "#ifdef NUVIO_SHARPEN\n" \
    "    {\n" \
    "        bool pq = uColorMode.x == 1;\n" \
    "        highp vec2 mid = uv;\n" \
    "        highp vec3 light = rgb * rgb;\n" \
    "        if (pq) light *= light;\n" \
    "        highp vec3 low = light, high = light, around = vec3(0.0), near;\n" \
    NUVIO_SHARPEN_TAP("mid - uSharpStep.xy", SAMPLE, TO_RGB) \
    NUVIO_SHARPEN_TAP("mid + uSharpStep.xy", SAMPLE, TO_RGB) \
    NUVIO_SHARPEN_TAP("mid - uSharpStep.zw", SAMPLE, TO_RGB) \
    NUVIO_SHARPEN_TAP("mid + uSharpStep.zw", SAMPLE, TO_RGB) \
    "        highp vec3 more = uSharp.x * (2.0 * light - 0.5 * around);\n" \
    "        highp vec3 most = uSharp.y * min(low, 1.0 - high) + 1e-7;\n" \
    "        rgb = sqrt(max(light + more * most / (most + abs(more)), 0.0));\n" \
    "        if (pq) rgb = sqrt(rgb);\n" \
    "    }\n" \
    "#endif\n"

// uTexAlpha = 1 (P2.4 UI panels, QuadDesc::textureAlpha): the sample is premultiplied RGBA; it is unpremultiplied for
// the colour handling and the output is premultiplied again (alpha = texture alpha x uColor.a).
#define NUVIO_EXTERNAL_MAIN(SAMPLE, TO_RGB, ALPHA) \
    "void main() {\n" \
    "    highp vec2 uv = synthUv();\n" \
    "    highp vec3 s = " SAMPLE ";\n" \
    "    highp float texels = SHIFTED_WIDTH;\n" \
    "    if (texels > 0.0) {\n" \
    "        highp float at = uv.x;\n" \
    "        highp float f = fract(at * texels - 0.5);\n" \
    "        f = 0.5 * f * (1.0 - f);\n" \
    "        s *= 1.0 + 2.0 * f;\n" \
    "        uv.x = at - 1.0 / texels;\n" \
    "        s -= f * " SAMPLE ";\n" \
    "        uv.x = at + 1.0 / texels;\n" \
    "        s = clamp(s - f * " SAMPLE ", 0.0, 1.0);\n" \
    "        uv.x = at;\n" \
    "    }\n" \
    "    if (uRaw == 1) { oColor = vec4(s, 1.0); return; }\n" \
    "    highp float a = 1.0;\n" \
    "    if (uTexAlpha == 1) { a = " ALPHA "; s = a > 0.0 ? s / a : vec3(0.0); }\n" \
    "    highp vec3 rgb = " TO_RGB ";\n" \
    NUVIO_SHARPEN_STEP(SAMPLE, TO_RGB) \
    "    vec3 c;\n" \
    "    if (uColorMode.x != 0 && uColorMode.y != 0) {\n" \
    "        highp vec3 lin = dither(hdrToSdr(rgb) * toLinear(uColor.rgb));\n" \
    "        c = uLinearOut == 1 ? lin : linearToSrgb(lin);\n" \
    "    } else {\n" \
    "        c = rgb * uColor.rgb;\n" \
    "        c = uLinearOut == 1 ? toLinear(c) : c;\n" \
    "    }\n" \
    "    oColor = FRAME_MASK(uTexAlpha == 1 ? vec4(c * (a * uColor.a), a * uColor.a) : vec4(c, uColor.a));\n" \
    "}\n"

// Implicit conversion: the driver turns the YUV buffer into R'G'B' when sampling (matrix / range chosen by the driver).
constexpr const char* kExternalFragment = "#version 300 es\n"
                                          "#extension GL_OES_EGL_image_external_essl3 : require\n"
                                          "precision mediump float;\n"
                                          "uniform samplerExternalOES uTex;\n" NUVIO_EXTERNAL_COMMON
#include "color_glsl.inc"
                                          NUVIO_EXTERNAL_MAIN("texture(uTex, uv).rgb", "s", "texture(uTex, uv).a");

// GL_EXT_YUV_target: the sampler returns the Y'CbCr codes and we convert with the stream's own matrix and range.
constexpr const char* kExternalYuvFragment = "#version 300 es\n"
                                             "#extension GL_OES_EGL_image_external_essl3 : require\n"
                                             "#extension GL_EXT_YUV_target : require\n"
                                             "precision mediump float;\n"
                                             "uniform __samplerExternal2DY2YEXT uTex;\n" NUVIO_EXTERNAL_COMMON
#include "color_glsl.inc"
                                             NUVIO_EXTERNAL_MAIN("texture(uTex, uv).xyz", "yuvToRgb(s)", "1.0");

constexpr const char* kSolidFragment = "#version 300 es\n"
                                       "precision mediump float;\n"
                                       "in vec2 vUv;\nin vec2 vLocal;\n"
                                       "uniform vec4 uColor;\n"
                                       "uniform int uLinearOut;\n"
                                       "out vec4 oColor;\n" NUVIO_TO_LINEAR R"(
void main() {
    oColor = vec4(uLinearOut == 1 ? toLinear(uColor.rgb) : uColor.rgb, uColor.a);
}
)";

// P2.12 the pointer (SolidShape): light with a soft dark surround, so it shows on bright and on dark pictures. Premultiplied.
// uShape = (kind, over something clickable, pressed, unused). uColor comes tinted while pressed (PointerLook).
constexpr const char* kShapeFragment = "#version 300 es\n"
                                       "precision mediump float;\n"
                                       "in vec2 vUv;\nin vec2 vLocal;\n"
                                       "uniform vec4 uColor;\n"
                                       "uniform vec4 uShape;\n"
                                       "uniform int uLinearOut;\n"
                                       "out vec4 oColor;\n" NUVIO_TO_LINEAR R"(
void main() {
    vec2 p = vLocal * 2.0 - 1.0;
    vec3 rgb = uColor.rgb;
    float light;
    float shade;
    if (uShape.x < 1.5) {
        float x2 = min(p.x * p.x * 1.35, 1.0);
        float along = smoothstep(0.03, 0.16, vLocal.y) * pow(1.0 - vLocal.y, 1.3);
        light = 0.7 * exp(-8.0 * x2) * (1.0 - x2) * along;
        shade = 0.25 * (1.0 - x2) * (1.0 - x2) * along;
    } else {
        float r = length(p);
        float disc = mix(0.17, 0.24, uShape.z);
        float ring = mix(mix(0.46, 0.56, uShape.y), 0.42, uShape.z);
        float width = mix(0.045, 0.06, max(uShape.y, uShape.z));
        float strength = mix(0.55, 1.0, max(uShape.y, uShape.z));
        float off = abs(r - ring);
        light = max(1.0 - smoothstep(disc - 0.035, disc + 0.035, r),
                    strength * (1.0 - smoothstep(width - 0.035, width + 0.035, off)));
        shade = max(1.0 - smoothstep(disc, disc + 0.2, r), strength * (1.0 - smoothstep(0.0, width + 0.17, off))) * 0.7;
        // Pressed: a thin dark line round the ring, so that a white accent shows on a bright picture.
        shade = max(shade, 0.9 * uShape.z * (1.0 - smoothstep(0.02, 0.07, abs(r - 0.54))));
    }
    vec3 c = uLinearOut == 1 ? toLinear(rgb) : rgb;
    oColor = vec4(c * light, light + shade * (1.0 - light)) * uColor.a;
}
)";

GLuint Compile(GLenum type, const char* source) {
    GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint ok = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (ok != GL_TRUE) {
        char log[1024] = {};
        glGetShaderInfoLog(shader, sizeof(log) - 1, nullptr, log);
        XR_LOGE("shader compile failed: %s", log);
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

const float kIdentity[16] = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
const float kFullRect[4] = {0, 0, 1, 1};

// P2.3: central angle of a curved quad (0 = flat); capped below 2 pi.
float CurveAngle(const QuadDesc& quad) {
    if (!(quad.curveRadius > 0.0f) || !(quad.width > 0.0f)) return 0.0f;
    return std::min(quad.width / quad.curveRadius, 6.2f);
}
constexpr const char* kVersion = "#version 300 es\n";
constexpr const char* kReprojectDefine = "#define NUVIO_REPROJECT 1\n";
constexpr const char* kSharpenDefine = "#define NUVIO_SHARPEN 1\n";
// Replaces the marker line in the external fragment shaders of the reprojection variant (defines its synthUv).
constexpr const char* kProjectionMarker = "// NUVIO_PROJECTION\n";
constexpr const char* kProjectionGlsl =
#include "projection_glsl.inc"
        ;
constexpr const char* kMediump = "precision mediump float;";
constexpr const char* kHighp = "precision highp float;";

}  // namespace

void Scene::SetQuad(const QuadDesc& quad) {
    std::lock_guard<std::mutex> lock(mutex_);
    quads_[quad.id] = quad;
}

void Scene::RemoveQuad(int32_t id) {
    std::lock_guard<std::mutex> lock(mutex_);
    quads_.erase(id);
}

std::vector<QuadDesc> Scene::Snapshot(bool includeHidden) const {
    std::vector<QuadDesc> out;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        out.reserve(quads_.size());
        for (const auto& entry : quads_) {
            if (includeHidden || entry.second.visible) out.push_back(entry.second);
        }
    }
    std::stable_sort(out.begin(), out.end(),
                     [](const QuadDesc& a, const QuadDesc& b) { return a.zOrder < b.zOrder; });
    return out;
}

bool QuadRenderer::Build(Program& p, const char* fragmentSource, bool reproject, bool sharpen) {
    std::string fragment(fragmentSource);
    std::string vertex(multiview_ ? kVertexShaderMultiview : kVertexShader);
    if (reproject) {
        const size_t version = std::char_traits<char>::length(kVersion);
        fragment.insert(version, kReprojectDefine);
        vertex.insert(version, kReprojectDefine);
        const size_t marker = fragment.find(kProjectionMarker);
        if (marker == std::string::npos) return false;
        fragment.replace(marker, std::char_traits<char>::length(kProjectionMarker), kProjectionGlsl);
    }
    if (sharpen) fragment.insert(std::char_traits<char>::length(kVersion), kSharpenDefine);
    if (highPrecision_) {
        const size_t at = fragment.find(kMediump);
        if (at != std::string::npos) fragment.replace(at, std::char_traits<char>::length(kMediump), kHighp);
    }
    GLuint vs = Compile(GL_VERTEX_SHADER, vertex.c_str());
    GLuint fs = Compile(GL_FRAGMENT_SHADER, fragment.c_str());
    if (vs == 0 || fs == 0) {
        if (vs != 0) glDeleteShader(vs);
        if (fs != 0) glDeleteShader(fs);
        return false;
    }
    p.program = glCreateProgram();
    Resources().glPrograms++;
    glAttachShader(p.program, vs);
    glAttachShader(p.program, fs);
    glLinkProgram(p.program);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = GL_FALSE;
    glGetProgramiv(p.program, GL_LINK_STATUS, &ok);
    if (ok != GL_TRUE) {
        char log[1024] = {};
        glGetProgramInfoLog(p.program, sizeof(log) - 1, nullptr, log);
        XR_LOGE("program link failed: %s", log);
        glDeleteProgram(p.program);
        Resources().glPrograms--;
        p.program = 0;
        return false;
    }
    p.mvp = glGetUniformLocation(p.program, "uMvp");
    p.texTransform = glGetUniformLocation(p.program, "uTexTransform");
    p.color = glGetUniformLocation(p.program, "uColor");
    p.linearOut = glGetUniformLocation(p.program, "uLinearOut");
    p.sampler = glGetUniformLocation(p.program, "uTex");
    p.srcRect = glGetUniformLocation(p.program, "uSrcRect");
    p.raw = glGetUniformLocation(p.program, "uRaw");
    p.colorMode = glGetUniformLocation(p.program, "uColorMode");
    p.tone0 = glGetUniformLocation(p.program, "uTone0");
    p.tone1 = glGetUniformLocation(p.program, "uTone1");
    p.yuvOffset = glGetUniformLocation(p.program, "uYuvOffset");
    p.yuvMatrix = glGetUniformLocation(p.program, "uYuvMatrix");
    p.curve = glGetUniformLocation(p.program, "uCurve");
    p.texAlpha = glGetUniformLocation(p.program, "uTexAlpha");
    p.synth = glGetUniformLocation(p.program, "uSynth");
    p.synthDir = glGetUniformLocation(p.program, "uSynthDir");
    p.depth = glGetUniformLocation(p.program, "uDepth");
    p.proj = glGetUniformLocation(p.program, "uProj");
    p.eyeU = glGetUniformLocation(p.program, "uEyeU");
    p.eyeV = glGetUniformLocation(p.program, "uEyeV");
    p.eyeO = glGetUniformLocation(p.program, "uEyeO");
    p.eyeTexel = glGetUniformLocation(p.program, "uEyeTexel");
    p.shape = glGetUniformLocation(p.program, "uShape");
    p.dither = glGetUniformLocation(p.program, "uDither");
    p.sharp = glGetUniformLocation(p.program, "uSharp");
    p.sharpStep = glGetUniformLocation(p.program, "uSharpStep");
    p.sharpEdge = glGetUniformLocation(p.program, "uSharpEdge");
    if (p.depth >= 0) {
        // Samplers default to unit 0, where uTex (samplerExternalOES) lives: two sampler types on one unit make every
        // draw fail with GL_INVALID_OPERATION (nothing copied, a black theater). Pin uDepth to unit 1 for good.
        glUseProgram(p.program);
        glUniform1i(p.depth, 1);
        glUseProgram(0);
    }
    return true;
}

bool QuadRenderer::Init(bool linearOutput, bool highPrecision, bool multiview, bool yuvTarget) {
    linearOutput_ = linearOutput;
    highPrecision_ = highPrecision;
    multiview_ = multiview;
    // Unit quad as a triangle strip: position (x, y) in [-0.5, 0.5], uv with (0, 0) at the bottom-left.
    const float vertices[] = {
            -0.5f, -0.5f, 0.0f, 0.0f,  //
            0.5f,  -0.5f, 1.0f, 0.0f,  //
            -0.5f, 0.5f,  0.0f, 1.0f,  //
            0.5f,  0.5f,  1.0f, 1.0f,
    };
    glGenVertexArrays(1, &vao_);
    glGenBuffers(1, &vbo_);
    Resources().glVertexArrays++;
    Resources().glBuffers++;
    glBindVertexArray(vao_);
    glBindBuffer(GL_ARRAY_BUFFER, vbo_);
    glBufferData(GL_ARRAY_BUFFER, sizeof(vertices), vertices, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<void*>(0));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<void*>(2 * sizeof(float)));
    glBindVertexArray(0);
    // P2.3 curve mesh: a strip of kCurveSegments columns over the same unit quad, bent in the vertex shader.
    std::vector<float> curve;
    curve.reserve((kCurveSegments + 1) * 8);
    for (int i = 0; i <= kCurveSegments; ++i) {
        const float u = static_cast<float>(i) / kCurveSegments;
        const float x = u - 0.5f;
        curve.insert(curve.end(), {x, -0.5f, u, 0.0f, x, 0.5f, u, 1.0f});
    }
    glGenVertexArrays(1, &curveVao_);
    glGenBuffers(1, &curveVbo_);
    Resources().glVertexArrays++;
    Resources().glBuffers++;
    glBindVertexArray(curveVao_);
    glBindBuffer(GL_ARRAY_BUFFER, curveVbo_);
    glBufferData(GL_ARRAY_BUFFER, static_cast<GLsizeiptr>(curve.size() * sizeof(float)), curve.data(), GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<void*>(0));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<void*>(2 * sizeof(float)));
    glBindVertexArray(0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    const bool ok = Build(checker_, kCheckerFragment) && Build(external_, kExternalFragment) &&
                    Build(solid_, kSolidFragment);
    if (!ok) XR_LOGE("quad renderer init failed (multiview %d)", multiview);
    if (ok && yuvTarget && !Build(externalYuv_, kExternalYuvFragment)) {
        externalYuv_ = Program{};
        XR_LOGW("GL_EXT_YUV_target shader failed to build; implicit YUV conversion only");
    }
    if (ok && highPrecision) InitShape();  // P2.12: not while the pointer appears
    return ok;
}

void QuadRenderer::Destroy() {
    for (Program* p : {&checker_, &external_, &externalYuv_, &solid_, &shape_, &reproject_, &reprojectYuv_, &sharp_, &sharpYuv_}) {
        if (p->program != 0) {
            glDeleteProgram(p->program);
            Resources().glPrograms--;
        }
        *p = Program{};
    }
    if (vbo_ != 0) {
        glDeleteBuffers(1, &vbo_);
        Resources().glBuffers--;
    }
    if (vao_ != 0) {
        glDeleteVertexArrays(1, &vao_);
        Resources().glVertexArrays--;
    }
    vbo_ = 0;
    vao_ = 0;
    if (curveVbo_ != 0) {
        glDeleteBuffers(1, &curveVbo_);
        Resources().glBuffers--;
    }
    if (curveVao_ != 0) {
        glDeleteVertexArrays(1, &curveVao_);
        Resources().glVertexArrays--;
    }
    curveVbo_ = 0;
    curveVao_ = 0;
    if (gridVao_ != 0) {
        glDeleteVertexArrays(1, &gridVao_);
        glDeleteBuffers(1, &gridVbo_);
        glDeleteBuffers(1, &gridIbo_);
        Resources().glVertexArrays--;
        Resources().glBuffers -= 2;
    }
    gridVao_ = gridVbo_ = gridIbo_ = 0;
    reprojectTried_ = false;
    shapeTried_ = false;
    sharpTried_ = sharpYuvTried_ = false;
}

const QuadRenderer::Program* QuadRenderer::Sharpened(bool yuv) {
    Program& p = yuv ? sharpYuv_ : sharp_;
    bool& tried = yuv ? sharpYuvTried_ : sharpTried_;
    if (!tried) {
        tried = true;
        if (Build(p, yuv ? kExternalYuvFragment : kExternalFragment, /*reproject=*/false, /*sharpen=*/true)) {
            XR_LOGI("picture sharpness: shader ready (yuv %d)", yuv);
        } else {
            p = Program{};
            XR_LOGE("picture sharpness: shader failed to build (yuv %d); the film is copied as it is", yuv);
        }
    }
    return p.program != 0 ? &p : nullptr;
}

bool QuadRenderer::InitShape() {
    if (!shapeTried_) {
        shapeTried_ = true;
        if (!Build(shape_, kShapeFragment)) {
            shape_ = Program{};
            XR_LOGE("pointer shader failed to build; the pointer is drawn as plain rectangles");
        }
    }
    return shape_.program != 0;
}

bool QuadRenderer::InitReprojection() {
    if (reprojectTried_) return reproject_.program != 0;
    reprojectTried_ = true;
    if (!Build(reproject_, kExternalFragment, /*reproject=*/true)) {
        reproject_ = Program{};
        XR_LOGE("VR reprojection shader failed to build; fisheye / cubemap / EAC pictures stay black");
        return false;
    }
    if (externalYuv_.program != 0 && !Build(reprojectYuv_, kExternalYuvFragment, /*reproject=*/true)) {
        reprojectYuv_ = Program{};
        XR_LOGW("VR reprojection shader without GL_EXT_YUV_target");
    }
    // The unit quad of vao_ as a grid.
    std::vector<float> vertices;
    vertices.reserve((kGridColumns + 1) * (kGridRows + 1) * 4);
    for (int y = 0; y <= kGridRows; ++y) {
        for (int x = 0; x <= kGridColumns; ++x) {
            const float u = static_cast<float>(x) / kGridColumns;
            const float v = static_cast<float>(y) / kGridRows;
            vertices.insert(vertices.end(), {u - 0.5f, v - 0.5f, u, v});
        }
    }
    std::vector<uint16_t> indices;
    indices.reserve(kGridColumns * kGridRows * 6);
    for (int y = 0; y < kGridRows; ++y) {
        for (int x = 0; x < kGridColumns; ++x) {
            const auto a = static_cast<uint16_t>(y * (kGridColumns + 1) + x);
            const auto b = static_cast<uint16_t>(a + kGridColumns + 1);
            for (uint16_t i : {a, static_cast<uint16_t>(a + 1), b, b, static_cast<uint16_t>(a + 1), static_cast<uint16_t>(b + 1)}) {
                indices.push_back(i);
            }
        }
    }
    glGenVertexArrays(1, &gridVao_);
    glGenBuffers(1, &gridVbo_);
    glGenBuffers(1, &gridIbo_);
    Resources().glVertexArrays++;
    Resources().glBuffers += 2;
    glBindVertexArray(gridVao_);
    glBindBuffer(GL_ARRAY_BUFFER, gridVbo_);
    glBufferData(GL_ARRAY_BUFFER, static_cast<GLsizeiptr>(vertices.size() * sizeof(float)), vertices.data(), GL_STATIC_DRAW);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, gridIbo_);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, static_cast<GLsizeiptr>(indices.size() * sizeof(uint16_t)), indices.data(),
                 GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<void*>(0));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<void*>(2 * sizeof(float)));
    glBindVertexArray(0);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
    XR_LOGI("VR reprojection shaders ready (yuv %d)", reprojectYuv_.program != 0);
    return true;
}

bool QuadRenderer::DrawReprojected(const QuadDesc& quad, const ExternalTexture& texture, const float srcUvRect[4],
                                   int32_t eyeWidth, int32_t eyeHeight) {
    if (multiview_ || !texture.hasFrame || !InitReprojection()) return false;
    const bool yuv = texture.color[kColorYuvIndex] > 0.5f && texture.color[kColorVideoIndex] > 0.5f &&
                     reprojectYuv_.program != 0;
    const Program& p = yuv ? reprojectYuv_ : reproject_;
    Mat4 mvp = Mat4::Identity();
    mvp.m[0] = 2.0f;
    mvp.m[5] = 2.0f;
    glUseProgram(p.program);
    glUniformMatrix4fv(p.mvp, 1, GL_FALSE, mvp.m);
    if (p.curve >= 0) glUniform1f(p.curve, 0.0f);
    if (p.color >= 0) glUniform4fv(p.color, 1, quad.color);
    if (p.linearOut >= 0) glUniform1i(p.linearOut, linearOutput_ ? 1 : 0);
    if (p.proj >= 0) {
        glUniform4f(p.proj, static_cast<float>(quad.vrKind), quad.vrCoverage, quad.vrFisheyeFov > 0.0f ? quad.vrFisheyeFov : 1.0f,
                    0.0f);
    }
    // Eye-picture UV -> content UV (source rect) -> texture UV (SurfaceTexture transform, column-major).
    const float* t = texture.transform;
    const float* r = srcUvRect;
    if (p.eyeU >= 0) glUniform2f(p.eyeU, t[0] * r[2], t[1] * r[2]);
    if (p.eyeV >= 0) glUniform2f(p.eyeV, t[4] * r[3], t[5] * r[3]);
    if (p.eyeO >= 0) glUniform2f(p.eyeO, t[0] * r[0] + t[4] * r[1] + t[12], t[1] * r[0] + t[5] * r[1] + t[13]);
    if (p.eyeTexel >= 0) {
        glUniform2f(p.eyeTexel, eyeWidth > 0 ? 0.5f / eyeWidth : 0.0f, eyeHeight > 0 ? 0.5f / eyeHeight : 0.0f);
    }
    SetExternalUniforms(p, texture, /*texAlpha=*/false);
    glBindVertexArray(gridVao_);
    glDrawElements(GL_TRIANGLES, kGridColumns * kGridRows * 6, GL_UNSIGNED_SHORT, nullptr);
    glBindVertexArray(0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    return true;
}

void QuadRenderer::Draw(const Mat4& viewProjection, const QuadDesc& quad, const ExternalTexture* externalTexture,
                        int eye) {
    if (multiview_) return;  // a multiview program needs a multiview framebuffer (DrawMultiview)
    // Z scaled by the width: the curve mesh bends in units of the width (flat quads have z = 0).
    const Mat4 mvp = viewProjection * ModelMatrix(quad.poseFor(eye), quad.width, quad.height, quad.width);
    DrawWith(mvp.m, 1, quad, externalTexture, quad.eyeSrcRect[eye == 1 ? 1 : 0], true, CurveAngle(quad));
}

void QuadRenderer::DrawMultiview(const Mat4 viewProjection[2], const QuadDesc& quad,
                                 const ExternalTexture* externalTexture) {
    if (!multiview_) return;
    const Mat4 left = viewProjection[0] * ModelMatrix(quad.poseFor(0), quad.width, quad.height, quad.width);
    const Mat4 right = viewProjection[1] * ModelMatrix(quad.poseFor(1), quad.width, quad.height, quad.width);
    float mvps[32];
    std::copy(left.m, left.m + 16, mvps);
    std::copy(right.m, right.m + 16, mvps + 16);
    DrawWith(mvps, 2, quad, externalTexture, &quad.eyeSrcRect[0][0], true, CurveAngle(quad));
}

void QuadRenderer::DrawFullscreen(const QuadDesc& quad, const ExternalTexture* externalTexture,
                                  const float srcUvRect[4], int synthEye, const RangeWarp& range,
                                  const PictureSharpen& sharpen) {
    // The unit quad spans [-0.5, 0.5]; scale by 2 to cover clip space [-1, 1] (uv (0, 0) = bottom-left = GL origin
    // of the swapchain image, which OpenXR shows at the bottom of the quad layer).
    Mat4 mvp = Mat4::Identity();
    mvp.m[0] = 2.0f;
    mvp.m[5] = 2.0f;
    // No blending: the copy writes colour and alpha as they are (opaque content: alpha 1, which is also premultiplied
    // for the P2.0a border blend; translucent panels: straight alpha, flagged UNPREMULTIPLIED). The compositor blends.
    if (multiview_) return;  // copy passes use the per-eye (single view) programs
    DrawWith(mvp.m, 1, quad, externalTexture, srcUvRect != nullptr ? srcUvRect : kFullRect, false, 0.0f, synthEye,
             range, sharpen);
}

void QuadRenderer::DrawRaw(const ExternalTexture& externalTexture, bool yuvTarget) {
    if (multiview_ || !externalTexture.hasFrame) return;
    const Program* p = yuvTarget ? &externalYuv_ : &external_;
    if (p->program == 0) return;
    Mat4 mvp = Mat4::Identity();
    mvp.m[0] = 2.0f;
    mvp.m[5] = 2.0f;
    glUseProgram(p->program);
    glUniformMatrix4fv(p->mvp, 1, GL_FALSE, mvp.m);
    if (p->texTransform >= 0) glUniformMatrix4fv(p->texTransform, 1, GL_FALSE, externalTexture.transform);
    if (p->srcRect >= 0) glUniform4fv(p->srcRect, 1, kFullRect);
    if (p->raw >= 0) glUniform1i(p->raw, 1);
    if (p->synth >= 0) {  // P3.5: never warp the raw diagnostic sample
        const float off[4] = {0.0f, 0.0f, 0.0f, 0.0f};
        glUniform4fv(p->synth, 1, off);
    }
    if (p->curve >= 0) glUniform1f(p->curve, 0.0f);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, externalTexture.name);
    glUniform1i(p->sampler, 0);
    glBindVertexArray(vao_);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glBindVertexArray(0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
}

void QuadRenderer::SetExternalUniforms(const Program& p, const ExternalTexture& texture, bool texAlpha) {
    const float* c = texture.color;
    if (p.raw >= 0) glUniform1i(p.raw, 0);
    if (p.dither >= 0) glUniform1f(p.dither, static_cast<float>(texture.frameCounter % 64));
    if (p.texAlpha >= 0) glUniform1i(p.texAlpha, texAlpha ? 1 : 0);
    if (p.colorMode >= 0) {
        glUniform4i(p.colorMode, static_cast<GLint>(c[0]), static_cast<GLint>(c[1]), static_cast<GLint>(c[2]),
                    static_cast<GLint>(c[3]));
    }
    if (p.tone0 >= 0) glUniform4fv(p.tone0, 1, c + 4);
    if (p.tone1 >= 0) glUniform4fv(p.tone1, 1, c + 8);
    if (p.yuvOffset >= 0) glUniform3fv(p.yuvOffset, 1, c + 12);
    if (p.yuvMatrix >= 0) glUniformMatrix3fv(p.yuvMatrix, 1, GL_FALSE, c + 15);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture.name);
    glUniform1i(p.sampler, 0);
}

void QuadRenderer::DrawWith(const float* mvp, int mvpCount, const QuadDesc& quad,
                            const ExternalTexture* externalTexture, const float* srcUvRect, bool blendAllowed,
                            float curveAngle, int synthEye, const RangeWarp& range, const PictureSharpen& sharpen) {
    const Program* p = &solid_;
    float color[4] = {quad.color[0], quad.color[1], quad.color[2], quad.color[3]};
    const float* texTransform = kIdentity;
    switch (quad.content) {
        case QuadContent::kChecker:
            p = &checker_;
            break;
        case QuadContent::kExternalTexture:
            if (externalTexture != nullptr && externalTexture->hasFrame) {
                // P2.2: GL_EXT_YUV_target when the texture's colour asks for it, it is a video texture (a panel is RGBA:
                // the Y2Y sampler would be invalid, even with the `yuv=ext` override) and this renderer has the shader.
                const bool yuv = externalTexture->color[kColorYuvIndex] > 0.5f &&
                                 externalTexture->color[kColorVideoIndex] > 0.5f && externalYuv_.program != 0;
                p = yuv ? &externalYuv_ : &external_;
                if (sharpen.amount > 0.0f && !quad.textureAlpha) {
                    if (const Program* sharp = Sharpened(yuv)) p = sharp;
                }
                texTransform = externalTexture->transform;
            } else {
                p = &solid_;  // no frame yet
                color[0] = color[1] = color[2] = 0.08f;
                color[3] = 1.0f;
            }
            break;
        case QuadContent::kSolid:
            if (quad.solidShape != 0 && InitShape()) p = &shape_;
            break;
    }
    if (p->program == 0) return;
    const bool external = p == &external_ || p == &externalYuv_ || p == &sharp_ || p == &sharpYuv_;
    // P2.4: a panel with texture alpha writes premultiplied colour (only while it has a frame; else the solid grey).
    const bool texAlpha = quad.textureAlpha && external;
    const bool premultiplied = texAlpha || p == &shape_;
    const bool blend = blendAllowed && (premultiplied || color[3] < 1.0f);
    if (blend) {
        glEnable(GL_BLEND);
        if (premultiplied) {
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        } else {
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
        }
    }
    glUseProgram(p->program);
    glUniformMatrix4fv(p->mvp, mvpCount, GL_FALSE, mvp);
    if (p->texTransform >= 0) glUniformMatrix4fv(p->texTransform, 1, GL_FALSE, texTransform);
    if (p->srcRect >= 0) glUniform4fv(p->srcRect, mvpCount, srcUvRect);
    const bool curved = curveAngle > 0.0f && curveVao_ != 0;
    if (p->curve >= 0) glUniform1f(p->curve, curved ? curveAngle : 0.0f);
    if (p->color >= 0) glUniform4fv(p->color, 1, color);
    if (p->linearOut >= 0) glUniform1i(p->linearOut, linearOutput_ ? 1 : 0);
    if (p->shape >= 0) {
        glUniform4f(p->shape, static_cast<float>(quad.solidShape), quad.solidState[0], quad.solidState[1], 0.0f);
    }
    // P3.5: uniforms persist per program, so every external draw sets uSynth (off unless this is a synth eye copy).
    const bool ranged = external && range.shift != 0 && mvpCount == 1 && p->synth >= 0 &&
                        p->depth >= 0;  // P3.6
    const bool synth = ranged || (external && synthEye >= 0 && mvpCount == 1 && quad.synth() &&
                                  externalTexture->depthName != 0 && p->synth >= 0 && p->depth >= 0);
    if (external) {
        if (p->sharp >= 0) {  // PQ3
            const float* t = externalTexture->transform;
            const float* r = srcUvRect;
            const float du = sharpen.step[0] * r[2], dv = sharpen.step[1] * r[3];
            glUniform2f(p->sharp, sharpen.amount, sharpen.limit);
            glUniform4f(p->sharpStep, t[0] * du, t[1] * du, t[4] * dv, t[5] * dv);
            // The middle of the first and of the last texel of this eye's part, in either direction of the transform.
            float edge[4] = {1.0f, 1.0f, 0.0f, 0.0f};
            for (int corner = 0; corner < 4; ++corner) {
                const float u = r[0] + r[2] * ((corner & 1) != 0 ? 1.0f - sharpen.halfTexel[0] : sharpen.halfTexel[0]);
                const float v = r[1] + r[3] * ((corner & 2) != 0 ? 1.0f - sharpen.halfTexel[1] : sharpen.halfTexel[1]);
                const float x = t[0] * u + t[4] * v + t[12], y = t[1] * u + t[5] * v + t[13];
                edge[0] = std::min(edge[0], x);
                edge[1] = std::min(edge[1], y);
                edge[2] = std::max(edge[2], x);
                edge[3] = std::max(edge[3], y);
            }
            glUniform4fv(p->sharpEdge, 1, edge);
        }
        if (synth) {
            const float s = synthEye == 0 ? -quad.synthShift : quad.synthShift;
            const float values[4] = {s, quad.synthConvergence, 1.0f, ranged ? 1.0f : 0.0f};
            glUniform4fv(p->synth, 1, values);
            const float* t = externalTexture->transform;  // column-major: column 0 = d(vUv) / d(content u)
            const float dir[4] = {t[0] * srcUvRect[2], t[1] * srcUvRect[2], ranged ? range.textureWidth : 0.0f, 0.0f};
            if (p->synthDir >= 0) glUniform4fv(p->synthDir, 1, dir);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, ranged ? range.shift : externalTexture->depthName);
            glUniform1i(p->depth, 1);
        } else if (p->synth >= 0) {
            const float off[4] = {0.0f, 0.0f, 0.0f, 0.0f};
            glUniform4fv(p->synth, 1, off);
        }
        SetExternalUniforms(*p, *externalTexture, texAlpha);
    }
    if (curved) {
        glBindVertexArray(curveVao_);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, (kCurveSegments + 1) * 2);
    } else {
        glBindVertexArray(vao_);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    }
    glBindVertexArray(0);
    if (external) glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    if (synth) {
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, 0);
        glActiveTexture(GL_TEXTURE0);
    }
    if (blend) glDisable(GL_BLEND);
}

}  // namespace nuvioxr

// P2.12: draws the theater's pointer over a screenshot of the headset, with the headset's own shader (quad_renderer.cpp),
// texture sizes and mip levels, and counts the pixels its layers cover. See --help.
#include <EGL/egl.h>
#include <EGL/eglext.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "layer_math.h"
#include "quad_renderer.h"

using namespace nuvioxr;

namespace {

constexpr const char* kHelp = R"(Reads a picture (RGBA) from stdin and draws the pointer over it, as the left eye sees it:
  ffmpeg -i shot.png -vf scale=1834:1834 -f rawvideo -pix_fmt rgba - | pointerpreview 1834 1834 OUT.png [options]
Options:
  --old                  the pointer before P2.12 (flat rectangles with a border of 16 texels)
  --focal 1146           pixels per tangent (1146 = 20 pixels per degree, a Quest 2 eye)
  --pitch 13.6           degrees the middle of the screen lies above the middle of the picture
  --screen 7             metres to the screen
  --aim 0.2,0.3          the point aimed at, metres from the middle of the screen
  --hand 0.2,-0.36,-0.3  the hand
  --active 0..1  --pressed 0..1  --alpha 0..1  --miss (points at nothing: the short beam only)
  --accent e50914        the app theme's accent colour (sRGB hex): the cursor's colour while pressed
Prints the covered pixels of both layers for one eye.)";

struct V { float x, y, z; };
V operator+(V a, V b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
V operator-(V a, V b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
V operator*(V a, float s) { return {a.x * s, a.y * s, a.z * s}; }
float Dot(V a, V b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
V Cross(V a, V b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }
V Unit(V a) { return a * (1 / std::sqrt(Dot(a, a))); }

struct Args {
    int W = 0, H = 0;
    bool old = false, miss = false;
    float focal = 1146, pitch = 13.6f, screen = 7, aimX = 0.2f, aimY = 0.3f, active = 0, pressed = 0, alpha = 1;
    V hand{0.2f, -0.36f, -0.3f};
    int accent = -1;  // RRGGBB; -1: the pointer's own colour
} args;

bool InitGl() {
    const auto platform = reinterpret_cast<PFNEGLGETPLATFORMDISPLAYEXTPROC>(eglGetProcAddress("eglGetPlatformDisplayEXT"));
    const EGLint metal[] = {0x3203, 0x3489, EGL_NONE};  // ANGLE on Metal
    EGLDisplay d = platform != nullptr ? platform(0x3202, nullptr, metal) : EGL_NO_DISPLAY;
    if (d == EGL_NO_DISPLAY || !eglInitialize(d, nullptr, nullptr)) {
        d = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (!eglInitialize(d, nullptr, nullptr)) return false;
    }
    const EGLint ca[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_NONE};
    EGLConfig config;
    EGLint count = 0;
    eglChooseConfig(d, ca, &config, 1, &count);
    const EGLint xa[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE}, sa[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
    const EGLContext context = eglCreateContext(d, config, nullptr, xa);
    const EGLSurface surface = eglCreatePbufferSurface(d, config, sa);
    return eglMakeCurrent(d, surface, surface, context) == EGL_TRUE;
}

constexpr const char* kLayerVertex = R"(#version 300 es
layout(location = 0) in vec4 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() { gl_Position = aPos; vUv = aUv; }
)";
constexpr const char* kLayerFragment = R"(#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uTex;
out vec4 o;
void main() { o = texture(uTex, vUv); }
)";

constexpr const char* kCountFragment = R"(#version 300 es
precision highp float;
out vec4 o;
void main() { o = vec4(1.0); }
)";

GLuint layerProgram = 0, countProgram = 0, target = 0, counter = 0;

GLuint Link(const char* fragment) {
    const GLuint vs = glCreateShader(GL_VERTEX_SHADER), fs = glCreateShader(GL_FRAGMENT_SHADER), program = glCreateProgram();
    glShaderSource(vs, 1, &kLayerVertex, nullptr);
    glShaderSource(fs, 1, &fragment, nullptr);
    glCompileShader(vs);
    glCompileShader(fs);
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glLinkProgram(program);
    return program;
}

GLuint Target(GLuint& picture) {
    GLuint fbo;
    glGenTextures(1, &picture);
    glBindTexture(GL_TEXTURE_2D, picture);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_SRGB8_ALPHA8, args.W, args.H);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, picture, 0);
    return fbo;
}

// What the compositor does with one layer: its swapchain picture (with mip levels) on the quad, premultiplied, in linear light.
// Returns the pixels it covers.
float Compose(GLuint texture, const V corners[4]) {
    const V eye{-0.032f, 0, 0};
    const float p = args.pitch * kPi / 180;
    float v[4 * 6];
    const int uv[4][2] = {{0, 0}, {1, 0}, {0, 1}, {1, 1}};
    for (int i = 0; i < 4; ++i) {
        const V c = corners[i] - eye;
        // The head looks down by the pitch: turn the world up around x.
        const float yy = c.y * std::cos(p) - c.z * std::sin(p), w = -c.z * std::cos(p) - c.y * std::sin(p);
        const float vv[6] = {c.x * 2 * args.focal / args.W, yy * 2 * args.focal / args.H, 0, w, float(uv[i][0]), float(uv[i][1])};
        memcpy(v + i * 6, vv, sizeof(vv));
    }
    glBindFramebuffer(GL_FRAMEBUFFER, target);
    glViewport(0, 0, args.W, args.H);
    glEnable(GL_BLEND);
    glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    glUseProgram(layerProgram);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, texture);
    GLuint vao, vbo;
    glGenVertexArrays(1, &vao);
    glGenBuffers(1, &vbo);
    glBindVertexArray(vao);
    glBindBuffer(GL_ARRAY_BUFFER, vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(v), v, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 4, GL_FLOAT, GL_FALSE, 24, nullptr);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 24, reinterpret_cast<void*>(16));
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glDisable(GL_BLEND);
    // The pixels it covers, transparent ones too.
    glBindFramebuffer(GL_FRAMEBUFFER, counter);
    glClearColor(0, 0, 0, 0);
    glClear(GL_COLOR_BUFFER_BIT);
    glUseProgram(countProgram);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    std::vector<uint8_t> hits(size_t(args.W) * args.H * 4);
    glReadPixels(0, 0, args.W, args.H, GL_RGBA, GL_UNSIGNED_BYTE, hits.data());
    long inside = 0;
    for (size_t i = 0; i < hits.size(); i += 4) inside += hits[i] > 127;
    return float(inside);
}

// A swapchain picture as QuadLayers makes it.
GLuint LayerPicture(QuadRenderer& copy, const QuadDesc& quad, int border, int rim) {
    const int w = quad.contentWidth + 2 * border, h = quad.contentHeight + 2 * border;
    const int mips = LayerMipLevels(w, h, rim);
    GLuint texture, fbo;
    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_2D, texture);
    glTexStorage2D(GL_TEXTURE_2D, mips, GL_SRGB8_ALPHA8, w, h);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
    glClearColor(0, 0, 0, 0);
    glClear(GL_COLOR_BUFFER_BIT);
    glViewport(border, border, quad.contentWidth, quad.contentHeight);
    copy.DrawFullscreen(quad, nullptr, nullptr);
    glBindTexture(GL_TEXTURE_2D, texture);
    glGenerateMipmap(GL_TEXTURE_2D);
    if (glGetError() != GL_NO_ERROR) fprintf(stderr, "GL error\n");
    // The rim must be empty, or the layer's edge shows.
    std::vector<uint8_t> px(size_t(w) * h * 4);
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
    int most = 0;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            if (x < rim || y < rim || x >= w - rim || y >= h - rim) most = std::max<int>(most, px[(size_t(y) * w + x) * 4 + 3]);
        }
    }
    if (most > 1) printf("rim of shape %d: alpha up to %d of 255\n", quad.solidShape, most);
    return texture;
}

void Corners(V middle, V right, V up, float w, float h, V out[4]) {
    for (int i = 0; i < 4; ++i) out[i] = middle + right * (w * (i & 1 ? 0.5f : -0.5f)) + up * (h * (i & 2 ? 0.5f : -0.5f));
}

void WritePng(const std::string& path, const std::vector<uint8_t>& rgba) {
    char command[1024];
    snprintf(command, sizeof(command), "ffmpeg -v error -y -f rawvideo -pix_fmt rgba -s %dx%d -i - -vf vflip '%s'", args.W, args.H, path.c_str());
    FILE* f = popen(command, "w");
    fwrite(rgba.data(), 1, rgba.size(), f);
    pclose(f);
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 4) return puts(kHelp), 1;
    args.W = atoi(argv[1]);
    args.H = atoi(argv[2]);
    for (int i = 4; i < argc; ++i) {
        const std::string a = argv[i];
        if (a == "--old") { args.old = true; continue; }
        if (a == "--miss") { args.miss = true; continue; }
        if (i + 1 >= argc) return puts(kHelp), 1;
        const char* v = argv[++i];
        if (a == "--focal") args.focal = atof(v);
        else if (a == "--pitch") args.pitch = atof(v);
        else if (a == "--screen") args.screen = atof(v);
        else if (a == "--aim") sscanf(v, "%f,%f", &args.aimX, &args.aimY);
        else if (a == "--hand") sscanf(v, "%f,%f,%f", &args.hand.x, &args.hand.y, &args.hand.z);
        else if (a == "--active") args.active = atof(v);
        else if (a == "--pressed") args.pressed = atof(v);
        else if (a == "--alpha") args.alpha = atof(v);
        else if (a == "--accent") args.accent = static_cast<int>(strtol(v, nullptr, 16));
        else return puts(kHelp), 1;
    }
    std::vector<uint8_t> px(size_t(args.W) * args.H * 4), flipped(px.size());
    if (fread(px.data(), 1, px.size(), stdin) != px.size()) return fprintf(stderr, "picture too short\n"), 1;
    for (int y = 0; y < args.H; ++y) memcpy(&flipped[size_t(y) * args.W * 4], &px[size_t(args.H - 1 - y) * args.W * 4], size_t(args.W) * 4);
    if (!InitGl()) return fprintf(stderr, "no OpenGL ES\n"), 1;
    QuadRenderer copy;
    if (!copy.Init(/*linearOutput=*/true, /*highPrecision=*/true)) return 1;
    GLuint picture;
    counter = Target(picture);
    target = Target(picture);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, args.W, args.H, GL_RGBA, GL_UNSIGNED_BYTE, flipped.data());
    layerProgram = Link(kLayerFragment);
    countProgram = Link(kCountFragment);

    // Kotlin XrTheaterInput / LaserGeometry / PointerLook, written again.
    const V head{0, 0, 0}, hit{args.aimX, args.aimY, -args.screen};
    const V away = Unit(V{0.5f, 0.25f, -1});
    const V end = args.miss ? args.hand + away * 0.3f : hit;
    const float distance = std::sqrt(Dot(end - args.hand, end - args.hand));
    const V along = Unit(end - args.hand);
    const float from = args.old ? 0 : 0.03f;
    const float to = args.old || args.miss ? distance : std::min(0.7f * distance, 1.1f);
    const V middle = args.hand + along * ((from + to) / 2);
    V face = head - middle;
    face = Unit(face - along * Dot(face, along));
    V corners[4];
    QuadDesc beam, cursor;
    beam.content = cursor.content = QuadContent::kSolid;
    float beamPx, cursorPx = 0;
    if (args.old) {
        const float grey = args.miss ? 0.4f : 0.85f;
        for (int i = 0; i < 3; ++i) beam.color[i] = grey;
        beam.contentWidth = 4;
        beam.contentHeight = 256;
        const float sx = (4 + 2 * 16) / 4.0f, sy = (256 + 2 * 16) / 256.0f;
        Corners(middle, Cross(along, face), along, 0.003f * sx, (to - from) * sy, corners);
        beamPx = Compose(LayerPicture(copy, beam, kEdgeBorderPx, kEdgeBorderPx), corners);
        if (!args.miss) {
            if (args.pressed > 0.5f) cursor.color[1] = 0.35f, cursor.color[2] = 0.2f;
            cursor.contentWidth = cursor.contentHeight = 16;
            Corners(hit, {1, 0, 0}, {0, 1, 0}, 0.016f * 3, 0.016f * 3, corners);
            cursorPx = Compose(LayerPicture(copy, cursor, kEdgeBorderPx, kEdgeBorderPx), corners);
        }
    } else {
        const float color[4] = {0.96f, 0.97f, 1.0f, args.alpha * (args.miss ? 0.5f : 1.0f)};
        memcpy(beam.color, color, sizeof(color));
        beam.solidShape = static_cast<int32_t>(SolidShape::kBeam);
        beam.contentWidth = 16;
        beam.contentHeight = 64;
        Corners(middle, Cross(along, face), along, 0.010f, to - from, corners);
        beamPx = Compose(LayerPicture(copy, beam, 0, kSolidShapeRimPx), corners);
        if (!args.miss) {
            memcpy(cursor.color, color, sizeof(color));
            if (args.accent >= 0) {
                // Kotlin PointerLook.setPressedColor, written again.
                float c[3];
                for (int i = 0; i < 3; ++i) {
                    const float s = ((args.accent >> (16 - 8 * i)) & 0xFF) / 255.0f;
                    c[i] = s <= 0.04045f ? s / 12.92f : std::pow((s + 0.055f) / 1.055f, 2.4f);
                }
                float luminance = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2];
                if (luminance > 0 && luminance < 0.18f) {
                    const float gain = std::min(0.18f / luminance, 1 / std::max({c[0], c[1], c[2]}));
                    for (float& x : c) x *= gain;
                    luminance *= gain;
                }
                const float share = std::max(0.0f, (0.18f - luminance) / (1 - luminance));
                for (int i = 0; i < 3; ++i) {
                    const float lifted = c[i] + (1 - c[i]) * share;
                    const float s = lifted <= 0.0031308f ? lifted * 12.92f : 1.055f * std::pow(lifted, 1 / 2.4f) - 0.055f;
                    cursor.color[i] = color[i] + (s - color[i]) * args.pressed;
                }
            }
            cursor.solidShape = static_cast<int32_t>(SolidShape::kCursor);
            cursor.solidState[0] = args.active;
            cursor.solidState[1] = args.pressed;
            cursor.contentWidth = cursor.contentHeight = 48;
            const float size = std::sqrt(Dot(hit, hit)) * 1.3f * kPi / 180;
            Corners(hit, {1, 0, 0}, {0, 1, 0}, size, size, corners);
            cursorPx = Compose(LayerPicture(copy, cursor, 0, kSolidShapeRimPx), corners);
        }
    }
    printf("%s: covered pixels per eye: beam %.0f, cursor %.0f, together %.0f (%.2f %% of the picture)\n", argv[3], beamPx, cursorPx,
           beamPx + cursorPx, 100.0f * (beamPx + cursorPx) / (float(args.W) * args.H));
    glBindFramebuffer(GL_FRAMEBUFFER, target);
    glReadPixels(0, 0, args.W, args.H, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
    for (size_t i = 3; i < px.size(); i += 4) px[i] = 255;
    WritePng(argv[3], px);
    return 0;
}

// PQ2, PQ3 (D115): shows what "Picture sharpness" and the noise against banding do to a film as the viewer sees it: film -> the
// headset's own copy shader (quad_renderer.cpp) into a layer of the headset's size -> the compositor's sampling at the pixel
// density of a Quest 2's screen. See --help.
#include <EGL/egl.h>
#include <EGL/eglext.h>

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

constexpr const char* kHelp = R"(Reads a film picture from stdin (RGBA, 8 bit; with --pq 16 bit little endian, PQ code values, BT.2020) and writes what an eye sees:
  ffmpeg -i film.png -f rawvideo -pix_fmt rgba - | sharppreview 1920 1080 OUT.png [options]
Options:
  --amount A             sharpening (XrQuad.sharpen; -1 = off, the picture as before; 0 = only the better scaling down)
  --limit L              largest change of an edge (default as in the headset)
  --mips 0|1             force the layer's mip levels off or on (default: as the headset decides)
  --filter ss|none       the compositor's super-sampling (four samples per pixel; default ss)
  --ideal                instead: the film scaled straight to the screen with a Lanczos filter of 24 x 24 samples (the reference)
  --rect u,v,w,h         the eye's part of the film (3D layouts; v from the bottom; default 0,0,1,1)
  --screen 6.64 --distance 5.25 --curve 0.2 --focal 1146   the user's screen; pixels per tangent of the headset's screen
  --look yaw,pitch,roll  where the head looks, degrees        --size WxH   the part of the view (default 1100x700)
  --no-noise             without the noise of PQ2 (with --pq)     --frame N   picture number (the noise changes with it)
  --layer                writes the layer's inner picture instead of the view)";

struct Args {
    int W = 0, H = 0, w = 1100, h = 700, frame = 1, mips = -1;
    float amount = -1, limit = PictureSharpen().limit, screen = 6.64f, distance = 5.25f, curve = 0.2f, focal = 1146, look[3] = {0, 0, 0};
    float rect[4] = {0, 0, 1, 1};
    bool ss = true, ideal = false, pq = false, noise = true, layer = false;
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

constexpr const char* kViewVertex = R"(#version 300 es
out vec2 vAt;
void main() { vAt = vec2(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0); gl_Position = vec4(vAt, 0.0, 1.0); }
)";
// The compositor: a ray per pixel to the curved screen, then its samples of the layer. Everything in linear light.
constexpr const char* kViewFragment = R"(#version 300 es
precision highp float;
in vec2 vAt;
uniform sampler2D uTex;
uniform vec2 uHalf;     // half the view, tangents
uniform mat3 uHead;
uniform vec4 uScreen;   // width along the arc, height, distance, radius
uniform vec4 uInner;    // the picture's place in the texture
uniform int uMode;      // 0 one sample, 1 four, 2 ideal
out vec4 o;
vec2 film(vec2 at) {
    vec3 d = uHead * vec3(at * uHalf, -1.0);
    float cz = uScreen.w - uScreen.z;  // the cylinder's axis: its radius in front of the picture's middle
    float a = d.x * d.x + d.z * d.z, b = -2.0 * d.z * cz, c = cz * cz - uScreen.w * uScreen.w;
    float t = (-b + sqrt(b * b - 4.0 * a * c)) / (2.0 * a);
    vec3 p = d * t;
    return vec2(atan(p.x, -(p.z - cz)) * uScreen.w / uScreen.x, p.y / uScreen.y) + 0.5;
}
float lanczos(float x) {
    x = abs(x) * 3.14159265;
    if (x < 1e-4) return 1.0;
    return x >= 6.2831853 ? 0.0 : sin(x) * sin(x * 0.5) / (x * x * 0.5);
}
void main() {
    vec2 uv = film(vAt);

    bool inside = all(greaterThan(uv, vec2(0.0))) && all(lessThan(uv, vec2(1.0)));
    vec2 dx = dFdx(uv) * uInner.zw, dy = dFdy(uv) * uInner.zw;
    vec3 sum = vec3(0.0);
    if (uMode == 2) {
        float all_ = 0.0;
        for (int j = 0; j < 24; ++j) for (int i = 0; i < 24; ++i) {
            vec2 s = (vec2(float(i), float(j)) + 0.5) / 6.0 - 2.0;
            float w = lanczos(s.x) * lanczos(s.y);
            sum += w * textureLod(uTex, uInner.xy + uv * uInner.zw + s.x * dx + s.y * dy, 0.0).rgb;
            all_ += w;
        }
        sum /= all_;
    } else if (uMode == 1) {
        // Each sample stands for half a pixel: so it looks on the Quest 2, where 1080p films show nothing of the mip levels.
        for (int i = 0; i < 4; ++i) {
            vec2 s = vec2((i & 1) == 0 ? -0.25 : 0.25, i < 2 ? -0.25 : 0.25);
            sum += 0.25 * textureGrad(uTex, uInner.xy + uv * uInner.zw + s.x * dx + s.y * dy, 0.5 * dx, 0.5 * dy).rgb;
        }
    } else {
        sum = textureGrad(uTex, uInner.xy + uv * uInner.zw, dx, dy).rgb;
    }
    o = vec4(inside ? max(sum, 0.0) : vec3(0.0), 1.0);
}
)";

GLuint Link(const char* vertex, const char* fragment) {
    const GLuint vs = glCreateShader(GL_VERTEX_SHADER), fs = glCreateShader(GL_FRAGMENT_SHADER), program = glCreateProgram();
    glShaderSource(vs, 1, &vertex, nullptr);
    glShaderSource(fs, 1, &fragment, nullptr);
    glCompileShader(vs);
    glCompileShader(fs);
    char log[2048] = {};
    glGetShaderInfoLog(fs, sizeof(log) - 1, nullptr, log);
    if (log[0] != 0) fprintf(stderr, "%s\n", log);
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glLinkProgram(program);
    return program;
}

GLuint Texture(GLenum format, int mips, int w, int h) {
    GLuint t;
    glGenTextures(1, &t);
    glBindTexture(GL_TEXTURE_2D, t);
    glTexStorage2D(GL_TEXTURE_2D, mips, format, w, h);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, mips > 1 ? GL_LINEAR_MIPMAP_LINEAR : GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    return t;
}

GLuint Target(GLuint texture) {
    GLuint fbo;
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
    return fbo;
}

void WritePng(const std::string& path, int x, int y, int w, int h) {
    std::vector<uint8_t> px(size_t(w) * h * 4);
    glReadPixels(x, y, w, h, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
    for (size_t i = 3; i < px.size(); i += 4) px[i] = 255;
    char command[1024];
    snprintf(command, sizeof(command), "ffmpeg -v error -y -f rawvideo -pix_fmt rgba -s %dx%d -i - -vf vflip '%s'", w, h, path.c_str());
    FILE* f = popen(command, "w");
    fwrite(px.data(), 1, px.size(), f);
    pclose(f);
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 4) return puts(kHelp), 1;
    args.W = atoi(argv[1]);
    args.H = atoi(argv[2]);
    for (int i = 4; i < argc; ++i) {
        const std::string a = argv[i];
        if (a == "--ideal") { args.ideal = true; continue; }
        if (a == "--pq") { args.pq = true; continue; }
        if (a == "--no-noise") { args.noise = false; continue; }
        if (a == "--layer") { args.layer = true; continue; }
        if (i + 1 >= argc) return puts(kHelp), 1;
        const char* v = argv[++i];
        if (a == "--amount") args.amount = atof(v);
        else if (a == "--limit") args.limit = atof(v);
        else if (a == "--mips") args.mips = atoi(v);
        else if (a == "--filter") args.ss = !strcmp(v, "ss");
        else if (a == "--rect") sscanf(v, "%f,%f,%f,%f", args.rect, args.rect + 1, args.rect + 2, args.rect + 3);
        else if (a == "--screen") args.screen = atof(v);
        else if (a == "--distance") args.distance = atof(v);
        else if (a == "--curve") args.curve = atof(v);
        else if (a == "--focal") args.focal = atof(v);
        else if (a == "--look") sscanf(v, "%f,%f,%f", args.look, args.look + 1, args.look + 2);
        else if (a == "--size") sscanf(v, "%dx%d", &args.w, &args.h);
        else if (a == "--frame") args.frame = atoi(v);
        else return puts(kHelp), 1;
    }
    std::vector<uint8_t> px(size_t(args.W) * args.H * (args.pq ? 8 : 4));
    if (fread(px.data(), 1, px.size(), stdin) != px.size()) return fprintf(stderr, "picture too short\n"), 1;
    if (!InitGl()) return fprintf(stderr, "no OpenGL ES\n"), 1;
    ditherOff = !args.noise;
    QuadRenderer copy;
    if (!copy.Init(/*linearOutput=*/true, /*highPrecision=*/true)) return 1;

    ExternalTexture film;
    film.id = 1;
    film.hasFrame = true;
    film.frameCounter = args.frame;
    const float flip[16] = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};
    memcpy(film.transform, flip, sizeof(flip));
    if (args.pq) {
        film.name = Texture(GL_RGBA16F, 1, args.W, args.H);
        std::vector<float> f(size_t(args.W) * args.H * 4);
        const auto* codes = reinterpret_cast<const uint16_t*>(px.data());
        for (size_t i = 0; i < f.size(); ++i) f[i] = codes[i] / 65535.0f;
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, args.W, args.H, GL_RGBA, GL_FLOAT, f.data());
        // Kotlin ColorMath.uniforms: PQ, BT.2390, soft gamut mapping; source peak 1000, white 203 nits.
        const float color[kColorParamCount] = {1, 2, 1, 0, 1000, 203, 0.7518f, 0.5807f, 0.6586f, 1, 1, 1};
        memcpy(film.color, color, sizeof(color));
    } else {
        film.name = Texture(args.ideal ? GL_SRGB8_ALPHA8 : GL_RGBA8, 1, args.W, args.H);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, args.W, args.H, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
    }

    // The layer, as QuadLayers makes it.
    const LayerSize eye = EyeContentSize(args.W, args.H, args.rect[2], args.rect[3]);
    const LayerSize limit = VideoLayerLimit(eye.width, eye.height, 8192, 8192, kEdgeBorderPx);
    const BorderedLayer fit = FitBorderedLayer(eye.width, eye.height, 1, limit.width, limit.height, kEdgeBorderPx);
    const float height = args.screen * 9 / 16;
    const float eyePixels = args.focal / kDisplayPerEyePixel;
    const float across = TexelsPerDisplayPixel(fit.inner.width, args.screen, args.distance, eyePixels);
    const float down = TexelsPerDisplayPixel(fit.inner.height, height, args.distance, eyePixels);
    bool mips = args.amount < 0 || SharpLayerKeepsMips(std::max(across, down), true);
    if (args.mips >= 0) mips = args.mips != 0;
    const int levels = mips ? LayerMipLevels(fit.total.width, fit.total.height, kEdgeBorderPx) : 1;
    const GLuint layer = Texture(GL_SRGB8_ALPHA8, levels, fit.total.width, fit.total.height);
    Target(layer);
    glClearColor(0, 0, 0, 0);
    glClear(GL_COLOR_BUFFER_BIT);
    glViewport(kEdgeBorderPx, kEdgeBorderPx, fit.inner.width, fit.inner.height);
    QuadDesc quad;
    quad.content = QuadContent::kExternalTexture;
    quad.textureId = 1;
    PictureSharpen sharpen;
    sharpen.amount = args.amount;
    sharpen.limit = args.limit;
    sharpen.step[0] = SharpenStep(across * eye.width / fit.inner.width) / eye.width;
    sharpen.step[1] = SharpenStep(down * eye.height / fit.inner.height) / eye.height;
    sharpen.halfTexel[0] = 0.5f / eye.width;
    sharpen.halfTexel[1] = 0.5f / eye.height;
    copy.DrawFullscreen(quad, &film, args.rect, -1, {}, sharpen);
    if (args.layer) return WritePng(argv[3], kEdgeBorderPx, kEdgeBorderPx, fit.inner.width, fit.inner.height), 0;
    glBindTexture(GL_TEXTURE_2D, layer);
    if (levels > 1) glGenerateMipmap(GL_TEXTURE_2D);

    // The view.
    Target(Texture(GL_SRGB8_ALPHA8, 1, args.w, args.h));
    glViewport(0, 0, args.w, args.h);
    const GLuint view = Link(kViewVertex, kViewFragment);
    glUseProgram(view);
    const float toRad = kPi / 180, y = args.look[0] * toRad, p = args.look[1] * toRad, r = args.look[2] * toRad;
    const float cy = cosf(y), sy = sinf(y), cp = cosf(p), sp = sinf(p), cr = cosf(r), sr = sinf(r);
    // Rows of Ry * Rx * Rz.
    const float m[3][3] = {{cy * cr + sy * sp * sr, -cy * sr + sy * sp * cr, sy * cp}, {cp * sr, cp * cr, -sp},
                           {-sy * cr + cy * sp * sr, sy * sr + cy * sp * cr, cy * cp}};
    glUniformMatrix3fv(glGetUniformLocation(view, "uHead"), 1, GL_TRUE, &m[0][0]);
    glUniform2f(glGetUniformLocation(view, "uHalf"), 0.5f * args.w / args.focal, 0.5f * args.h / args.focal);
    glUniform4f(glGetUniformLocation(view, "uScreen"), args.screen, height, args.distance, args.distance / std::max(args.curve, 0.001f));
    if (args.ideal) {
        glUniform4f(glGetUniformLocation(view, "uInner"), args.rect[0], 1 - args.rect[1], args.rect[2], -args.rect[3]);
    } else {
        const float tw = fit.total.width, th = fit.total.height;
        glUniform4f(glGetUniformLocation(view, "uInner"), fit.border / tw, fit.border / th, fit.inner.width / tw, fit.inner.height / th);
    }
    glUniform1i(glGetUniformLocation(view, "uMode"), args.ideal ? 2 : args.ss ? 1 : 0);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, args.ideal ? film.name : layer);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    const GLenum error = glGetError();
    if (error != GL_NO_ERROR) return fprintf(stderr, "GL error 0x%x\n", error), 1;
    WritePng(argv[3], 0, 0, args.w, args.h);
    printf("%s: layer %dx%d, %d levels, %.2f x %.2f texels per pixel in the middle, neighbours %.2f x %.2f source texels away\n", argv[3],
           fit.inner.width, fit.inner.height, levels, across, down, sharpen.step[0] * eye.width, sharpen.step[1] * eye.height);
    return 0;
}

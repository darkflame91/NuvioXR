// P3.6: runs the headset's own "3D depth strength" (xr-runtime depth_range.cpp and the copy shader of quad_renderer.cpp) on real
// 3D pictures on the Mac, writes the result and lets an independent matcher (stereo_measure.h) judge it. See --help.
#include <EGL/egl.h>
#include <EGL/eglext.h>

#include <chrono>
#include <cstdio>
#include <cstring>
#include <sstream>
#include <string>
#include <vector>

#include "depth_range.h"
#include "quad_renderer.h"
#include "stereo_measure.h"

using namespace nuvioxr;

namespace {

constexpr const char* kHelp = R"(Reads full side-by-side RGBA pictures from stdin (left eye left, each eye at the film's shape):
  ffmpeg -i pair.png -f rawvideo -pix_fmt rgba - | depthpreview W H [options]
W = both eyes. Options:
  --levels -10,-5,5,10   depth strengths
  --screen 6.64          the film's width in metres      --distance 5.25   metres to the screen
  --eye 1                the eye to warp (0 left, 1 right)
  --out PREFIX           writes PREFIX_<picture>_<level>.png (full side by side) and PREFIX_<picture>_map.png (parallax found)
  --size WxH             size of an eye's output picture (default: as the source)
  --no-measure           pictures only
  --steady               instead, for consecutive pictures: how much more the result changes from picture to picture than the film
                         itself does where the film stands still (1.00 = no more), and how much the shift trembles there (% of the width)
  --layouts              instead: packs the pair in every 3D layout, copies each eye out of it as the headset does and lets the judge
                         compare its parallax with the pair's
  --map-only             judges only the parallax the shaders find (fast); --out then also writes where it is off
  --gate                 instead, for consecutive pictures: the difference of the eyes' mean colours as the shaders follow it (the depth
                         fades out from 0.1 to 0.2, "Eyes of quite different colour" in depth_range.cpp)
Prints for each level what the judge finds: how much of the wanted change arrived (1 = all), the error of the parallax in percent of
the width (median, 90 % of the points), points that are more than 0.15 % off, and the sharpness against the source ("seen": at the size it has
in the headset).)";

struct Args {
    int W = 0, H = 0, eye = 1, outW = 0, outH = 0;
    float screen = 6.64f, distance = 5.25f;
    std::vector<int> levels{-10, -5, 5, 10};
    std::string out;
    bool measure = true, mapOnly = false, layouts = false, steady = false, gate = false;
} args;

// Kotlin DepthRange.forFilm and map, written again from the definition: distances, not shares.
DepthRangeParams ParamsFor(int level) {
    const float turn = 0.0349f * args.distance / 0.063f, part = std::clamp(0.01745f * args.distance / 0.063f, 0.25f, 1.0f);
    return {1.0f + level / 10.0f * (level > 0 ? part : 1.0f), 0.063f / args.screen, std::min(2.0f / 3.0f, turn / (1.0f + turn))};
}
// Within the picture. Above 1 the frame itself comes nearer as well: FrameShift(), in the poses of the headset's layers.
float FrameShift(const DepthRangeParams& p) { return p.gain > 1 ? (p.gain - 1) * 0.063f / args.screen : 0; }
float Wanted(float share, const DepthRangeParams& p) {
    const float e = 0.063f, d = args.distance, x = share * args.screen;  // metres on the screen
    if (p.gain > 1) {
        if (x >= e) return share + FrameShift(p);  // seen as before
        const float away = d * e / (e - x), seen = away / p.gain;  // metres from the viewer: all nearer by the same factor
        const float same = (e - e * d / seen) / args.screen + FrameShift(p);
        if (x >= 0) return same;
        const float limit = p.nearLimit / (1 - p.nearLimit) * e / args.screen;  // half of the gain is left here
        return share + (same - share) / (1 + share * share / (limit * limit));
    }
    if (x >= e) return share * 2 * p.gain / (1 + p.gain);
    const float z = d * x / (e - x);  // metres behind the screen
    if (z > d) return share * 2 * p.gain / (1 + p.gain);
    return e * z * p.gain / (d + z * p.gain) / args.screen;
}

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
    return eglMakeCurrent(d, eglCreatePbufferSurface(d, config, sa), eglCreatePbufferSurface(d, config, sa), context) == EGL_TRUE;
}

void WritePng(const std::string& path, const std::vector<uint8_t>& rgba, int w, int h) {
    char command[1024];
    snprintf(command, sizeof(command), "ffmpeg -v error -y -f rawvideo -pix_fmt rgba -s %dx%d -i - -compression_level 2 '%s'", w, h, path.c_str());
    FILE* f = popen(command, "w");
    fwrite(rgba.data(), 1, rgba.size(), f);
    pclose(f);
}

// As the viewer sees it: about 1300 of the headset's pixels across the picture (6.6 m wide, 5.25 m away).
float SeenSharpness(const std::vector<uint8_t>& p, int w, int h) {
    const Gray g = Reduce(p.data(), w, 0, w, h, w * 2 / 3, h * 2 / 3);
    double sum = 0;
    for (int y = 1; y < g.h - 1; ++y) {
        for (int x = g.w / 20; x < g.w - g.w / 20; ++x) sum += std::fabs(2 * g.at(x, y) - g.at(x - 1, y) - g.at(x + 1, y));
    }
    return float(sum);
}

float Sharpness(const std::vector<uint8_t>& p, int w, int h) {
    double sum = 0;
    for (int y = 1; y < h - 1; y += 2) {
        for (int x = w / 20; x < w - w / 20; ++x) {
            const uint8_t* c = &p[(size_t(y) * w + x) * 4 + 1];
            sum += std::abs(2 * c[0] - c[-4] - c[4]);
        }
    }
    return float(sum);
}

// Part A of P3.6: every 3D layout through the headset's copy shader and source regions (StereoMath.eyeRects).
void CheckLayouts(QuadRenderer& copy, const std::vector<uint8_t>& px, int W, int H) {
    const int w = W / 2;
    struct Layout { const char* name; int fw, fh; float rect[2][4]; bool sequential; };
    const Layout layouts[] = {
            {"side by side, full", 2 * w, H, {{0, 0, 0.5f, 1}, {0.5f, 0, 0.5f, 1}}, false},
            {"side by side, half", w, H, {{0, 0, 0.5f, 1}, {0.5f, 0, 0.5f, 1}}, false},
            {"top-bottom, full", w, 2 * H, {{0, 0.5f, 1, 0.5f}, {0, 0, 1, 0.5f}}, false},
            {"top-bottom, half", w, H, {{0, 0.5f, 1, 0.5f}, {0, 0, 1, 0.5f}}, false},
            {"MVC / MV-HEVC (one eye at a time)", w, H, {{0, 0, 1, 1}, {0, 0, 1, 1}}, true},
    };
    const int mw = 960, mh = 960 * H / w;
    const Parallax real = StereoMeasure::Run(Reduce(px.data(), W, 0, w, H, mw, mh), Reduce(px.data(), W, w, w, H, mw, mh), -80, 60);
    for (const Layout& l : layouts) {
        Gray shown[2];
        for (int e = 0; e < 2; ++e) {
            std::vector<uint8_t> frame(size_t(l.fw) * l.fh * 4);
            for (int y = 0; y < l.fh; ++y) {
                for (int x = 0; x < l.fw; ++x) {
                    // The packed frame as the encoder makes it: nearest whole pixels of the eye that belongs there, box-averaged.
                    const bool sbs = l.rect[0][2] < 1, tb = l.rect[0][3] < 1;
                    const int ew = sbs ? l.fw / 2 : l.fw, eh = tb ? l.fh / 2 : l.fh;
                    const int from = l.sequential ? e : sbs ? x / ew : tb ? y / eh : 0;
                    const int sx = (sbs ? x % ew : x), sy = (tb ? y % eh : y), nx = w / ew, ny = H / eh;
                    for (int c = 0; c < 4; ++c) {
                        int sum = 0;
                        for (int j = 0; j < ny; ++j) for (int i = 0; i < nx; ++i) sum += px[(size_t(sy * ny + j) * W + from * w + sx * nx + i) * 4 + c];
                        frame[(size_t(y) * l.fw + x) * 4 + c] = uint8_t(sum / (nx * ny));
                    }
                }
            }
            ExternalTexture film;
            film.id = 1;
            film.hasFrame = true;
            const float flip[16] = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};
            memcpy(film.transform, flip, sizeof(flip));
            GLuint names[2], fbo;
            glGenTextures(2, names);
            film.name = names[0];
            const int ow = int(l.fw * l.rect[e][2]), oh = int(l.fh * l.rect[e][3]);  // EyeContentSize: 1:1
            for (int t = 0; t < 2; ++t) {
                glBindTexture(GL_TEXTURE_2D, names[t]);
                glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, t == 0 ? l.fw : ow, t == 0 ? l.fh : oh);
                for (GLenum p : {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) glTexParameteri(GL_TEXTURE_2D, p, GL_LINEAR);
                for (GLenum p : {GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T}) glTexParameteri(GL_TEXTURE_2D, p, GL_CLAMP_TO_EDGE);
            }
            glBindTexture(GL_TEXTURE_2D, names[0]);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, l.fw, l.fh, GL_RGBA, GL_UNSIGNED_BYTE, frame.data());
            glGenFramebuffers(1, &fbo);
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, names[1], 0);
            glViewport(0, 0, ow, oh);
            QuadDesc quad;
            quad.content = QuadContent::kExternalTexture;
            quad.textureId = 1;
            memcpy(quad.eyeSrcRect, l.rect, sizeof(l.rect));
            copy.DrawFullscreen(quad, &film, l.rect[e]);
            std::vector<uint8_t> out(size_t(ow) * oh * 4), up(size_t(w) * H * 4);
            glReadPixels(0, 0, ow, oh, GL_RGBA, GL_UNSIGNED_BYTE, out.data());
            // The layer is as wide as the film whatever its texture's size: the compositor stretches it.
            for (int y = 0; y < H; ++y) {
                for (int x = 0; x < w; ++x) memcpy(&up[(size_t(y) * w + x) * 4], &out[(size_t(oh - 1 - y * oh / H) * ow + x * ow / w) * 4], 4);
            }
            shown[e] = Reduce(up.data(), w, 0, w, H, mw, mh);
            glDeleteTextures(2, names);
            glDeleteFramebuffers(1, &fbo);
        }
        const Parallax got = StereoMeasure::Run(shown[0], shown[1], -80, 60);
        double ab = 0, aa = 0;
        std::vector<float> off;
        for (size_t k = 0; k < real.left.size(); ++k) {
            if (std::isnan(real.left[k]) || std::isnan(got.left[k])) continue;
            const float a = real.left[k] / mw * 100, b = got.left[k] / mw * 100;
            if (std::fabs(a - b) < 0.5f) ab += a * b, aa += a * a;  // the rest: one of the two matches is wrong
            off.push_back(std::fabs(a - b));
        }
        printf("%-34s parallax x %.3f of the pair's, median difference %.3f %%, 95 %% within %.3f %%\n", l.name, ab / aa, Percentile(off, .5f), Percentile(off, .95f));
    }
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 3 || !strcmp(argv[1], "--help")) return puts(kHelp), 1;
    args.W = atoi(argv[1]);
    args.H = atoi(argv[2]);
    for (int i = 3; i < argc; ++i) {
        const std::string a = argv[i];
        const char* v = i + 1 < argc ? argv[i + 1] : "";
        if (a == "--no-measure") { args.measure = false; continue; }
        if (a == "--steady") { args.steady = true; continue; }
        if (a == "--gate") { args.gate = true; continue; }
        if (a == "--layouts") { args.layouts = true; continue; }
        if (a == "--map-only") { args.mapOnly = true; continue; }
        ++i;
        if (a == "--levels") {
            args.levels.clear();
            std::stringstream s(v);
            for (std::string t; std::getline(s, t, ',');) args.levels.push_back(atoi(t.c_str()));
        } else if (a == "--screen") args.screen = atof(v);
        else if (a == "--distance") args.distance = atof(v);
        else if (a == "--eye") args.eye = atoi(v);
        else if (a == "--out") args.out = v;
        else if (a == "--size") sscanf(v, "%dx%d", &args.outW, &args.outH);
        else return fprintf(stderr, "unknown option %s\n", a.c_str()), 1;
    }
    if (!InitGl()) return fputs("no GL\n", stderr), 1;
    const int W = args.W, H = args.H, w = W / 2;
    const int ow = args.outW > 0 ? args.outW : w, oh = args.outH > 0 ? args.outH : H;
    QuadRenderer copy;
    DepthRangeRenderer range;
    while (!range.ready() && !range.failed()) range.InitStep();
    if (!copy.Init(false, true) || !range.ready()) return 1;
    ExternalTexture film;
    film.id = 1;
    film.hasFrame = true;
    const float flip[16] = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};  // as a SurfaceTexture: row 0 = top
    memcpy(film.transform, flip, sizeof(flip));
    glGenTextures(1, &film.name);
    glBindTexture(GL_TEXTURE_2D, film.name);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, W, H);
    for (GLenum p : {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) glTexParameteri(GL_TEXTURE_2D, p, GL_LINEAR);
    for (GLenum p : {GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T}) glTexParameteri(GL_TEXTURE_2D, p, GL_CLAMP_TO_EDGE);
    GLuint target, fbo;
    glGenTextures(1, &target);
    glBindTexture(GL_TEXTURE_2D, target);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, ow, oh);
    glGenFramebuffers(1, &fbo);
    QuadDesc quad;
    quad.content = QuadContent::kExternalTexture;
    quad.textureId = 1;
    const float rects[2][4] = {{0, 0, 0.5f, 1}, {0.5f, 0, 0.5f, 1}};
    memcpy(quad.eyeSrcRect, rects, sizeof(rects));
    std::vector<uint8_t> px(size_t(W) * H * 4), eye(size_t(ow) * oh * 4), flipped(eye.size()), plain, sheet;
    const auto Render = [&](GLuint shift, int e) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0);
        glViewport(0, 0, ow, oh);
        copy.DrawFullscreen(quad, &film, quad.eyeSrcRect[e], -1, {shift, float(W)});
        glReadPixels(0, 0, ow, oh, GL_RGBA, GL_UNSIGNED_BYTE, eye.data());
        for (int y = 0; y < oh; ++y) memcpy(&flipped[size_t(y) * ow * 4], &eye[size_t(oh - 1 - y) * ow * 4], size_t(ow) * 4);
        return flipped;
    };
    struct Sum { double got = 0, want = 0; std::vector<float> errors; double sharp = 0, seen = 0, known = 0, before = 0; int n = 0; };
    std::vector<Sum> sums(args.levels.size());
    struct Before { Gray film, result; std::vector<float> move; double of = 0, by = 0, tremble = 0; size_t points = 0; };
    std::vector<Before> before(args.levels.size());
    double mapOff = 0, mapMedian = 0;
    int maps = 0;
    const int mw = 960, mh = 960 * oh / ow;
    for (int n = 1; fread(px.data(), 1, px.size(), stdin) == px.size(); ++n) {
        if (args.layouts) {
            CheckLayouts(copy, px, W, H);
            continue;
        }
        glBindTexture(GL_TEXTURE_2D, film.name);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, W, H, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
        for (int e = 0; e < 2; ++e) range.Capture(e, true, film.name, flip, rects[e], w, H, 16.0f / 9);
        range.Measure(args.eye);
        if (args.gate) {
            float at[4] = {};
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, range.parallaxForTest(), 0);
            glReadPixels(range.width() / 2, range.height() / 2, 1, 1, GL_RGBA, GL_FLOAT, at);
            printf("%d gate %.4f\n", n, at[3]);
            continue;
        }
        const std::vector<uint8_t> reference = Render(0, 1 - args.eye);
        plain = Render(0, args.eye);
        if (args.steady) {
            const Gray p = Reduce(plain.data(), ow, 0, ow, oh, mw, mh);
            for (size_t i = 0; i < args.levels.size(); ++i) {
                range.MakeShift(ParamsFor(args.levels[i]));
                const std::vector<uint8_t> out = Render(range.shift(), args.eye);
                const Gray g = Reduce(out.data(), ow, 0, ow, oh, mw, mh);
                std::vector<float> move(size_t(range.width()) * range.height() * 4);
                glBindFramebuffer(GL_FRAMEBUFFER, fbo);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, range.shift(), 0);
                glReadPixels(0, 0, range.width(), range.height(), GL_RGBA, GL_FLOAT, move.data());
                Before& b = before[i];
                if (!b.result.v.empty()) {
                    for (int y = 8; y < mh - 8; ++y) {
                        for (int x = mw / 20; x < mw - mw / 20; ++x) {
                            const size_t k = size_t(y) * mw + x;
                            float still = 0;  // of the film, around this point
                            for (int j = -8; j <= 8; j += 4) for (int q = -8; q <= 8; q += 4) still = std::max(still, std::fabs(p.at(x + q, y + j) - b.film.at(x + q, y + j)));
                            if (still > 6) continue;
                            b.of += std::fabs(p.v[k] - b.film.v[k]);
                            b.by += std::fabs(g.v[k] - b.result.v[k]);
                            const size_t m = (size_t(range.height() - 1 - y * range.height() / mh) * range.width() + x * range.width() / mw) * 4;
                            b.tremble += std::fabs(move[m] - b.move[m]) * 100;
                            b.points++;
                        }
                    }
                }
                b.film = p, b.result = g, b.move = move;
            }
            continue;
        }
        const Gray gr = Reduce(reference.data(), ow, 0, ow, oh, mw, mh);
        Parallax was;
        if (args.measure) {
            const Gray gp = Reduce(plain.data(), ow, 0, ow, oh, mw, mh);
            was = args.eye == 1 ? StereoMeasure::Run(gr, gp, -80, 60) : StereoMeasure::Run(gp, gr, -80, 60);
        }
        std::vector<float> found;
        if (args.mapOnly || !args.out.empty()) {
            found.resize(size_t(range.width()) * range.height() * 4);
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, range.parallaxForTest(), 0);
            glReadPixels(0, 0, range.width(), range.height(), GL_RGBA, GL_FLOAT, found.data());
        }
        if (args.mapOnly && args.measure) {
            // On the grid of the eye to warp.
            const std::vector<float>& a = args.eye == 1 ? was.right : was.left;
            std::vector<float> e;
            double doubtful = 0;
            for (size_t k = 0; k < a.size(); ++k) {
                if (std::isnan(a[k])) continue;
                const int x = int(k % mw) * range.width() / mw, y = range.height() - 1 - int(k / mw) * range.height() / mh;
                const float* v = &found[(size_t(y) * range.width() + x) * 4];
                e.push_back(std::fabs(v[0] - a[k] / mw) * 100);
                doubtful += v[1] < 0.5f;
            }
            if (!args.out.empty()) {  // where the shaders and the judge disagree: red too near, blue too far
                std::vector<uint8_t> m(a.size() * 4);
                const Gray g = Reduce(plain.data(), ow, 0, ow, oh, mw, mh);
                for (size_t k = 0; k < a.size(); ++k) {
                    const int x = int(k % mw) * range.width() / mw, y = range.height() - 1 - int(k / mw) * range.height() / mh;
                    const float d = std::isnan(a[k]) ? 0 : (found[(size_t(y) * range.width() + x) * 4] - a[k] / mw) * 100;
                    const uint8_t v = uint8_t(g.v[k] * 0.6f);
                    m[k * 4] = d < -0.3f ? 255 : v, m[k * 4 + 1] = v, m[k * 4 + 2] = d > 0.3f ? 255 : v, m[k * 4 + 3] = 255;
                }
                WritePng(args.out + "_" + std::to_string(n) + "_off.png", m, mw, mh);
            }
            if (e.size() > 5000) {
                const double off = 100.0 * std::count_if(e.begin(), e.end(), [](float x) { return x > 0.3f; }) / e.size();
                printf("%d map error %.3f / %.3f off %.1f %% doubtful %.1f %%\n", n, Percentile(e, .5f), Percentile(e, .9f), off, 100 * doubtful / e.size());
                mapOff += off, mapMedian += Percentile(e, .5f), maps++;
            }
        }
        if (!args.out.empty()) {
            const std::vector<float>& f = found;
            std::vector<uint8_t> m(f.size());
            for (int y = 0; y < range.height(); ++y) {
                for (int x = 0; x < range.width(); ++x) {
                    const float* s = &f[(size_t(range.height() - 1 - y) * range.width() + x) * 4];
                    uint8_t* t = &m[(size_t(y) * range.width() + x) * 4];
                    t[0] = t[1] = t[2] = uint8_t(std::clamp(128 - s[0] * 100 * 40, 0.f, 255.f));
                    if (s[1] < 0.5f) t[0] = 0;  // doubtful: cyan
                    t[3] = 255;
                }
            }
            WritePng(args.out + "_" + std::to_string(n) + "_map.png", m, range.width(), range.height());
        }
        for (size_t i = 0; i < args.levels.size() && !args.mapOnly; ++i) {
            const DepthRangeParams p = ParamsFor(args.levels[i]);
            range.MakeShift(p);
            const std::vector<uint8_t> warped = Render(range.shift(), args.eye);
            if (!args.out.empty()) {
                sheet.resize(size_t(ow) * 2 * oh * 4);
                for (int y = 0; y < oh; ++y) {
                    memcpy(&sheet[size_t(y) * ow * 8 + (args.eye == 1 ? 0 : ow * 4)], &reference[size_t(y) * ow * 4], size_t(ow) * 4);
                    memcpy(&sheet[size_t(y) * ow * 8 + (args.eye == 1 ? ow * 4 : 0)], &warped[size_t(y) * ow * 4], size_t(ow) * 4);
                }
                WritePng(args.out + "_" + std::to_string(n) + "_" + std::to_string(args.levels[i]) + ".png", sheet, ow * 2, oh);
            }
            if (!args.measure) continue;
            const Gray gw = Reduce(warped.data(), ow, 0, ow, oh, mw, mh);
            const Parallax is = args.eye == 1 ? StereoMeasure::Run(gr, gw, -110, 70) : StereoMeasure::Run(gw, gr, -110, 70);
            // On the grid of the reference eye, whose picture does not change.
            const std::vector<float>& a = args.eye == 1 ? was.left : was.right;
            const std::vector<float>& b = args.eye == 1 ? is.left : is.right;
            Sum one;
            for (size_t k = 0; k < a.size(); ++k) {
                if (std::isnan(a[k])) continue;
                one.before++;
                if (std::isnan(b[k])) continue;
                one.known++;
                const float x = float(k % mw) / mw;
                if (x < 0.05f || x > 0.95f) continue;  // the picture's edges are held on purpose
                const float want = Wanted(a[k] / mw, p), change = want - a[k] / mw;
                one.got += double(b[k] / mw - a[k] / mw) * change;
                one.want += double(change) * change;
                one.errors.push_back(std::fabs(b[k] / mw - want) * 100);
            }
            if (one.errors.size() < 5000) continue;
            one.sharp = Sharpness(warped, ow, oh) / Sharpness(plain, ow, oh);
            one.seen = SeenSharpness(warped, ow, oh) / SeenSharpness(plain, ow, oh);
            const auto Off = [](const std::vector<float>& e) { return 100.0 * std::count_if(e.begin(), e.end(), [](float x) { return x > 0.15f; }) / e.size(); };
            printf("%d level %+d gain %.2f error %.3f / %.3f off %.1f %% matched %.2f sharp %.3f seen %.3f\n", n, args.levels[i],
                   one.want > 0 ? one.got / one.want : 0, Percentile(one.errors, .5f), Percentile(one.errors, .9f), Off(one.errors),
                   one.known / one.before, one.sharp, one.seen);
            // Near, middle and far as the eyes see them, the frame's own shift included, in cm on the screen; and metres away.
            std::vector<float> asFilmed, shown;
            for (size_t k = 0; k < a.size(); ++k) {
                if (std::isnan(a[k]) || std::isnan(b[k])) continue;
                asFilmed.push_back(a[k] / mw * args.screen * 100);
                shown.push_back((b[k] / mw - FrameShift(p)) * args.screen * 100);
            }
            printf("%d level %+d depth", n, args.levels[i]);
            for (auto* v : {&asFilmed, &shown}) {
                float at[3];
                int q = 0;
                for (float f : {.05f, .5f, .95f}) at[q++] = Percentile(*v, f);
                printf(" %s near %.2f middle %.2f far %.2f spread %.2f cm (%.2f / %.2f m away)", v == &asFilmed ? "filmed" : "| shown", at[0], at[1],
                       at[2], at[2] - at[0], args.distance * 6.3f / (6.3f - at[0]), args.distance * 6.3f / (6.3f - std::min(at[1], 6.2f)));
            }
            printf("\n");
            Sum& s = sums[i];
            s.got += one.got, s.want += one.want, s.sharp += one.sharp, s.seen += one.seen, s.known += one.known, s.before += one.before, s.n++;
            for (size_t k = 0; k < one.errors.size(); k += 5) s.errors.push_back(one.errors[k]);
        }
        const GLenum e = glGetError();
        if (e != GL_NO_ERROR) fprintf(stderr, "GL error 0x%x\n", e);
    }
    for (size_t i = 0; i < before.size() && args.steady; ++i) {
        const Before& b = before[i];
        printf("level %+d: changes x %.2f of the film's (%.2f grey levels), shift trembles by %.4f %%, %zu points\n", args.levels[i], b.by / b.of,
               b.of / b.points, b.tremble / b.points, b.points);
    }
    if (maps > 0) printf("ALL maps %d error %.3f off %.1f %%\n", maps, mapMedian / maps, mapOff / maps);
    for (size_t i = 0; i < sums.size(); ++i) {
        Sum& s = sums[i];
        if (s.n == 0) continue;
        const double off = 100.0 * std::count_if(s.errors.begin(), s.errors.end(), [](float x) { return x > 0.15f; }) / s.errors.size();
        printf("ALL level %+d pictures %d gain %.2f error %.3f / %.3f off %.1f %% matched %.2f sharp %.3f seen %.3f\n", args.levels[i], s.n, s.got / s.want,
               Percentile(s.errors, .5f), Percentile(s.errors, .9f), off, s.known / s.before, s.sharp / s.n, s.seen / s.n);
    }
    return 0;
}

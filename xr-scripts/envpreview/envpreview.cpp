// Renders one NuvioXR surroundings scene (the real C++ scene code, shaders and assets of the app) into a PNG on the Mac,
// with desktop OpenGL 4.1 offscreen: no headset, no browser. See build.sh and `envpreview --help`.
#include <CoreGraphics/CoreGraphics.h>
#include <ImageIO/ImageIO.h>
#include <OpenGL/OpenGL.h>
#include <OpenGL/gl3.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>

#include "camp_model.h"
#include "env_gl.h"
#include "env_preview_astc.h"
#include "env_scene.h"

#ifndef GL_PROGRAM_POINT_SIZE
#define GL_PROGRAM_POINT_SIZE 0x8642
#endif

namespace nuvioxr {
namespace env {

// One .astc file in memory (16-byte header plus the blocks) goes through ImageIO.
bool PreviewDecodeAstc(const uint8_t* blocks, size_t size, uint32_t block, uint32_t width, uint32_t height,
                       std::vector<uint8_t>& rgba) {
    std::vector<uint8_t> file(16 + size);
    const uint8_t header[16] = {0x13, 0xAB, 0xA1, 0x5C, static_cast<uint8_t>(block), static_cast<uint8_t>(block), 1,
                                static_cast<uint8_t>(width), static_cast<uint8_t>(width >> 8),
                                static_cast<uint8_t>(width >> 16), static_cast<uint8_t>(height),
                                static_cast<uint8_t>(height >> 8), static_cast<uint8_t>(height >> 16), 1, 0, 0};
    memcpy(file.data(), header, 16);
    memcpy(file.data() + 16, blocks, size);
    CFDataRef data = CFDataCreate(nullptr, file.data(), static_cast<CFIndex>(file.size()));
    CGImageSourceRef source = CGImageSourceCreateWithData(data, nullptr);
    CGImageRef image = source != nullptr ? CGImageSourceCreateImageAtIndex(source, 0, nullptr) : nullptr;
    bool ok = false;
    if (image != nullptr && CGImageGetBitsPerPixel(image) == 32 && CGImageGetBitsPerComponent(image) == 8) {
        const CGImageAlphaInfo alpha = CGImageGetAlphaInfo(image);
        const bool bgra = (CGImageGetBitmapInfo(image) & kCGBitmapByteOrderMask) == kCGBitmapByteOrder32Little;
        CFDataRef pixels = CGDataProviderCopyData(CGImageGetDataProvider(image));
        const uint8_t* p = CFDataGetBytePtr(pixels);
        const size_t row = CGImageGetBytesPerRow(image);
        rgba.resize(size_t{width} * height * 4);
        const bool premultiplied = alpha == kCGImageAlphaPremultipliedLast || alpha == kCGImageAlphaPremultipliedFirst;
        for (uint32_t y = 0; y < height; ++y) {
            for (uint32_t x = 0; x < width; ++x) {
                const uint8_t* s = p + y * row + x * 4;
                uint8_t* d = &rgba[(size_t{y} * width + x) * 4];
                d[0] = s[bgra ? 2 : 0];
                d[1] = s[1];
                d[2] = s[bgra ? 0 : 2];
                d[3] = alpha == kCGImageAlphaNoneSkipLast || alpha == kCGImageAlphaNoneSkipFirst ? 255 : s[3];
                if (premultiplied && d[3] > 0) {
                    for (int c = 0; c < 3; ++c) d[c] = static_cast<uint8_t>(std::min(255, d[c] * 255 / d[3]));
                }
            }
        }
        CFRelease(pixels);
        ok = true;
    }
    if (image != nullptr) CGImageRelease(image);
    if (source != nullptr) CFRelease(source);
    CFRelease(data);
    return ok;
}

}  // namespace env
}  // namespace nuvioxr

namespace {

using namespace nuvioxr::env;

class FolderAssets : public EnvAssets {
public:
    explicit FolderAssets(std::string folder) : folder_(std::move(folder)) {}
    bool Read(const char* path, std::vector<uint8_t>& out) override {
        std::ifstream file(folder_ + "/" + path, std::ios::binary);
        if (!file) return false;
        out.assign(std::istreambuf_iterator<char>(file), std::istreambuf_iterator<char>());
        return true;
    }

private:
    std::string folder_;
};

void Multiply(const float a[16], const float b[16], float out[16]) {
    for (int c = 0; c < 4; ++c) {
        for (int r = 0; r < 4; ++r) {
            float sum = 0;
            for (int k = 0; k < 4; ++k) sum += a[k * 4 + r] * b[c * 4 + k];
            out[c * 4 + r] = sum;
        }
    }
}

// yaw > 0 looks right, pitch > 0 looks up (degrees).
void ViewProjection(float yaw, float pitch, float hfov, float aspect, const float eye[3], float out[16]) {
    const float ry = yaw * float(M_PI) / 180, rp = pitch * float(M_PI) / 180;
    const float f[3] = {std::sin(ry) * std::cos(rp), std::sin(rp), -std::cos(ry) * std::cos(rp)};
    const float r[3] = {std::cos(ry), 0, std::sin(ry)};
    const float u[3] = {r[1] * f[2] - r[2] * f[1], r[2] * f[0] - r[0] * f[2], r[0] * f[1] - r[1] * f[0]};
    const float dot[3] = {-(r[0] * eye[0] + r[1] * eye[1] + r[2] * eye[2]),
                          -(u[0] * eye[0] + u[1] * eye[1] + u[2] * eye[2]),
                          f[0] * eye[0] + f[1] * eye[1] + f[2] * eye[2]};
    const float view[16] = {r[0], u[0], -f[0], 0, r[1], u[1], -f[1], 0, r[2], u[2], -f[2], 0, dot[0], dot[1], dot[2], 1};
    const float t = std::tan(hfov * float(M_PI) / 360), n = 0.05f, z = 500.0f;
    const float proj[16] = {1 / t, 0, 0, 0, 0, aspect / t, 0, 0, 0, 0, -(z + n) / (z - n), -1, 0, 0,
                            -2 * z * n / (z - n), 0};
    Multiply(proj, view, out);
}

bool LoadImage(const char* path, std::vector<uint8_t>& rgba, int& width, int& height) {
    CFURLRef url = CFURLCreateFromFileSystemRepresentation(nullptr, reinterpret_cast<const UInt8*>(path),
                                                           static_cast<CFIndex>(strlen(path)), false);
    CGImageSourceRef source = CGImageSourceCreateWithURL(url, nullptr);
    CFRelease(url);
    CGImageRef image = source != nullptr ? CGImageSourceCreateImageAtIndex(source, 0, nullptr) : nullptr;
    if (source != nullptr) CFRelease(source);
    if (image == nullptr) return false;
    width = static_cast<int>(CGImageGetWidth(image));
    height = static_cast<int>(CGImageGetHeight(image));
    rgba.assign(size_t(width) * height * 4, 0);
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGContextRef context = CGBitmapContextCreate(rgba.data(), width, height, 8, size_t(width) * 4, space,
                                                 uint32_t(kCGImageAlphaPremultipliedLast));
    CGContextDrawImage(context, CGRectMake(0, 0, width, height), image);
    CGContextRelease(context);
    CGColorSpaceRelease(space);
    CGImageRelease(image);
    return true;
}

bool WritePng(const char* path, const std::vector<uint8_t>& bottomUp, int width, int height) {
    std::vector<uint8_t> top(bottomUp.size());
    for (int y = 0; y < height; ++y) {
        memcpy(&top[size_t(y) * width * 4], &bottomUp[size_t(height - 1 - y) * width * 4], size_t(width) * 4);
    }
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGContextRef context = CGBitmapContextCreate(top.data(), width, height, 8, size_t(width) * 4, space,
                                                 uint32_t(kCGImageAlphaNoneSkipLast));
    CGImageRef image = CGBitmapContextCreateImage(context);
    CFURLRef url = CFURLCreateFromFileSystemRepresentation(nullptr, reinterpret_cast<const UInt8*>(path),
                                                           static_cast<CFIndex>(strlen(path)), false);
    CGImageDestinationRef destination = CGImageDestinationCreateWithURL(url, CFSTR("public.png"), 1, nullptr);
    bool ok = destination != nullptr;
    if (ok) {
        CGImageDestinationAddImage(destination, image, nullptr);
        ok = CGImageDestinationFinalize(destination);
        CFRelease(destination);
    }
    CFRelease(url);
    CGImageRelease(image);
    CGContextRelease(context);
    CGColorSpaceRelease(space);
    return ok;
}

// The film, drawn on top like the compositor does (no depth test), flat or curved.
const char* kFilmVert = R"(
layout(location = 0) in vec2 aUv;
uniform vec3 uCenter; uniform vec3 uSize; uniform vec2 uTilt;
out vec2 vUv;
void main() {
    vUv = aUv;
    vec2 p = (aUv - 0.5) * uSize.xy;
    vec3 local = uSize.z > 0.0 ? vec3(uSize.z * sin(p.x / uSize.z), p.y, uSize.z * (1.0 - cos(p.x / uSize.z))) : vec3(p, 0.0);
    vec3 world = uCenter + vec3(local.x, uTilt.x * local.y - uTilt.y * local.z, uTilt.y * local.y + uTilt.x * local.z);
    gl_Position = ENV_VIEW_PROJ * vec4(world, 1.0);
}
)";
const char* kFilmFrag = R"(
in vec2 vUv; out vec4 fragColor;
uniform sampler2D uImage; uniform vec4 uColor;
void main() { fragColor = uColor.a > 0.5 ? vec4(uColor.rgb, 1.0) : vec4(texture(uImage, vec2(vUv.x, 1.0 - vUv.y)).rgb, 1.0); }
)";

const char* kHelp =
        "envpreview --scene <name> --out shot.png [options]\n"
        "  --assets <dir>       folder with the scene folders (default app/src/xr/assets/env of this checkout)\n"
        "  --time <s>           scene time; the scene is stepped from 0 at 72 Hz (default 2)\n"
        "  --paused <0..1>      eased pause value; --pause-at <s> switches from 0 to 1 at that time instead (1.5 s ease)\n"
        "  --yaw/--pitch <deg>  view direction, right / up positive   --fov <deg> horizontal (default 95)\n"
        "  --eye x,y,z          head offset from the seat in metres\n"
        "  --size WxH           default 1440x1440   --msaa <n> default 4\n"
        "  --screen cx,cy,cz,w,h[,curveRadius[,tiltDeg]]  the film; default 0,0.35,-7,5.4,3.04\n"
        "  --film <image|none|r,g,b>  picture on the screen (default none = dark grey); its mean colour lights the scene\n"
        "  --light r,g,b        screenLight instead of the picture's mean (linear 0..1)\n"
        "  --flicker <file.csv> camp: turns the head in 48 steps of a fraction of a pixel and measures every star (scene time\n"
        "                       stands still); prints how much their light changes; --out is the first picture\n"
        "  --brighten <x>       multiplies the finished picture, to inspect dark scenes\n";

// How steady the camp's stars are while the head turns by fractions of a pixel. Light of a star = linear light of the
// pixels around it minus the sky's; peak = its brightest pixel. Change = (highest - lowest) / mean over the sequence.
struct StarTrack {
    int id;
    float dir[3];
    float offAxis = 0;          // degrees
    std::vector<float> light, peak;
};

std::vector<StarTrack> Stars() {
    std::vector<StarTrack> stars;
    const camp::Model model = camp::BuildModel();
    for (size_t i = 0; i < model.sprites.size(); ++i) {
        const camp::Sprite& s = model.sprites[i];
        if (s.kind != camp::kStar || s.corner[0] > 0 || s.corner[1] > 0) continue;
        stars.push_back({static_cast<int>(stars.size()), {s.pos[0] / 100, s.pos[1] / 100, s.pos[2] / 100}, 0, {}, {}});
    }
    return stars;
}

void MeasureStars(std::vector<StarTrack>& stars, const std::vector<uint8_t>& pixels, int width, int height, const float viewProj[16],
                  size_t step) {
    const auto light = [&](int x, int y) {
        const uint8_t* p = &pixels[(size_t(y) * width + x) * 4];
        const auto linear = [](uint8_t v) { return v <= 10 ? v / 255.0f / 12.92f : std::pow((v / 255.0f + 0.055f) / 1.055f, 2.4f); };
        return 0.2126f * linear(p[0]) + 0.7152f * linear(p[1]) + 0.0722f * linear(p[2]);
    };
    const int reach = std::max(4, width / 160);
    std::vector<float> at(stars.size() * 2, -1e6f);
    for (size_t i = 0; i < stars.size(); ++i) {
        const float* d = stars[i].dir;
        const float w = viewProj[3] * d[0] + viewProj[7] * d[1] + viewProj[11] * d[2];
        if (w < 0.3f) continue;
        at[i * 2] = ((viewProj[0] * d[0] + viewProj[4] * d[1] + viewProj[8] * d[2]) / w * 0.5f + 0.5f) * float(width);
        at[i * 2 + 1] = ((viewProj[1] * d[0] + viewProj[5] * d[1] + viewProj[9] * d[2]) / w * 0.5f + 0.5f) * float(height);
        if (step == 0) stars[i].offAxis = std::acos(std::min(1.0f, w)) * 180 / float(M_PI);
    }
    for (size_t i = 0; i < stars.size(); ++i) {
        const float x = at[i * 2], y = at[i * 2 + 1];
        const float edge = float(reach) + 3;
        bool alone = x > edge && y > edge && x < float(width) - edge && y < float(height) - edge;
        for (size_t k = 0; k < stars.size() && alone; ++k) {
            alone = k == i || std::hypot(at[k * 2] - x, at[k * 2 + 1] - y) > 2.2f * edge;
        }
        if (!alone) continue;
        const int cx = int(x), cy = int(y);
        std::vector<float> ring;
        float sum = 0, peak = 0;
        int count = 0;
        for (int dy = -reach - 2; dy <= reach + 2; ++dy) {
            for (int dx = -reach - 2; dx <= reach + 2; ++dx) {
                const float v = light(cx + dx, cy + dy);
                if (std::max(std::abs(dx), std::abs(dy)) > reach) {
                    ring.push_back(v);
                } else {
                    sum += v;
                    peak = std::max(peak, v);
                    ++count;
                }
            }
        }
        float sky = 0;
        for (float v : ring) sky += v / float(ring.size());
        const auto [dark, bright] = std::minmax_element(ring.begin(), ring.end());
        if (*bright - *dark > 0.25f * sky + 0.002f) continue;  // a tree, the screen or a neighbour is in the way
        stars[i].light.push_back(sum - sky * float(count));
        stars[i].peak.push_back(peak - sky);
    }
}

void ReportStars(const std::vector<StarTrack>& stars, size_t steps, const char* csv) {
    std::ofstream file(csv);
    file << "star,off_axis_deg,kind,values\n";
    struct Class { const char* name; float from, to; std::vector<float> light, peak; };
    Class classes[3] = {{"0-25 degrees off axis", 0, 25, {}, {}}, {"25-40", 25, 40, {}, {}}, {"over 40", 40, 90, {}, {}}};
    for (const StarTrack& s : stars) {
        if (s.light.size() != steps) continue;
        float change[2];
        const std::vector<float>* both[2] = {&s.light, &s.peak};
        float mean = 0;
        for (int k = 0; k < 2; ++k) {
            mean = 0;
            for (float v : *both[k]) mean += v / float(steps);
            const auto [lo, hi] = std::minmax_element(both[k]->begin(), both[k]->end());
            change[k] = (*hi - *lo) / std::max(mean, 1e-6f);
        }
        if (mean < 0.004f) continue;  // behind a tree or too faint against the sky's dither
        for (int k = 0; k < 2; ++k) {
            file << s.id << ',' << s.offAxis << ',' << (k == 0 ? "light" : "peak");
            for (float v : *both[k]) file << ',' << v;
            file << '\n';
        }
        for (Class& c : classes) {
            if (s.offAxis < c.from || s.offAxis >= c.to) continue;
            c.light.push_back(change[0]);
            c.peak.push_back(change[1]);
        }
    }
    for (Class& c : classes) {
        if (c.light.empty()) continue;
        std::sort(c.light.begin(), c.light.end());
        std::sort(c.peak.begin(), c.peak.end());
        const size_t n = c.light.size();
        printf("%-22s %3zu stars: light changes by %4.0f %% (median), %4.0f %% (worst tenth); brightest pixel by %4.0f %%, %4.0f %%\n", c.name, n,
               100 * c.light[n / 2], 100 * c.light[n * 9 / 10], 100 * c.peak[n / 2], 100 * c.peak[n * 9 / 10]);
    }
}

bool Floats(const char* text, float* out, int min, int max) {
    int n = 0;
    char* end = nullptr;
    while (n < max) {
        out[n++] = std::strtof(text, &end);
        if (end == text) return false;
        if (*end != ',') break;
        text = end + 1;
    }
    return n >= min;
}

}  // namespace

int main(int argc, char** argv) {
    std::string flicker, scene, out, assets = NUVIO_ENV_ASSETS, film = "none";
    double time = 2;
    float paused = 0, pauseAt = -1, yaw = 0, pitch = 0, fov = 95, brighten = 1;
    float eye[3] = {0, 0, 0}, light[3] = {0, 0, 0}, rect[7] = {0, 0.35f, -7, 5.4f, 3.04f, 0, 0};
    bool lightSet = false;
    int width = 1440, height = 1440, msaa = 4;
    for (int i = 1; i < argc; ++i) {
        const std::string key = argv[i];
        const char* value = i + 1 < argc ? argv[++i] : nullptr;
        bool ok = value != nullptr;
        if (!ok) {
        } else if (key == "--scene") scene = value;
        else if (key == "--out") out = value;
        else if (key == "--assets") assets = value;
        else if (key == "--film") film = value;
        else if (key == "--time") time = std::atof(value);
        else if (key == "--paused") paused = std::strtof(value, nullptr);
        else if (key == "--pause-at") pauseAt = std::strtof(value, nullptr);
        else if (key == "--yaw") yaw = std::strtof(value, nullptr);
        else if (key == "--pitch") pitch = std::strtof(value, nullptr);
        else if (key == "--fov") fov = std::strtof(value, nullptr);
        else if (key == "--brighten") brighten = std::strtof(value, nullptr);
        else if (key == "--flicker") flicker = value;
        else if (key == "--msaa") msaa = std::atoi(value);
        else if (key == "--eye") ok = Floats(value, eye, 3, 3);
        else if (key == "--light") ok = lightSet = Floats(value, light, 3, 3);
        else if (key == "--screen") ok = Floats(value, rect, 5, 7);
        else if (key == "--size") ok = std::sscanf(value, "%dx%d", &width, &height) == 2;
        else ok = false;
        if (!ok) {
            fputs(kHelp, stderr);
            return 2;
        }
    }
    if (scene.empty() || out.empty()) {
        fputs(kHelp, stderr);
        return 2;
    }
    // The test room is only in the debug build.
    if (assets == NUVIO_ENV_ASSETS && scene == "testroom") assets = NUVIO_ENV_DEBUG_ASSETS;

    const CGLPixelFormatAttribute attributes[] = {
            kCGLPFAOpenGLProfile, static_cast<CGLPixelFormatAttribute>(kCGLOGLPVersion_GL4_Core), kCGLPFAAccelerated,
            static_cast<CGLPixelFormatAttribute>(0)};
    CGLPixelFormatObj format = nullptr;
    GLint formats = 0;
    CGLContextObj context = nullptr;
    if (CGLChoosePixelFormat(attributes, &format, &formats) != kCGLNoError || format == nullptr ||
        CGLCreateContext(format, nullptr, &context) != kCGLNoError) {
        fprintf(stderr, "no OpenGL 4.1 context\n");
        return 1;
    }
    CGLSetCurrentContext(context);

    // Film picture and its mean colour.
    GLuint image = 0;
    float flat[4] = {0.02f, 0.02f, 0.02f, 1};
    if (float rgb[3]; film != "none" && Floats(film.c_str(), rgb, 3, 3) && film.find('/') == std::string::npos) {
        memcpy(flat, rgb, sizeof(rgb));
        if (!lightSet) memcpy(light, rgb, sizeof(rgb));
    } else if (film != "none") {
        std::vector<uint8_t> rgba;
        int w = 0, h = 0;
        if (!LoadImage(film.c_str(), rgba, w, h)) {
            fprintf(stderr, "cannot read %s\n", film.c_str());
            return 1;
        }
        double sum[3] = {};
        for (size_t p = 0; p < rgba.size(); p += 4) {
            for (int c = 0; c < 3; ++c) sum[c] += std::pow(rgba[p + c] / 255.0, 2.2);
        }
        if (!lightSet) {
            for (int c = 0; c < 3; ++c) light[c] = float(sum[c] / (double(w) * h));
        }
        image = CreateEnvTextureRgba8(w, h, rgba.data(), true, GL_CLAMP_TO_EDGE, true, nullptr);
        flat[3] = 0;
    }

    FolderAssets folder(assets + "/" + scene);
    std::unique_ptr<EnvScene> env = CreateEnvScene(scene);
    volatile bool cancelled = false;
    if (env == nullptr || !env->Load(folder, cancelled)) {
        fprintf(stderr, "scene %s failed to load from %s\n", scene.c_str(), assets.c_str());
        return 1;
    }
    if (!env->Prepare()) return 1;

    GLuint buffers[2], resolveTexture, framebuffers[2];
    glGenFramebuffers(2, framebuffers);
    glGenRenderbuffers(2, buffers);
    glBindRenderbuffer(GL_RENDERBUFFER, buffers[0]);
    glRenderbufferStorageMultisample(GL_RENDERBUFFER, msaa, GL_SRGB8_ALPHA8, width, height);
    glBindRenderbuffer(GL_RENDERBUFFER, buffers[1]);
    glRenderbufferStorageMultisample(GL_RENDERBUFFER, msaa, GL_DEPTH_COMPONENT24, width, height);
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffers[0]);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, buffers[0]);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, buffers[1]);
    glGenTextures(1, &resolveTexture);
    glBindTexture(GL_TEXTURE_2D, resolveTexture);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_SRGB8_ALPHA8, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffers[1]);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, resolveTexture, 0);

    EnvFrame frame;
    memcpy(frame.screenLight, light, sizeof(light));
    memcpy(frame.screen.center, rect, 3 * sizeof(float));
    frame.screen.width = rect[3];
    frame.screen.height = rect[4];
    frame.screen.curveRadius = rect[5];
    frame.screen.tiltDeg = rect[6];
    frame.screen.visible = true;
    const float dt = 1.0f / 72;
    const int steps = std::max(1, int(std::lround(time / dt)));
    for (int i = 1; i <= steps; ++i) {
        frame.timeS = i * double(dt);
        frame.dtS = dt;
        frame.paused = paused;
        if (pauseAt >= 0) {
            const float t = std::clamp(float((frame.timeS - pauseAt) / 1.5), 0.0f, 1.0f);
            frame.paused = t * t * (3 - 2 * t);
        }
        env->Update(frame);
    }

    if (!flicker.empty()) {
        constexpr size_t kSteps = 48;
        std::vector<StarTrack> stars = Stars();
        std::vector<uint8_t> shot(size_t(width) * height * 4);
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        for (size_t step = 0; step < kSteps; ++step) {
            // 0.11 and 0.07 of a middle pixel per step: about 1 degree per second at 72 pictures a second.
            const float pixel = std::tan(fov * float(M_PI) / 360) * 2 / float(width) * 180 / float(M_PI);
            EnvViews turned;
            turned.count = 1;
            ViewProjection(yaw + 0.11f * pixel * float(step), pitch + 0.07f * pixel * float(step), fov, float(width) / height, eye, turned.viewProj[0]);
            memcpy(turned.cullViewProj, turned.viewProj[0], sizeof(turned.cullViewProj));
            memcpy(turned.eyePos[0], eye, sizeof(eye));
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffers[0]);
            glEnable(GL_FRAMEBUFFER_SRGB);
            glViewport(0, 0, width, height);
            glClearColor(0, 0, 0, 1);
            glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
            glEnable(GL_DEPTH_TEST);
            glEnable(GL_CULL_FACE);
            env->Draw(turned);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffers[0]);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers[1]);
            glDisable(GL_FRAMEBUFFER_SRGB);
            glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffers[1]);
            glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, shot.data());
            MeasureStars(stars, shot, width, height, turned.viewProj[0], step);
        }
        ReportStars(stars, kSteps, flicker.c_str());
    }

    EnvViews views;
    views.count = 1;
    ViewProjection(yaw, pitch, fov, float(width) / height, eye, views.viewProj[0]);
    memcpy(views.viewProj[1], views.viewProj[0], sizeof(views.viewProj[0]));
    memcpy(views.cullViewProj, views.viewProj[0], sizeof(views.viewProj[0]));
    memcpy(views.eyePos[0], eye, sizeof(eye));
    memcpy(views.eyePos[1], eye, sizeof(eye));

    glBindFramebuffer(GL_FRAMEBUFFER, framebuffers[0]);
    glEnable(GL_FRAMEBUFFER_SRGB);
    glEnable(GL_PROGRAM_POINT_SIZE);
    glViewport(0, 0, width, height);
    glClearColor(0, 0, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
    glEnable(GL_DEPTH_TEST);
    glDepthFunc(GL_LESS);
    glEnable(GL_CULL_FACE);
    while (glGetError() != GL_NO_ERROR) {
    }
    env->Draw(views);
    GLenum error = glGetError();
    if (error != GL_NO_ERROR) fprintf(stderr, "GL error after Draw: 0x%x\n", error);

    // The film on top.
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_CULL_FACE);
    glDisable(GL_BLEND);
    EnvProgram program = BuildEnvProgram("film", kFilmVert, kFilmFrag);
    constexpr int kColumns = 32;
    float strip[(kColumns + 1) * 4];
    for (int i = 0; i <= kColumns; ++i) {
        const float u = float(i) / kColumns;
        const float column[4] = {u, 0, u, 1};
        memcpy(&strip[i * 4], column, sizeof(column));
    }
    GLuint vao = 0, vbo = CreateEnvBuffer(GL_ARRAY_BUFFER, strip, sizeof(strip), GL_STATIC_DRAW, nullptr);
    glGenVertexArrays(1, &vao);
    glBindVertexArray(vao);
    glBindBuffer(GL_ARRAY_BUFFER, vbo);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
    UseEnvProgram(program, views);
    const float tilt = rect[6] * float(M_PI) / 180;
    glUniform3fv(glGetUniformLocation(program.id, "uCenter"), 1, rect);
    glUniform3f(glGetUniformLocation(program.id, "uSize"), rect[3], rect[4], rect[5]);
    glUniform2f(glGetUniformLocation(program.id, "uTilt"), std::cos(tilt), std::sin(tilt));
    glUniform4fv(glGetUniformLocation(program.id, "uColor"), 1, flat);
    glActiveTexture(GL_TEXTURE0);
    const uint8_t white[4] = {255, 255, 255, 255};
    if (image == 0) image = CreateEnvTextureRgba8(1, 1, white, false, GL_CLAMP_TO_EDGE, false, nullptr);
    glBindTexture(GL_TEXTURE_2D, image);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, (kColumns + 1) * 2);

    glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffers[0]);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers[1]);
    glDisable(GL_FRAMEBUFFER_SRGB);
    glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffers[1]);
    std::vector<uint8_t> pixels(size_t(width) * height * 4);
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
    if (brighten != 1) {
        for (size_t p = 0; p < pixels.size(); ++p) {
            if (p % 4 != 3) pixels[p] = uint8_t(std::min(255.0f, pixels[p] * brighten));
        }
    }
    if (!WritePng(out.c_str(), pixels, width, height)) {
        fprintf(stderr, "cannot write %s\n", out.c_str());
        return 1;
    }
    printf("%s: %dx%d, %.1f MB GPU, %u triangles drawn\n", out.c_str(), width, height, env->GpuBytes() / 1048576.0,
           env->LastTriangles());
    env->Destroy();
    error = glGetError();
    if (error != GL_NO_ERROR) fprintf(stderr, "GL error at the end: 0x%x\n", error);
    return 0;
}

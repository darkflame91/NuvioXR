#include "env_gl.h"

#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>

#ifdef NUVIO_ENV_PREVIEW
#include "env_preview_astc.h"
#else
#include <android/log.h>
#endif

#ifndef GL_TEXTURE_MAX_ANISOTROPY_EXT
#define GL_TEXTURE_MAX_ANISOTROPY_EXT 0x84FE
#endif

namespace nuvioxr {
namespace env {

namespace {

bool gMultiview = false;

constexpr float kAnisotropy = 4.0f;

// ".ntex" (little endian), written by xr-scripts/env_convert.py; keep in sync with its write_ntex().
struct NtexHeader {
    char magic[4];     // "NTEX"
    uint32_t version;  // 1
    uint32_t format;   // 1 = RGBA8, 0x44 / 0x55 / 0x66 / 0x88 = ASTC with that block size
    uint32_t width;
    uint32_t height;
    uint32_t levels;   // data follows level by level, largest first, without padding
    uint32_t srgb;     // 1 = colour texture holding sRGB values
    uint32_t reserved;
};
static_assert(sizeof(NtexHeader) == 32, "ntex header");
constexpr uint32_t kFormatRgba8 = 1;

const char* VertexPrelude() {
#ifdef NUVIO_ENV_PREVIEW
    return "#version 410 core\n"
           "#define ENV_PREVIEW 1\n"
           "precision highp float;\n"
           "uniform mat4 uEnvViewProj[1];\n"
           "uniform vec3 uEnvEye[1];\n"
           "#define ENV_VIEW_PROJ uEnvViewProj[0]\n"
           "#define ENV_EYE uEnvEye[0]\n";
#else
    return gMultiview ? "#version 300 es\n"
                        "#extension GL_OVR_multiview2 : require\n"
                        "layout(num_views = 2) in;\n"
                        "precision highp float;\n"
                        "uniform mat4 uEnvViewProj[2];\n"
                        "uniform vec3 uEnvEye[2];\n"
                        "#define ENV_VIEW_PROJ uEnvViewProj[gl_ViewID_OVR]\n"
                        "#define ENV_EYE uEnvEye[gl_ViewID_OVR]\n"
                      : "#version 300 es\n"
                        "precision highp float;\n"
                        "uniform mat4 uEnvViewProj[1];\n"
                        "uniform vec3 uEnvEye[1];\n"
                        "#define ENV_VIEW_PROJ uEnvViewProj[0]\n"
                        "#define ENV_EYE uEnvEye[0]\n";
#endif
}

// EnvDither: noise of about one 8-bit sRGB step, against banding in dark gradients (interleaved gradient noise, Jimenez).
#define NUVIO_ENV_DITHER                                                                                     \
    "vec3 EnvDither(vec3 c) {\n"                                                                             \
    "    highp float n = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));\n"   \
    "    return c + (n - 0.5) * (0.0003 + 0.008 * sqrt(max(c, vec3(0.0))));\n"                               \
    "}\n"

const char* FragmentPrelude() {
#ifdef NUVIO_ENV_PREVIEW
    return "#version 410 core\n"
           "#define ENV_PREVIEW 1\n" NUVIO_ENV_DITHER;
#else
    return "#version 300 es\n"
           "precision mediump float;\n"
           "precision highp int;\n"
           "precision highp sampler2D;\n" NUVIO_ENV_DITHER;
#endif
}

GLuint CompileStage(const char* name, GLenum stage, const char* prelude, const char* defines, const char* source) {
    const GLuint shader = glCreateShader(stage);
    const char* parts[4] = {prelude, defines, "#line 1\n", source};
    glShaderSource(shader, 4, parts, nullptr);
    glCompileShader(shader);
    GLint ok = 0;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024] = {};
        glGetShaderInfoLog(shader, sizeof(log) - 1, nullptr, log);
        EnvLog("env: %s %s shader failed: %s", name, stage == GL_VERTEX_SHADER ? "vertex" : "fragment", log);
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

void SetSampling(GLenum wrap, bool mips) {
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, mips ? GL_LINEAR_MIPMAP_LINEAR : GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, static_cast<GLint>(wrap));
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, static_cast<GLint>(wrap));
    if (mips) {
        // Core on every Quest (GL_EXT_texture_filter_anisotropic); an unknown enum only raises a GL error elsewhere.
        glTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_MAX_ANISOTROPY_EXT, kAnisotropy);
        while (glGetError() != GL_NO_ERROR) {
        }
    }
}

#ifndef NUVIO_ENV_PREVIEW
// GL_KHR_texture_compression_astc_ldr internal formats.
GLenum AstcInternalFormat(uint32_t block, bool srgb) {
    switch (block) {
        case 0x44: return srgb ? 0x93D0 : 0x93B0;
        case 0x55: return srgb ? 0x93D2 : 0x93B2;
        case 0x66: return srgb ? 0x93D4 : 0x93B4;
        case 0x88: return srgb ? 0x93D7 : 0x93B7;
        default: return 0;
    }
}
#endif

}  // namespace

void EnvLog(const char* format, ...) {
    va_list args;
    va_start(args, format);
#ifdef NUVIO_ENV_PREVIEW
    vfprintf(stderr, format, args);
    fputc('\n', stderr);
#else
    __android_log_vprint(ANDROID_LOG_INFO, "NuvioXR", format, args);
#endif
    va_end(args);
}

void SetEnvMultiview(bool multiview) { gMultiview = multiview; }

EnvProgram BuildEnvProgram(const char* name, const char* vertexSource, const char* fragmentSource,
                           const char* defines) {
    EnvProgram program;
    const GLuint vertex = CompileStage(name, GL_VERTEX_SHADER, VertexPrelude(), defines, vertexSource);
    const GLuint fragment = CompileStage(name, GL_FRAGMENT_SHADER, FragmentPrelude(), defines, fragmentSource);
    if (vertex == 0 || fragment == 0) {
        if (vertex != 0) glDeleteShader(vertex);
        if (fragment != 0) glDeleteShader(fragment);
        return program;
    }
    const GLuint id = glCreateProgram();
    glAttachShader(id, vertex);
    glAttachShader(id, fragment);
    glLinkProgram(id);
    glDeleteShader(vertex);
    glDeleteShader(fragment);
    GLint ok = 0;
    glGetProgramiv(id, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[1024] = {};
        glGetProgramInfoLog(id, sizeof(log) - 1, nullptr, log);
        EnvLog("env: %s link failed: %s", name, log);
        glDeleteProgram(id);
        return program;
    }
    program.id = id;
    program.uViewProj = glGetUniformLocation(id, "uEnvViewProj");
    program.uEye = glGetUniformLocation(id, "uEnvEye");
    return program;
}

EnvProgram BuildEnvProgram(EnvAssets& assets, const char* vertexPath, const char* fragmentPath, const char* defines) {
    std::vector<uint8_t> vertex, fragment;
    if (!assets.Read(vertexPath, vertex) || !assets.Read(fragmentPath, fragment)) {
        EnvLog("env: shader file missing: %s / %s", vertexPath, fragmentPath);
        return {};
    }
    vertex.push_back(0);
    fragment.push_back(0);
    return BuildEnvProgram(vertexPath, reinterpret_cast<const char*>(vertex.data()),
                           reinterpret_cast<const char*>(fragment.data()), defines);
}

void UseEnvProgram(const EnvProgram& program, const EnvViews& views) {
    glUseProgram(program.id);
    if (program.uViewProj >= 0) glUniformMatrix4fv(program.uViewProj, views.count, GL_FALSE, views.viewProj[0]);
    if (program.uEye >= 0) glUniform3fv(program.uEye, views.count, views.eyePos[0]);
}

void DeleteEnvProgram(EnvProgram& program) {
    if (program.id != 0) glDeleteProgram(program.id);
    program = {};
}

GLuint CreateEnvBuffer(GLenum target, const void* data, size_t size, GLenum usage, size_t* bytes) {
    GLuint buffer = 0;
    glGenBuffers(1, &buffer);
    // Element buffer bindings belong to the bound vertex array; load code has none bound, so this is safe on ES. The
    // core profile needs a vertex array for GL_ELEMENT_ARRAY_BUFFER, so upload everything through GL_ARRAY_BUFFER
    // (a buffer object has no fixed type).
    (void)target;
    glBindBuffer(GL_ARRAY_BUFFER, buffer);
    glBufferData(GL_ARRAY_BUFFER, static_cast<GLsizeiptr>(size), data, usage);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    if (bytes != nullptr) *bytes += size;
    return buffer;
}

GLuint LoadEnvTexture(EnvAssets& assets, const char* path, GLenum wrap, size_t* bytes) {
    std::vector<uint8_t> file;
    NtexHeader header{};
    if (!assets.Read(path, file) || file.size() < sizeof(header)) {
        EnvLog("env: texture missing: %s", path);
        return 0;
    }
    memcpy(&header, file.data(), sizeof(header));
    if (memcmp(header.magic, "NTEX", 4) != 0 || header.version != 1 || header.width == 0 || header.height == 0 ||
        header.width > 8192 || header.height > 8192 || header.levels == 0 || header.levels > 14) {
        EnvLog("env: bad texture header: %s", path);
        return 0;
    }
    const uint32_t block = header.format == kFormatRgba8 ? 0 : header.format & 0xF;
    if (block != 0 && header.format != (block << 4 | block)) {
        EnvLog("env: unknown texture format 0x%x: %s", header.format, path);
        return 0;
    }
    GLuint texture = 0;
    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_2D, texture);
    size_t offset = sizeof(header), total = 0;
    bool ok = true;
    for (uint32_t level = 0; level < header.levels && ok; ++level) {
        const uint32_t w = header.width >> level > 0 ? header.width >> level : 1;
        const uint32_t h = header.height >> level > 0 ? header.height >> level : 1;
        const size_t size = block == 0 ? size_t{w} * h * 4
                                       : size_t{(w + block - 1) / block} * ((h + block - 1) / block) * 16;
        if (offset + size > file.size()) {
            ok = false;
            break;
        }
        const uint8_t* data = file.data() + offset;
        if (block == 0) {
            glTexImage2D(GL_TEXTURE_2D, static_cast<GLint>(level), header.srgb ? GL_SRGB8_ALPHA8 : GL_RGBA8,
                         static_cast<GLsizei>(w), static_cast<GLsizei>(h), 0, GL_RGBA, GL_UNSIGNED_BYTE, data);
        } else {
#ifdef NUVIO_ENV_PREVIEW
            std::vector<uint8_t> rgba;
            ok = PreviewDecodeAstc(data, size, block, w, h, rgba);
            if (ok) {
                glTexImage2D(GL_TEXTURE_2D, static_cast<GLint>(level), header.srgb ? GL_SRGB8_ALPHA8 : GL_RGBA8,
                             static_cast<GLsizei>(w), static_cast<GLsizei>(h), 0, GL_RGBA, GL_UNSIGNED_BYTE,
                             rgba.data());
            }
#else
            glCompressedTexImage2D(GL_TEXTURE_2D, static_cast<GLint>(level),
                                   AstcInternalFormat(header.format, header.srgb != 0), static_cast<GLsizei>(w),
                                   static_cast<GLsizei>(h), 0, static_cast<GLsizei>(size), data);
#endif
        }
        offset += size;
        total += size;
    }
    if (ok) {
        const GLenum error = glGetError();
        ok = error == GL_NO_ERROR;
        if (!ok) EnvLog("env: texture upload failed: %s, GL 0x%x", path, error);
    } else {
        EnvLog("env: texture data cut short or unreadable: %s", path);
    }
    if (!ok) {
        glBindTexture(GL_TEXTURE_2D, 0);
        glDeleteTextures(1, &texture);
        return 0;
    }
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, static_cast<GLint>(header.levels) - 1);
    SetSampling(wrap, header.levels > 1);
    glBindTexture(GL_TEXTURE_2D, 0);
    if (bytes != nullptr) *bytes += total;
    return texture;
}

GLuint CreateEnvTextureRgba8(int width, int height, const uint8_t* rgba, bool srgb, GLenum wrap, bool mips,
                             size_t* bytes) {
    GLuint texture = 0;
    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_2D, texture);
    glTexImage2D(GL_TEXTURE_2D, 0, srgb ? GL_SRGB8_ALPHA8 : GL_RGBA8, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE,
                 rgba);
    if (mips) glGenerateMipmap(GL_TEXTURE_2D);
    SetSampling(wrap, mips);
    glBindTexture(GL_TEXTURE_2D, 0);
    if (bytes != nullptr) *bytes += static_cast<size_t>(width) * height * 4 * (mips ? 4 : 3) / 3;
    return texture;
}

bool SphereInFrustum(const float m[16], const float center[3], float radius) {
    // Gribb-Hartmann planes: row 3 +- row i.
    for (int plane = 0; plane < 6; ++plane) {
        const int row = plane / 2;
        const float sign = plane % 2 == 0 ? 1.0f : -1.0f;
        const float a = m[3] + sign * m[row];
        const float b = m[7] + sign * m[4 + row];
        const float c = m[11] + sign * m[8 + row];
        const float d = m[15] + sign * m[12 + row];
        const float length = std::sqrt(a * a + b * b + c * c);
        if (length <= 0) continue;
        if (a * center[0] + b * center[1] + c * center[2] + d < -radius * length) return false;
    }
    return true;
}

}  // namespace env
}  // namespace nuvioxr

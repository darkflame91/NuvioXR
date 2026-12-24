// P7.1 GL helpers shared by the scenes and the Mac preview (see env_scene.h).
//
// Shaders are GLSL ES 3.00 files WITHOUT a #version line: BuildEnvProgram adds the version and a small prelude, so the same file
// runs with multiview (headset), with one view (fallback) and on desktop GL 4.1 (preview). The prelude gives:
//   vertex shader:   ENV_VIEW_PROJ (mat4) and ENV_EYE (vec3, scene space) for the current view. Use them only there and
//                    pass what the fragment shader needs as a varying.
//   fragment shader: vec3 EnvDither(vec3 linear) against banding in dark gradients (call it last); declare
//                    `out vec4 fragColor;` yourself, write linear colour.
//   both:            `precision highp float;` is set in the vertex shader, `precision mediump float;` plus
//                    `precision highp int;` and highp sampler2D in the fragment shader. ENV_PREVIEW is defined on the Mac.
// Stay inside plain ES 3.00: no extensions, no ES 3.1. Avoid texture2D(), use texture().
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

#ifdef NUVIO_ENV_PREVIEW
#include <OpenGL/gl3.h>
#else
#include <GLES3/gl3.h>
#endif

#include "env_scene.h"

namespace nuvioxr {
namespace env {

// One log line ("NuvioXR" tag on Android, stderr in the preview).
void EnvLog(const char* format, ...) __attribute__((format(printf, 1, 2)));

struct EnvProgram {
    GLuint id = 0;
    GLint uViewProj = -1;  // prelude uniforms, set by UseEnvProgram
    GLint uEye = -1;
    explicit operator bool() const { return id != 0; }
};

// Compiles for the current target (multiview or not, chosen by the framework with SetEnvMultiview). `defines` is inserted after the
// prelude ("#define FOO 1\n"). Attribute locations: use layout(location = n) in the shader. id 0 on failure (logged).
// Any context that shares with the render context.
EnvProgram BuildEnvProgram(const char* name, const char* vertexSource, const char* fragmentSource,
                           const char* defines = "");
// Reads both files from the assets and builds.
EnvProgram BuildEnvProgram(EnvAssets& assets, const char* vertexPath, const char* fragmentPath,
                           const char* defines = "");
// glUseProgram plus the view matrices and eye positions.
void UseEnvProgram(const EnvProgram& program, const EnvViews& views);
void DeleteEnvProgram(EnvProgram& program);
void SetEnvMultiview(bool multiview);  // framework only, before any program is built

// Immutable buffer (GL_ARRAY_BUFFER or GL_ELEMENT_ARRAY_BUFFER); adds its size to *bytes.
GLuint CreateEnvBuffer(GLenum target, const void* data, size_t size, GLenum usage, size_t* bytes);

// Texture files made by xr-scripts/env_convert.py: ".ntex" (header, then all mip levels; ASTC on the headset, RGBA8 as a fallback and
// for the preview). Sets trilinear filtering, 4x anisotropy where available and the wrap mode. 0 on failure (logged).
GLuint LoadEnvTexture(EnvAssets& assets, const char* path, GLenum wrap, size_t* bytes);
// Plain texture from memory with generated mips. srgb: 8-bit colour texture that holds sRGB values.
GLuint CreateEnvTextureRgba8(int width, int height, const uint8_t* rgba, bool srgb, GLenum wrap, bool mips,
                             size_t* bytes);

// True when a sphere is at least partly inside the frustum of viewProj (column-major).
bool SphereInFrustum(const float viewProj[16], const float center[3], float radius);

}  // namespace env
}  // namespace nuvioxr

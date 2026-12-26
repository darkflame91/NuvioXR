// Force-included by build.sh: the Mac has no SurfaceTexture. Video textures are plain 2D ones there, so the shaders and the
// binding calls of the headset are switched over; everything else runs as it is.
#pragma once
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <string>
#undef GL_TEXTURE_EXTERNAL_OES
#define GL_TEXTURE_EXTERNAL_OES GL_TEXTURE_2D
inline bool ditherOff = false;  // sharppreview --no-noise
inline void ShaderSource2d(GLuint shader, GLsizei, const char* const* text, const GLint*) {
    std::string s = *text;
    for (const char* from : {"#extension GL_OES_EGL_image_external_essl3 : require\n", "samplerExternalOES"}) {
        const std::string f = from, to = f[0] == '#' ? "" : "sampler2D";
        for (size_t at; (at = s.find(f)) != std::string::npos;) s.replace(at, f.size(), to);
    }
    const size_t noise = s.find("* noise * slope");
    if (ditherOff && noise != std::string::npos) s.replace(noise, 15, "* 0.0 * slope");
    const char* p = s.c_str();
    glShaderSource(shader, 1, &p, nullptr);
}
#define glShaderSource ShaderSource2d

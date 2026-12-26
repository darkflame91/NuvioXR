#include "glow_renderer.h"

#include <android/log.h>

#include "resource_counters.h"

namespace nuvioxr {

namespace {

constexpr const char* kVertex = R"(#version 300 es
out highp vec2 vUv;
void main() {
    vUv = vec2(gl_VertexID == 1 ? 2.0 : 0.0, gl_VertexID == 2 ? 2.0 : 0.0);
    gl_Position = vec4(vUv * 2.0 - 1.0, 0.0, 1.0);
}
)";

// Mean of one cell of the film. Its smallest level has about 160 x 90 texels, so 3 x 2 linear samples cover a cell; an image
// without mip levels (PQ3) takes 12 x 6. The sRGB image is decoded by the sampler, so the mean is one of light.
constexpr const char* kCaptureFragment = R"(#version 300 es
precision highp float;
uniform sampler2D uFilm;
uniform vec4 uUv;
uniform float uLevel;
in vec2 vUv;
out vec4 oColor;
void main() {
    vec2 grid = vec2(32.0, 36.0);  // kGlowGridW, kGlowGridH
    vec2 cell = floor(vUv * grid);
    vec3 sum = vec3(0.0);
    ivec2 n = uLevel < 0.5 ? ivec2(12, 6) : ivec2(3, 2);
    for (int y = 0; y < n.y; ++y) {
        for (int x = 0; x < n.x; ++x) {
            vec2 at = (cell + (vec2(float(x), float(y)) + 0.5) / vec2(n)) / grid;
            sum += textureLod(uFilm, uUv.xy + at * uUv.zw, uLevel).rgb;
        }
    }
    oColor = vec4(sum / float(n.x * n.y), 1.0);
}
)";

// Enlarges the field with a cubic B-spline (four linear samples), which has no visible cells or diamonds, and ends it before the
// layer's edge. The result is rounded to the image's 8-bit sRGB codes here, with a fixed noise pattern of one code: the steps of a
// slow gradient dissolve, and black stays black. Alpha 0 with premultiplied blending = light added to what is behind.
constexpr const char* kDrawFragment = R"(#version 300 es
precision highp float;
uniform sampler2D uField;
uniform vec4 uPicture;  // half size of the picture and of the layer, in margins
uniform float uLevel;
uniform int uLinearOut;
in vec2 vUv;
out vec4 oColor;
vec3 fieldAt(vec2 uv) {
    vec2 size = vec2(48.0, 30.0);  // kGlowFieldW, kGlowFieldH
    vec2 p = uv * size - 0.5;
    vec2 f = fract(p);
    vec2 base = floor(p) + 0.5;
    vec2 g = 1.0 - f;
    vec2 w0 = g * g * g / 6.0;
    vec2 w1 = (4.0 - 6.0 * f * f + 3.0 * f * f * f) / 6.0;
    vec2 w3 = f * f * f / 6.0;
    vec2 w2 = 1.0 - w0 - w1 - w3;
    vec2 s0 = w0 + w1;
    vec2 s1 = w2 + w3;
    vec2 t0 = (base - 1.0 + w1 / s0) / size;
    vec2 t1 = (base + 1.0 + w3 / s1) / size;
    return (texture(uField, t0).rgb * s0.x + texture(uField, vec2(t1.x, t0.y)).rgb * s1.x) * s0.y +
           (texture(uField, vec2(t0.x, t1.y)).rgb * s0.x + texture(uField, t1).rgb * s1.x) * s1.y;
}
vec3 encode(vec3 c) {
    return mix(c * 12.92, 1.055 * pow(max(c, vec3(1e-6)), vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
}
vec3 decode(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
void main() {
    vec2 at = (vUv * 2.0 - 1.0) * uPicture.zw;
    float away = length(max(abs(at) - uPicture.xy, 0.0));
    vec3 light = fieldAt(vUv) * (uLevel * (1.0 - smoothstep(0.0, 0.98, away)));
    vec3 noise = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)) + vec3(0.0, 0.33, 0.67)));
    vec3 code = floor(min(encode(light), 1.0) * 255.0 + noise * 0.999) / 255.0;
    oColor = vec4(uLinearOut == 1 ? decode(code) : code, 0.0);
}
)";

GLuint Compile(GLenum type, const char* source) {
    const GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint ok = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (ok == GL_TRUE) return shader;
    char log[512] = {};
    glGetShaderInfoLog(shader, sizeof(log) - 1, nullptr, log);
    __android_log_print(ANDROID_LOG_ERROR, "NuvioXR", "glow shader: %s", log);
    glDeleteShader(shader);
    return 0;
}

GLuint Link(const char* fragment) {
    const GLuint vs = Compile(GL_VERTEX_SHADER, kVertex);
    const GLuint fs = Compile(GL_FRAGMENT_SHADER, fragment);
    GLuint program = 0;
    if (vs != 0 && fs != 0) {
        program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glLinkProgram(program);
        GLint ok = GL_FALSE;
        glGetProgramiv(program, GL_LINK_STATUS, &ok);
        if (ok != GL_TRUE) {
            glDeleteProgram(program);
            program = 0;
        } else {
            Resources().glPrograms++;
        }
    }
    if (vs != 0) glDeleteShader(vs);
    if (fs != 0) glDeleteShader(fs);
    return program;
}

GLuint Texture(GLenum format, int width, int height) {
    GLuint texture = 0;
    glGenTextures(1, &texture);
    Resources().glTextures++;
    glBindTexture(GL_TEXTURE_2D, texture);
    glTexStorage2D(GL_TEXTURE_2D, 1, format, width, height);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindTexture(GL_TEXTURE_2D, 0);
    return texture;
}

}  // namespace

bool GlowRenderer::Init(bool linearOutput) {
    Destroy();
    linearOutput_ = linearOutput;
    captureProgram_ = Link(kCaptureFragment);
    drawProgram_ = Link(kDrawFragment);
    if (captureProgram_ == 0 || drawProgram_ == 0) {
        Destroy();
        return false;
    }
    captureUv_ = glGetUniformLocation(captureProgram_, "uUv");
    captureLevel_ = glGetUniformLocation(captureProgram_, "uLevel");
    drawPicture_ = glGetUniformLocation(drawProgram_, "uPicture");
    drawLevel_ = glGetUniformLocation(drawProgram_, "uLevel");
    drawLinear_ = glGetUniformLocation(drawProgram_, "uLinearOut");
    small_ = Texture(linearOutput ? GL_SRGB8_ALPHA8 : GL_RGBA8, kGlowGridW, kGlowGridH);
    field_ = Texture(GL_RGBA16F, kGlowFieldW, kGlowFieldH);
    glGenBuffers(1, &readback_);
    Resources().glBuffers++;
    glBindBuffer(GL_PIXEL_PACK_BUFFER, readback_);
    glBufferData(GL_PIXEL_PACK_BUFFER, kGlowGridW * kGlowGridH * 4, nullptr, GL_STREAM_READ);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    glGenFramebuffers(1, &framebuffer_);
    Resources().glFramebuffers++;
    return true;
}

void GlowRenderer::Destroy() {
    if (fence_ != nullptr) glDeleteSync(fence_);
    fence_ = nullptr;
    for (GLuint* program : {&captureProgram_, &drawProgram_}) {
        if (*program == 0) continue;
        glDeleteProgram(*program);
        Resources().glPrograms--;
        *program = 0;
    }
    for (GLuint* texture : {&small_, &field_}) {
        if (*texture == 0) continue;
        glDeleteTextures(1, texture);
        Resources().glTextures--;
        *texture = 0;
    }
    if (readback_ != 0) {
        glDeleteBuffers(1, &readback_);
        Resources().glBuffers--;
    }
    readback_ = 0;
    if (framebuffer_ != 0) {
        glDeleteFramebuffers(1, &framebuffer_);
        Resources().glFramebuffers--;
    }
    framebuffer_ = 0;
}

void GlowRenderer::Capture(GLuint filmImage, float level, const float uv[4]) {
    if (!ready() || fence_ != nullptr) return;
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffer_);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, small_, 0);
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    glViewport(0, 0, kGlowGridW, kGlowGridH);
    glClearColor(0.0f, 0.0f, 0.0f, 0.0f);  // spares a tiler loading the old image
    glClear(GL_COLOR_BUFFER_BIT);
    glUseProgram(captureProgram_);
    glUniform4fv(captureUv_, 1, uv);
    glUniform1f(captureLevel_, level);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, filmImage);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    glBindTexture(GL_TEXTURE_2D, 0);
    glUseProgram(0);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, readback_);
    glPixelStorei(GL_PACK_ALIGNMENT, 4);
    glReadPixels(0, 0, kGlowGridW, kGlowGridH, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);  // into the buffer, later
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    fence_ = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
}

bool GlowRenderer::Poll(uint8_t* rgba) {
    if (fence_ == nullptr) return false;
    const GLenum status = glClientWaitSync(fence_, 0, 0);
    if (status == GL_TIMEOUT_EXPIRED) return false;
    glDeleteSync(fence_);
    fence_ = nullptr;
    if (status == GL_WAIT_FAILED) return false;
    glBindBuffer(GL_PIXEL_PACK_BUFFER, readback_);
    constexpr GLsizeiptr bytes = kGlowGridW * kGlowGridH * 4;
    const void* mapped = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, bytes, GL_MAP_READ_BIT);
    if (mapped != nullptr) {
        std::memcpy(rgba, mapped, bytes);
        glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
    }
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    return mapped != nullptr;
}

void GlowRenderer::SetField(const float* rgba) {
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, field_);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, kGlowFieldW, kGlowFieldH, GL_RGBA, GL_FLOAT, rgba);
    glBindTexture(GL_TEXTURE_2D, 0);
}

void GlowRenderer::Draw(GLuint image, int32_t width, int32_t height, const GlowPlacement& p, float level) {
    if (!ready() || !(p.marginY > 0.0f)) return;
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffer_);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, image, 0);
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    glViewport(0, 0, width, height);
    glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    glUseProgram(drawProgram_);
    // In units of the margin; a side margin cut short by a wide curved screen ends its light sooner.
    const float mx = std::max(p.marginX, 1e-3f), my = p.marginY;
    glUniform4f(drawPicture_, 0.5f * p.pictureW / mx, 0.5f * p.pictureH / my, 0.5f * p.totalW() / mx,
                0.5f * p.totalH() / my);
    glUniform1f(drawLevel_, level);
    glUniform1i(drawLinear_, linearOutput_ ? 1 : 0);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, field_);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    glBindTexture(GL_TEXTURE_2D, 0);
    glUseProgram(0);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}

}  // namespace nuvioxr

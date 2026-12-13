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
out vec2 vUv;
out vec2 vLocal;
void main() {
    gl_Position = uMvp * vec4(aPos, 0.0, 1.0);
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
uniform vec4 uSrcRect;
out vec2 vUv;
out vec2 vLocal;
void main() {
    gl_Position = uMvp[gl_ViewID_OVR] * vec4(aPos, 0.0, 1.0);
    vec2 uv = uSrcRect.xy + aUv * uSrcRect.zw;
    vUv = (uTexTransform * vec4(uv, 0.0, 1.0)).xy;
    vLocal = aUv;
}
)";

// sRGB EOTF (exact piecewise). Video from MediaCodec arrives BT.709-ish encoded; treating it as sRGB is close enough
// for the probes. P2.2 replaces this with proper transfer handling and tone mapping.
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

constexpr const char* kExternalFragment = "#version 300 es\n"
                                          "#extension GL_OES_EGL_image_external_essl3 : require\n"
                                          "precision mediump float;\n"
                                          "in vec2 vUv;\nin vec2 vLocal;\n"
                                          "uniform samplerExternalOES uTex;\n"
                                          "uniform int uLinearOut;\n"
                                          "uniform vec4 uColor;\n"
                                          "out vec4 oColor;\n" NUVIO_TO_LINEAR R"(
void main() {
    vec4 s = texture(uTex, vUv);
    // P2.2: transfer handling / PQ-HLG tone mapping goes here (in the compositor-layer path this runs once per new
    // video frame in the copy pass, not per eye per display frame).
    vec3 c = s.rgb * uColor.rgb;
    oColor = vec4(uLinearOut == 1 ? toLinear(c) : c, uColor.a);
}
)";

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

bool QuadRenderer::Build(Program& p, const char* fragmentSource) {
    std::string fragment(fragmentSource);
    if (highPrecision_) {
        const size_t at = fragment.find(kMediump);
        if (at != std::string::npos) fragment.replace(at, std::char_traits<char>::length(kMediump), kHighp);
    }
    GLuint vs = Compile(GL_VERTEX_SHADER, multiview_ ? kVertexShaderMultiview : kVertexShader);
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
    return true;
}

bool QuadRenderer::Init(bool linearOutput, bool highPrecision, bool multiview) {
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
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    const bool ok = Build(checker_, kCheckerFragment) && Build(external_, kExternalFragment) &&
                    Build(solid_, kSolidFragment);
    if (!ok) XR_LOGE("quad renderer init failed (multiview %d)", multiview);
    return ok;
}

void QuadRenderer::Destroy() {
    for (Program* p : {&checker_, &external_, &solid_}) {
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
}

void QuadRenderer::Draw(const Mat4& viewProjection, const QuadDesc& quad, const ExternalTexture* externalTexture) {
    if (multiview_) return;  // a multiview program needs a multiview framebuffer (DrawMultiview)
    const Mat4 mvp = viewProjection * ModelMatrix(quad.pose, quad.width, quad.height, 1.0f);
    DrawWith(mvp.m, 1, quad, externalTexture, kFullRect, true);
}

void QuadRenderer::DrawMultiview(const Mat4 viewProjection[2], const QuadDesc& quad,
                                 const ExternalTexture* externalTexture) {
    if (!multiview_) return;
    const Mat4 model = ModelMatrix(quad.pose, quad.width, quad.height, 1.0f);
    const Mat4 left = viewProjection[0] * model;
    const Mat4 right = viewProjection[1] * model;
    float mvps[32];
    std::copy(left.m, left.m + 16, mvps);
    std::copy(right.m, right.m + 16, mvps + 16);
    DrawWith(mvps, 2, quad, externalTexture, kFullRect, true);
}

void QuadRenderer::DrawFullscreen(const QuadDesc& quad, const ExternalTexture* externalTexture,
                                  const float srcUvRect[4]) {
    // The unit quad spans [-0.5, 0.5]; scale by 2 to cover clip space [-1, 1] (uv (0, 0) = bottom-left = GL origin
    // of the swapchain image, which OpenXR shows at the bottom of the quad layer).
    Mat4 mvp = Mat4::Identity();
    mvp.m[0] = 2.0f;
    mvp.m[5] = 2.0f;
    // No blending: the layer keeps straight (unpremultiplied) colour and alpha; the compositor blends.
    if (multiview_) return;  // copy passes use the per-eye (single view) programs
    DrawWith(mvp.m, 1, quad, externalTexture, srcUvRect != nullptr ? srcUvRect : kFullRect, false);
}

void QuadRenderer::DrawWith(const float* mvp, int mvpCount, const QuadDesc& quad,
                            const ExternalTexture* externalTexture, const float srcUvRect[4], bool blendAllowed) {
    const Program* p = &solid_;
    float color[4] = {quad.color[0], quad.color[1], quad.color[2], quad.color[3]};
    const float* texTransform = kIdentity;
    switch (quad.content) {
        case QuadContent::kChecker:
            p = &checker_;
            break;
        case QuadContent::kExternalTexture:
            if (externalTexture != nullptr && externalTexture->hasFrame) {
                p = &external_;
                texTransform = externalTexture->transform;
            } else {
                p = &solid_;  // no frame yet
                color[0] = color[1] = color[2] = 0.08f;
                color[3] = 1.0f;
            }
            break;
        case QuadContent::kSolid:
            break;
    }
    if (p->program == 0) return;
    const bool blend = blendAllowed && color[3] < 1.0f;
    if (blend) {
        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    }
    glUseProgram(p->program);
    glUniformMatrix4fv(p->mvp, mvpCount, GL_FALSE, mvp);
    if (p->texTransform >= 0) glUniformMatrix4fv(p->texTransform, 1, GL_FALSE, texTransform);
    if (p->srcRect >= 0) glUniform4fv(p->srcRect, 1, srcUvRect);
    if (p->color >= 0) glUniform4fv(p->color, 1, color);
    if (p->linearOut >= 0) glUniform1i(p->linearOut, linearOutput_ ? 1 : 0);
    if (p == &external_) {
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, externalTexture->name);
        glUniform1i(p->sampler, 0);
    }
    glBindVertexArray(vao_);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glBindVertexArray(0);
    if (p == &external_) glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    if (blend) glDisable(GL_BLEND);
}

}  // namespace nuvioxr

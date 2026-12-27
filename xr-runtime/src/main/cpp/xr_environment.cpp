#include "xr_environment.h"

#include <sys/prctl.h>
#include <sys/resource.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>

#include "resource_counters.h"
#include "xr_math.h"

namespace nuvioxr {

namespace {

constexpr float kNearZ = 0.1f;
constexpr float kFarZ = 500.0f;
constexpr float kFadeInS = 0.8f;
constexpr float kFadeOutS = 0.3f;
// The film's mean colour follows cuts softly.
constexpr float kLightTauS = 0.12f;
// The mask stays inside the film's edge: the runtime warps this layer and places the film separately.
constexpr float kMaskInset = 0.03f;
constexpr int kMaskColumns = 24;

// Full-screen triangle, black, alpha = 1 - fade.
const char* kFadeVertex = R"(
void main() {
    vec2 p = vec2(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0);
    gl_Position = vec4(p, 0.0, 1.0);
}
)";
const char* kFadeFragment = R"(
uniform float uAlpha;
out vec4 fragColor;
void main() { fragColor = vec4(0.0, 0.0, 0.0, uAlpha); }
)";

// The film's rectangle (flat or a section of an upright cylinder) at the nearest depth.
const char* kMaskVertex = R"(
uniform vec3 uCenter;
uniform vec3 uSize;  // width along the arc, height, radius (0 = flat)
void main() {
    vec2 uv = vec2(float(gl_VertexID / 2) / COLUMNS, float(gl_VertexID % 2)) - 0.5;
    vec3 p = vec3(uv * uSize.xy, 0.0);
    if (uSize.z > 0.0) {
        float a = p.x / uSize.z;
        p.x = uSize.z * sin(a);
        p.z = uSize.z * (1.0 - cos(a));
    }
    gl_Position = ENV_VIEW_PROJ * vec4(uCenter + p, 1.0);
    gl_Position.z = -gl_Position.w * 0.9999;
}
)";
const char* kMaskFragment = R"(
out vec4 fragColor;
void main() { fragColor = vec4(0.0, 0.0, 0.0, 1.0); }
)";

// Only these concern more than the surroundings: the session loop has to recreate the session or end.
bool SessionGone(XrResult r) { return r == XR_ERROR_SESSION_LOST || r == XR_ERROR_INSTANCE_LOST; }

class ApkAssets : public env::EnvAssets {
public:
    ApkAssets(AAssetManager* manager, const std::string& name) : manager_(manager), folder_("env/" + name + "/") {}
    bool Read(const char* path, std::vector<uint8_t>& out) override {
        AAsset* asset = AAssetManager_open(manager_, (folder_ + path).c_str(), AASSET_MODE_BUFFER);
        if (asset == nullptr) return false;
        const off64_t size = AAsset_getLength64(asset);
        const void* data = AAsset_getBuffer(asset);
        const bool ok = data != nullptr && size >= 0;
        if (ok) out.assign(static_cast<const uint8_t*>(data), static_cast<const uint8_t*>(data) + size);
        AAsset_close(asset);
        return ok;
    }

private:
    AAssetManager* manager_;
    std::string folder_;
};

}  // namespace

void XrEnvironment::Init(EGLDisplay display, EGLConfig config, EGLContext renderContext, AAssetManager* assets,
                         Changed changed) {
    display_ = display;
    config_ = config;
    renderContext_ = renderContext;
    assets_ = assets;
    changed_ = std::move(changed);
    multisampleMultiview_ = reinterpret_cast<PFNGLFRAMEBUFFERTEXTUREMULTISAMPLEMULTIVIEWOVRPROC>(
            eglGetProcAddress("glFramebufferTextureMultisampleMultiviewOVR"));
}

void XrEnvironment::Bind(XrSession session, int64_t format, uint32_t width, uint32_t height, Foveation* foveation,
                         PFNGLFRAMEBUFFERTEXTUREMULTIVIEWOVRPROC multiview) {
    session_ = session;
    format_ = format;
    fullWidth_ = width;
    fullHeight_ = height;
    foveation_ = foveation;
    multiview_ = multiview;
    env::SetEnvMultiview(multiview != nullptr);
}

void XrEnvironment::Unbind() {
    DestroySwapchain();
    session_ = XR_NULL_HANDLE;
}

void XrEnvironment::SetScene(const std::string& name) {
    wanted_ = name;
    failed_.clear();
    announced_ = false;  // also when it is still loaded because it was left only a moment ago
}

void XrEnvironment::SetQuality(const Quality& quality) {
    quality_ = quality;
    qualitySet_ = true;
    DestroySwapchain();
}

void XrEnvironment::SetState(const State& state) {
    std::lock_guard<std::mutex> lock(stateMutex_);
    state_ = state;
}

void XrEnvironment::Fail(const char* reason) {
    const std::string name = scene_ != nullptr ? name_ : job_ != nullptr ? job_->name : wanted_;
    XR_LOGW("environment %s failed (%s): black instead", name.c_str(), reason);
    failed_ = name;
    FreeScene();
    if (changed_) changed_(name, kFailed, 0);
}

void XrEnvironment::Reject(XrResult result) {
    Fail((std::string("frame rejected: ") + ResultName(result)).c_str());
}

void XrEnvironment::StartJob(const std::string& name) {
    if (multiview_ == nullptr || assets_ == nullptr) {
        Fail(assets_ == nullptr ? "no asset manager" : "no multiview");
        return;
    }
    auto job = std::make_unique<Job>();
    job->name = name;
    const EGLint contextAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    const EGLint surfaceAttribs[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    job->context = eglCreateContext(display_, config_, renderContext_, contextAttribs);
    if (job->context != EGL_NO_CONTEXT) job->surface = eglCreatePbufferSurface(display_, config_, surfaceAttribs);
    job_ = std::move(job);
    if (job_->surface == EGL_NO_SURFACE) {
        XR_LOGE("environment: loader context failed: 0x%x", eglGetError());
        job_->done = -1;
        return;
    }
    job_->thread = std::thread([this, raw = job_.get()]() { RunJob(raw); });
}

void XrEnvironment::RunJob(Job* job) {
    prctl(PR_SET_NAME, "NuvioXR-env", 0, 0, 0);
    setpriority(PRIO_PROCESS, 0, 10);  // the frame loop and the decoders come first
    if (!eglMakeCurrent(display_, job->surface, job->surface, job->context)) {
        XR_LOGE("environment: eglMakeCurrent (loader) failed: 0x%x", eglGetError());
        job->done = -1;
        return;
    }
    const auto start = std::chrono::steady_clock::now();
    ApkAssets assets(assets_, job->name);
    const std::string columns = "#define COLUMNS " + std::to_string(kMaskColumns) + ".0\n";
    job->fade = env::BuildEnvProgram("fade", kFadeVertex, kFadeFragment);
    job->mask = env::BuildEnvProgram("mask", kMaskVertex, kMaskFragment, columns.c_str());
    job->scene = env::CreateEnvScene(job->name);
    const bool ok = job->fade && job->mask && job->scene != nullptr && job->scene->Load(assets, job->cancelled);
    const GLenum error = glGetError();
    if (error != GL_NO_ERROR) XR_LOGW("environment %s: GL error 0x%x while loading", job->name.c_str(), error);
    glFinish();  // uploads are complete before the render context uses them; blocks only this thread
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start);
    XR_LOGI("environment %s: load %s in %lld ms", job->name.c_str(),
            ok ? "done" : job->cancelled ? "cancelled" : "failed", static_cast<long long>(ms.count()));
    eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    job->done = ok ? 1 : -1;
}

// The job's thread has ended (or never ran): frees its context; the scene is taken over or destroyed.
void XrEnvironment::FinishJob() {
    std::unique_ptr<Job> job = std::move(job_);
    if (job->thread.joinable()) job->thread.join();
    if (job->surface != EGL_NO_SURFACE) eglDestroySurface(display_, job->surface);
    if (job->context != EGL_NO_CONTEXT) eglDestroyContext(display_, job->context);
    const bool use = job->done == 1 && !job->cancelled && job->name == wanted_;
    if (use) {
        name_ = job->name;
        scene_ = std::move(job->scene);
        fadeProgram_ = job->fade;
        maskProgram_ = job->mask;
        fadeUniform_ = glGetUniformLocation(fadeProgram_.id, "uAlpha");
        maskCenter_ = glGetUniformLocation(maskProgram_.id, "uCenter");
        maskSize_ = glGetUniformLocation(maskProgram_.id, "uSize");
        glGenVertexArrays(1, &emptyVertexArray_);
        Resources().glVertexArrays++;
        fade_ = 0;
        sceneTime_ = 0;
        frames_ = 0;
        std::fill(light_, light_ + 3, 0.0f);
        if (!scene_->Prepare()) {
            Fail("prepare");
            return;
        }
        announced_ = false;  // Render makes the swapchain
        return;
    }
    if (job->scene != nullptr) job->scene->Destroy();
    env::DeleteEnvProgram(job->fade);
    env::DeleteEnvProgram(job->mask);
    if (job->done == -1 && !job->cancelled) {
        XR_LOGW("environment %s failed (load): black instead", job->name.c_str());
        failed_ = job->name;
        if (changed_) changed_(job->name, kFailed, 0);
    }
}

void XrEnvironment::FreeScene() {
    DestroySwapchain();
    if (scene_ == nullptr) return;
    scene_->Destroy();
    scene_.reset();
    env::DeleteEnvProgram(fadeProgram_);
    env::DeleteEnvProgram(maskProgram_);
    if (emptyVertexArray_ != 0) {
        glDeleteVertexArrays(1, &emptyVertexArray_);
        Resources().glVertexArrays--;
        emptyVertexArray_ = 0;
    }
    XR_LOGI("environment %s freed after %llu frames", name_.c_str(), static_cast<unsigned long long>(frames_));
    name_.clear();
}

void XrEnvironment::StepLoading() {
    if (job_ != nullptr) {
        if (job_->name != wanted_) job_->cancelled = true;
        if (job_->done != 0) FinishJob();
        return;
    }
    if (scene_ != nullptr && name_ != wanted_) {
        if (fade_ > 0) return;  // fading out
        const std::string left = name_;
        FreeScene();
        if (changed_) changed_(left, kOff, 0);
    }
    if (scene_ == nullptr && !wanted_.empty() && wanted_ != failed_) StartJob(wanted_);
}

XrResult XrEnvironment::CreateSwapchain() {
    const auto even = [](float v) { return static_cast<uint32_t>(std::lround(v / 2)) * 2; };
    XrSwapchainCreateInfo info{XR_TYPE_SWAPCHAIN_CREATE_INFO};
    info.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
    info.format = format_;
    info.sampleCount = 1;  // MSAA is resolved in tile memory when the framebuffer is stored
    info.width = even(static_cast<float>(fullWidth_) * quality_.scale);
    info.height = even(static_cast<float>(fullHeight_) * quality_.scale);
    info.faceCount = 1;
    info.arraySize = 2;
    info.mipCount = 1;
    XrSwapchainCreateInfoFoveationFB foveationInfo{XR_TYPE_SWAPCHAIN_CREATE_INFO_FOVEATION_FB};
    // P7.5 (D122): a scene may ask for its own level; a quality set by hand or by LoadGuard goes first.
    const int wanted = scene_ != nullptr ? scene_->Foveation() : 0;
    const int foveation = wanted > 0 && !qualitySet_ ? wanted : quality_.foveation;
    const bool foveate = foveation_ != nullptr && foveation_->available() && foveation > 0;
    if (foveate) info.next = &foveationInfo;
    XrResult r = xrCreateSwapchain(session_, &info, &swapchain_);
    if (XR_FAILED(r)) {
        XR_LOGE("environment swapchain %ux%u failed: %s", info.width, info.height, ResultName(r));
        swapchain_ = XR_NULL_HANDLE;
        return r;
    }
    Resources().xrSwapchains++;
    width_ = static_cast<int32_t>(info.width);
    height_ = static_cast<int32_t>(info.height);
    uint32_t count = 0;
    r = xrEnumerateSwapchainImages(swapchain_, 0, &count, nullptr);
    std::vector<XrSwapchainImageOpenGLESKHR> images(count, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
    if (XR_SUCCEEDED(r)) {
        r = xrEnumerateSwapchainImages(swapchain_, count, &count,
                                       reinterpret_cast<XrSwapchainImageBaseHeader*>(images.data()));
    }
    if (XR_FAILED(r) || count == 0) {
        XR_LOGE("environment swapchain images: %s", ResultName(r));
        DestroySwapchain();
        return XR_FAILED(r) ? r : XR_ERROR_RUNTIME_FAILURE;
    }

    // One depth array for all images: it is only used in tile memory (invalidated before every store).
    glGenTextures(1, &depth_);
    Resources().glTextures++;
    glBindTexture(GL_TEXTURE_2D_ARRAY, depth_);
    glTexStorage3D(GL_TEXTURE_2D_ARRAY, 1, GL_DEPTH_COMPONENT24, width_, height_, 2);
    glBindTexture(GL_TEXTURE_2D_ARRAY, 0);

    samples_ = multisampleMultiview_ != nullptr ? quality_.samples : 1;
    framebuffers_.assign(count, 0);
    glGenFramebuffers(static_cast<GLsizei>(count), framebuffers_.data());
    Resources().glFramebuffers += static_cast<int32_t>(count);
    const auto attach = [&]() {
        GLenum status = GL_FRAMEBUFFER_COMPLETE;
        for (uint32_t i = 0; i < count && status == GL_FRAMEBUFFER_COMPLETE; ++i) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers_[i]);
            if (samples_ > 1) {
                multisampleMultiview_(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, images[i].image, 0, samples_, 0, 2);
                multisampleMultiview_(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, depth_, 0, samples_, 0, 2);
            } else {
                multiview_(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, images[i].image, 0, 0, 2);
                multiview_(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, depth_, 0, 0, 2);
            }
            status = glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER);
        }
        return status;
    };
    GLenum status = attach();
    if (status != GL_FRAMEBUFFER_COMPLETE && samples_ > 1) {
        XR_LOGW("environment framebuffer incomplete: 0x%x (%d samples): once more without MSAA", status, samples_);
        while (glGetError() != GL_NO_ERROR) {  // of the refused attachment
        }
        // New names: the refused attachments must not linger.
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
        glDeleteFramebuffers(static_cast<GLsizei>(count), framebuffers_.data());
        glGenFramebuffers(static_cast<GLsizei>(count), framebuffers_.data());
        samples_ = 1;
        status = attach();
    }
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
    if (status != GL_FRAMEBUFFER_COMPLETE) {
        XR_LOGE("environment framebuffer incomplete: 0x%x (%d samples)", status, samples_);
        DestroySwapchain();
        return XR_ERROR_RUNTIME_FAILURE;
    }
    // P2.1a: a foveation profile only ever goes to a swapchain that was not rendered yet.
    if (foveate) {
        const XrResult f = foveation_->Apply(session_, {swapchain_}, std::min(foveation, 3), 0.0f, false);
        if (XR_FAILED(f)) XR_LOGW("environment foveation: %s", ResultName(f));
    }
    swapchainBytes_ = size_t(width_) * height_ * 2 * 4 * (count + 1);
    return XR_SUCCESS;
}

void XrEnvironment::DestroySwapchain() {
    if (!framebuffers_.empty()) {
        glDeleteFramebuffers(static_cast<GLsizei>(framebuffers_.size()), framebuffers_.data());
        Resources().glFramebuffers -= static_cast<int32_t>(framebuffers_.size());
        framebuffers_.clear();
    }
    if (depth_ != 0) {
        glDeleteTextures(1, &depth_);
        Resources().glTextures--;
        depth_ = 0;
    }
    if (swapchain_ != XR_NULL_HANDLE) {
        xrDestroySwapchain(swapchain_);
        Resources().xrSwapchains--;
        swapchain_ = XR_NULL_HANDLE;
    }
    swapchainBytes_ = 0;
}

void XrEnvironment::Views(const std::vector<XrView>& views, float yaw, env::EnvViews& out) const {
    // Scene space is the app space turned by the recenter yaw about the vertical through the origin.
    XrPosef turn{{0, std::sin(yaw / 2), 0, std::cos(yaw / 2)}, {0, 0, 0}};
    const Mat4 appFromScene = ModelMatrix(turn, 1, 1, 1);
    const float c = std::cos(yaw), s = std::sin(yaw);
    out.count = 2;
    XrFovf fov = views[0].fov;
    XrVector3f middle{0, 0, 0};
    for (int i = 0; i < 2; ++i) {
        const XrView& v = views[static_cast<size_t>(i)];
        const Mat4 m = ProjectionFromFov(v.fov, kNearZ, kFarZ) * ViewMatrix(v.pose) * appFromScene;
        memcpy(out.viewProj[i], m.m, sizeof(m.m));
        const XrVector3f& p = v.pose.position;
        out.eyePos[i][0] = c * p.x - s * p.z;
        out.eyePos[i][1] = p.y;
        out.eyePos[i][2] = s * p.x + c * p.z;
        middle = {middle.x + p.x / 2, middle.y + p.y / 2, middle.z + p.z / 2};
        fov.angleLeft = std::min(fov.angleLeft, v.fov.angleLeft);
        fov.angleRight = std::max(fov.angleRight, v.fov.angleRight);
        fov.angleDown = std::min(fov.angleDown, v.fov.angleDown);
        fov.angleUp = std::max(fov.angleUp, v.fov.angleUp);
    }
    // One frustum around both eyes: the widest angles (plus a margin for eyes that are not quite parallel), from a point
    // far enough behind them.
    constexpr float kMargin = 0.05f;
    fov = {fov.angleLeft - kMargin, fov.angleRight + kMargin, fov.angleUp + kMargin, fov.angleDown - kMargin};
    const XrVector3f &a = views[0].pose.position, &b = views[1].pose.position;
    const float half = std::sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y) + (a.z - b.z) * (a.z - b.z)) / 2;
    const float back = half / std::tan(std::min(-fov.angleLeft, fov.angleRight));
    const Mat4 rotation = RotationFromQuat(views[0].pose.orientation);
    XrPosef pose{views[0].pose.orientation,
                 {middle.x + rotation.m[8] * back, middle.y + rotation.m[9] * back, middle.z + rotation.m[10] * back}};
    const Mat4 cull = ProjectionFromFov(fov, kNearZ, kFarZ) * ViewMatrix(pose) * appFromScene;
    memcpy(out.cullViewProj, cull.m, sizeof(cull.m));
}

const XrCompositionLayerBaseHeader* XrEnvironment::Render(XrSpace space, const std::vector<XrView>& views,
                                                          XrTime displayTime, const float screenLight[3],
                                                          XrResult* result) {
    *result = XR_SUCCESS;
    const float dt = lastTime_ == 0 ? 0.0f
                                    : std::clamp(static_cast<float>(displayTime - lastTime_) * 1e-9f, 0.0f, 0.1f);
    lastTime_ = displayTime;
    StepLoading();
    if (scene_ == nullptr || session_ == XR_NULL_HANDLE || views.size() != 2) return nullptr;
    // Whatever goes wrong here costs the surroundings, never the film: only a lost session is passed on. Its swapchain
    // (with an image that may still be acquired) goes with Unbind, otherwise with Fail.
    const auto give = [&](XrResult r, const char* what) -> const XrCompositionLayerBaseHeader* {
        if (SessionGone(r)) {
            *result = r;
        } else {
            Fail((std::string(what) + ": " + ResultName(r)).c_str());
        }
        return nullptr;
    };
    if (swapchain_ == XR_NULL_HANDLE) {  // new, after a session recreation or a quality change
        const XrResult r = CreateSwapchain();
        if (XR_FAILED(r)) return give(r, "swapchain");
        XR_LOGI("environment %s: %.1f MB textures and buffers, %.1f MB swapchain and depth (%dx%d, %dx MSAA)",
                name_.c_str(), scene_->GpuBytes() / 1048576.0, swapchainBytes_ / 1048576.0, width_, height_, samples_);
    }
    const bool leaving = name_ != wanted_;
    if (!announced_ && !leaving) {
        announced_ = true;
        if (changed_) changed_(name_, kReady, scene_->GpuBytes() + swapchainBytes_);
    }
    fade_ = std::clamp(fade_ + (leaving ? -dt / kFadeOutS : dt / kFadeInS), 0.0f, 1.0f);
    if (leaving && fade_ <= 0) return nullptr;
    sceneTime_ += dt;

    State state;
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        state = state_;
    }
    const float follow = 1 - std::exp(-dt / kLightTauS);
    for (int c = 0; c < 3; ++c) light_[c] += (screenLight[c] - light_[c]) * follow;
    env::EnvFrame frame;
    frame.timeS = sceneTime_;
    frame.dtS = dt;
    frame.paused = state.paused;
    memcpy(frame.screenLight, light_, sizeof(light_));
    frame.screen = state.screen;
    scene_->Update(frame);
    env::EnvViews envViews;
    Views(views, state.yawRad, envViews);

    uint32_t index = 0;
    XrSwapchainImageAcquireInfo acquire{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
    XrResult r = xrAcquireSwapchainImage(swapchain_, &acquire, &index);
    if (XR_FAILED(r)) return give(r, "acquire");
    XrSwapchainImageWaitInfo wait{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
    wait.timeout = XR_INFINITE_DURATION;
    r = xrWaitSwapchainImage(swapchain_, &wait);
    if (XR_FAILED(r)) return give(r, "wait");  // may not be released now; destroying the swapchain frees it

    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers_[index]);
    glViewport(0, 0, width_, height_);
    glEnable(GL_DEPTH_TEST);
    glDepthFunc(GL_LESS);
    glDepthMask(GL_TRUE);
    glEnable(GL_CULL_FACE);
    glDisable(GL_BLEND);
    glClearColor(0, 0, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
    if (state.filmCovers && state.screen.visible) {
        glDisable(GL_CULL_FACE);
        env::UseEnvProgram(maskProgram_, envViews);
        glUniform3fv(maskCenter_, 1, state.screen.center);
        glUniform3f(maskSize_, state.screen.width * (1 - 2 * kMaskInset), state.screen.height * (1 - 2 * kMaskInset),
                    state.screen.curveRadius);
        glBindVertexArray(emptyVertexArray_);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, (kMaskColumns + 1) * 2);
        glBindVertexArray(0);
        glEnable(GL_CULL_FACE);
    }
    scene_->Draw(envViews);
    if (fade_ < 1) {
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_CULL_FACE);
        glEnable(GL_BLEND);
        glBlendFunc(GL_ZERO, GL_ONE_MINUS_SRC_ALPHA);
        glUseProgram(fadeProgram_.id);
        const float shown = fade_ * fade_ * (3 - 2 * fade_);
        glUniform1f(fadeUniform_, 1 - shown);
        glBindVertexArray(emptyVertexArray_);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindVertexArray(0);
        glDisable(GL_BLEND);
    }
    // The rest of the runtime draws without depth and culling.
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_CULL_FACE);
    glUseProgram(0);
    const GLenum depthAttachment = GL_DEPTH_ATTACHMENT;
    glInvalidateFramebuffer(GL_DRAW_FRAMEBUFFER, 1, &depthAttachment);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
    if (frames_ == 0) {
        const GLenum error = glGetError();  // once: the first frame is still black
        XR_LOGI("environment %s: first frame, GL 0x%x, %u triangles", name_.c_str(), error, scene_->LastTriangles());
    }
    ++frames_;

    XrSwapchainImageReleaseInfo release{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
    r = xrReleaseSwapchainImage(swapchain_, &release);
    if (XR_FAILED(r)) return give(r, "release");

    for (uint32_t i = 0; i < 2; ++i) {
        layerViews_[i] = {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW};
        layerViews_[i].pose = views[i].pose;
        layerViews_[i].fov = views[i].fov;
        layerViews_[i].subImage.swapchain = swapchain_;
        layerViews_[i].subImage.imageRect = {{0, 0}, {width_, height_}};
        layerViews_[i].subImage.imageArrayIndex = i;
    }
    layer_ = {XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    layer_.space = space;
    layer_.viewCount = 2;
    layer_.views = layerViews_;
    return reinterpret_cast<const XrCompositionLayerBaseHeader*>(&layer_);
}

void XrEnvironment::Destroy() {
    wanted_.clear();
    if (job_ != nullptr) {
        job_->cancelled = true;
        FinishJob();  // joins
    }
    FreeScene();
    quality_ = Quality();
    qualitySet_ = false;
}

}  // namespace nuvioxr

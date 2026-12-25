#include "glow_layer.h"

#include <chrono>
#include <cmath>

#include "layer_math.h"

namespace nuvioxr {

namespace {

int64_t NowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

float Seconds(int64_t fromNs, int64_t toNs) {
    return fromNs == 0 ? 0.0f : std::min(0.1f, static_cast<float>(toNs - fromNs) * 1e-9f);
}

}  // namespace

void GlowLayer::Configure(XrSession session, XrSpace space, int64_t format, bool linearOutput, bool cylinderExt) {
    Release();
    session_ = session;
    space_ = space;
    format_ = format;
    linearOutput_ = linearOutput;
    cylinderExt_ = cylinderExt;
    failed_ = false;
}

void GlowLayer::Release() {
    if (!renderer_.ready()) return;  // nothing was made since the last time
    XR_LOGI("glow: off, resources freed");
    DestroySwapchain();
    renderer_.Destroy();
    analyzer_.Reset();
    fader_ = GlowFader();
    pictureWanted_ = moving_ = false;
    lastFrameNs_ = lastCaptureNs_ = lastPictureNs_ = lastAdvanceNs_ = 0;
    drawnNeutral_ = drawnLevel_ = -1.0f;
}

void GlowLayer::Fail(XrResult result) {
    XR_LOGW("glow: off for this session: %s", ResultName(result));
    Release();
    failed_ = true;
}

void GlowLayer::OnFilmImage(GLuint image, int32_t width, int32_t height, int32_t border, int32_t mipLevels) {
    if (!pictureWanted_ || !renderer_.ready()) return;
    const int64_t now = NowNs();
    if (now - lastCaptureNs_ < kCaptureEveryNs) return;
    lastCaptureNs_ = now;
    const int32_t innerW = width - 2 * border;
    const int32_t innerH = height - 2 * border;
    int32_t level = 0;  // about 160 wide: what the reduction covers without gaps
    while (level + 1 < mipLevels && (innerW >> (level + 1)) >= 120) ++level;
    const float w = static_cast<float>(width), h = static_cast<float>(height);
    const float uv[4] = {border / w, border / h, innerW / w, innerH / h};
    renderer_.Capture(image, static_cast<float>(level), uv);
}

bool GlowLayer::MeanColor(float rgb[3]) {
    meanAskedNs_ = NowNs();
    if (!analyzer_.hasPicture()) return false;
    std::memcpy(rgb, analyzer_.light(), 3 * sizeof(float));
    return true;
}

const XrCompositionLayerBaseHeader* GlowLayer::Frame(const QuadDesc& quad, bool shown, bool hasFrame, XrResult& error) {
    const int64_t now = NowNs();
    const GlowMode mode = shown && hasFrame ? static_cast<GlowMode>(quad.glowMode) : GlowMode::kOff;
    const bool meanWanted = meanAskedNs_ != 0 && now - meanAskedNs_ < kMeanWantedNs;
    if (failed_ || (mode == GlowMode::kOff && fader_.fade <= 0.0f && !meanWanted)) {
        Release();
        return nullptr;
    }
    if (!renderer_.ready()) {
        if (!renderer_.Init(linearOutput_)) {
            XR_LOGE("glow: shaders unavailable, no glow");
            failed_ = true;
            return nullptr;
        }
        XR_LOGI("glow: on (mode %d, strength %.2f, gap %.2f m)", quad.glowMode, quad.glowStrength, quad.glowGap);
    }
    const float dt = Seconds(lastFrameNs_, now);
    lastFrameNs_ = now;

    // The picture. It is read back a frame or two after its copy, and moves on only when there is something to see.
    const bool wanted = mode == GlowMode::kPicture || (hasFrame && meanWanted);
    if (wanted && !pictureWanted_) lastCaptureNs_ = 0;  // see NeedsFilmImage
    pictureWanted_ = wanted;
    uint8_t rgba[kGlowGridW * kGlowGridH * 4];
    const bool arrived = renderer_.Poll(rgba);
    if (arrived) {
        // The time since the last picture; after a pause or a seek at most 0.1 s, so bars are not found in one frame.
        analyzer_.Push(rgba, Seconds(lastPictureNs_, now));
        lastPictureNs_ = now;
    }
    bool pictureMoved = false;
    if (arrived || (moving_ && now - lastAdvanceNs_ >= kCaptureEveryNs)) {
        moving_ = analyzer_.Advance(Seconds(lastAdvanceNs_, now));
        lastAdvanceNs_ = now;
        pictureMoved = moving_;
    }

    fader_.Step(mode, quad.glowStrength, mode == GlowMode::kNeutral || analyzer_.hasPicture(), dt);
    if (fader_.fade <= 0.0f) {  // colour only, or no picture yet
        DestroySwapchain();
        return nullptr;
    }
    bool redraw = false;
    if (shown && mode != GlowMode::kOff) {
        const GlowPlacement placement =
                PlaceGlow(quad.width, quad.height, cylinderExt_ ? quad.curveRadius : 0.0f, quad.glowGap);
        pose_ = quad.pose;
        if (!(placement == placement_)) {
            placement_ = placement;
            redraw = true;
        }
    }
    // Neutral light does not use the picture, which may still be followed for the surroundings (MeanColor).
    if (pictureMoved && fader_.neutral < 1.0f) redraw = true;
    const float level = fader_.level();
    if (redraw || fader_.neutral != drawnNeutral_ || !hasImage_) {
        field_.SetPlacement(placement_);
        fieldPixels_.resize(kGlowFieldW * kGlowFieldH * 4);
        field_.Compute(analyzer_.hasPicture() ? analyzer_.picture() : nullptr, analyzer_.easedRows(),
                       analyzer_.easedColumns(), fader_.neutral, fieldPixels_.data());
        renderer_.SetField(fieldPixels_.data());
        drawnNeutral_ = fader_.neutral;
        redraw = true;
    }
    if (redraw || level != drawnLevel_) {
        XrResult r = swapchain_ == XR_NULL_HANDLE ? CreateSwapchain() : XR_SUCCESS;
        if (XR_SUCCEEDED(r)) r = Render(level);
        if (XR_FAILED(r)) {
            // Only a lost session concerns the frame loop; anything else costs the glow, never the film. Destroying the
            // swapchain also frees an image that is still acquired.
            if (r == XR_ERROR_SESSION_LOST || r == XR_ERROR_INSTANCE_LOST) {
                error = r;
                return nullptr;
            }
            Fail(r);
            return nullptr;
        }
        drawnLevel_ = level;
    }
    return Build(pose_, placement_);
}

XrResult GlowLayer::CreateSwapchain() {
    XrSwapchainCreateInfo info{XR_TYPE_SWAPCHAIN_CREATE_INFO};
    info.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
    info.format = format_;
    info.sampleCount = 1;
    info.width = kWidth;
    info.height = kHeight;
    info.faceCount = 1;
    info.arraySize = 1;
    info.mipCount = 1;
    XrResult r = xrCreateSwapchain(session_, &info, &swapchain_);
    if (XR_FAILED(r)) {
        XR_LOGE("glow: xrCreateSwapchain failed: %s", ResultName(r));
        swapchain_ = XR_NULL_HANDLE;
        return r;
    }
    Resources().xrSwapchains++;
    uint32_t count = 0;
    r = xrEnumerateSwapchainImages(swapchain_, 0, &count, nullptr);
    if (XR_SUCCEEDED(r)) {
        images_.assign(count, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
        r = xrEnumerateSwapchainImages(swapchain_, count, &count,
                                       reinterpret_cast<XrSwapchainImageBaseHeader*>(images_.data()));
    }
    if (XR_FAILED(r)) {
        XR_LOGE("glow: xrEnumerateSwapchainImages failed: %s", ResultName(r));
        DestroySwapchain();
        return r;
    }
    for (const auto& image : images_) {
        glBindTexture(GL_TEXTURE_2D, image.image);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    glBindTexture(GL_TEXTURE_2D, 0);
    return XR_SUCCESS;
}

void GlowLayer::DestroySwapchain() {
    if (swapchain_ != XR_NULL_HANDLE) {
        xrDestroySwapchain(swapchain_);
        Resources().xrSwapchains--;
    }
    swapchain_ = XR_NULL_HANDLE;
    images_.clear();
    hasImage_ = false;
}

XrResult GlowLayer::Render(float level) {
    uint32_t index = 0;
    XrSwapchainImageAcquireInfo acquireInfo{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
    XrResult r = xrAcquireSwapchainImage(swapchain_, &acquireInfo, &index);
    if (XR_SUCCEEDED(r)) {
        XrSwapchainImageWaitInfo waitInfo{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
        waitInfo.timeout = XR_INFINITE_DURATION;
        r = xrWaitSwapchainImage(swapchain_, &waitInfo);
    }
    if (XR_SUCCEEDED(r)) {
        const bool first = !hasImage_;
        if (first) {
            while (glGetError() != GL_NO_ERROR) {
            }
        }
        renderer_.Draw(images_[index].image, kWidth, kHeight, placement_, level);
        if (first) {
            const GLenum glError = glGetError();
            if (glError != GL_NO_ERROR) XR_LOGE("glow: GL error 0x%x in the first image", glError);
        }
        XrSwapchainImageReleaseInfo releaseInfo{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
        r = xrReleaseSwapchainImage(swapchain_, &releaseInfo);
    }
    if (XR_FAILED(r)) {
        XR_LOGE("glow: swapchain image failed: %s", ResultName(r));
        return r;
    }
    hasImage_ = true;
    return XR_SUCCESS;
}

const XrCompositionLayerBaseHeader* GlowLayer::Build(const XrPosef& pose, const GlowPlacement& p) {
    const float position[3] = {pose.position.x, pose.position.y, pose.position.z};
    const float orientation[4] = {pose.orientation.x, pose.orientation.y, pose.orientation.z, pose.orientation.w};
    // Premultiplied with alpha 0: the light is added to the scene, the room or black.
    const XrCompositionLayerFlags flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
    XrSwapchainSubImage image{};
    image.swapchain = swapchain_;
    image.imageRect.extent = {kWidth, kHeight};
    float at[3];
    if (p.radius > 0.0f) {
        // The film's axis: its radius (without the gap) in front of its centre.
        CylinderCenter(position, orientation, p.radius - p.gap, at);
        cylinder_.layerFlags = flags;
        cylinder_.space = space_;
        cylinder_.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
        cylinder_.subImage = image;
        cylinder_.pose.orientation = pose.orientation;
        cylinder_.pose.position = {at[0], at[1], at[2]};
        cylinder_.radius = p.radius;
        cylinder_.centralAngle = p.centralAngle;
        cylinder_.aspectRatio = p.radius * p.centralAngle / p.totalH();
        return reinterpret_cast<const XrCompositionLayerBaseHeader*>(&cylinder_);
    }
    CylinderCenter(position, orientation, -p.gap, at);  // straight back
    quad_.layerFlags = flags;
    quad_.space = space_;
    quad_.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
    quad_.subImage = image;
    quad_.pose.orientation = pose.orientation;
    quad_.pose.position = {at[0], at[1], at[2]};
    quad_.size = {p.totalW(), p.totalH()};
    return reinterpret_cast<const XrCompositionLayerBaseHeader*>(&quad_);
}

}  // namespace nuvioxr

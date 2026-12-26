#include "quad_layers.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <set>

#include "layer_math.h"

namespace nuvioxr {

namespace {

bool SameColor(const float a[4], const float b[4]) { return std::memcmp(a, b, 4 * sizeof(float)) == 0; }
bool SameRect(const float a[4], const float b[4]) { return std::memcmp(a, b, 4 * sizeof(float)) == 0; }

float Distance(const XrVector3f& a, const XrVector3f& b) {
    const float dx = a.x - b.x, dy = a.y - b.y, dz = a.z - b.z;
    return std::sqrt(dx * dx + dy * dy + dz * dz);
}

}  // namespace

bool QuadLayers::Init(const Config& config) {
    config_ = config;
    ready_ = copy_.Init(config.linearOutput, /*highPrecision=*/true, /*multiview=*/false, config.yuvTarget);
    if (!ready_) {
        copy_.Destroy();
        XR_LOGE("quad layers: copy shaders unavailable");
        return false;
    }
    glow_.Configure(config.session, config.space, config.format, config.linearOutput, config.cylinderExt);
    glGenFramebuffers(1, &framebuffer_);
    Resources().glFramebuffers++;
    XR_LOGI("quad layers ready (format 0x%llx, max %dx%d, composition_layer_settings=%d, GL_EXT_YUV_target "
            "offered=%d shader=%d)",
            static_cast<unsigned long long>(config.format), config.maxWidth, config.maxHeight,
            config.layerSettingsExt, config.yuvTarget, copy_.yuvTargetReady());
    return true;
}

void QuadLayers::Destroy() {
    DestroyLayers();
    DestroyDepthCapture();
    range_.Destroy();
    copy_.Destroy();
    if (diagTexture_ != 0) {
        glDeleteTextures(1, &diagTexture_);
        Resources().glTextures--;
    }
    diagTexture_ = 0;
    if (framebuffer_ != 0) {
        glDeleteFramebuffers(1, &framebuffer_);
        Resources().glFramebuffers--;
    }
    framebuffer_ = 0;
    ready_ = false;
}

void QuadLayers::Rebind(XrSession session, XrSpace space) {
    DestroyLayers();
    config_.session = session;
    config_.space = space;
    glow_.Configure(session, space, config_.format, config_.linearOutput, config_.cylinderExt);
}

void QuadLayers::DestroyLayers() {
    for (auto& entry : layers_) DestroySwapchain(entry.second);
    layers_.clear();
    for (auto& entry : rightLayers_) DestroySwapchain(entry.second);
    rightLayers_.clear();
    range_.Reset();
    rangeState_ = {};
    glow_.Release();
    std::lock_guard<std::mutex> lock(statsMutex_);
    stats_.clear();
}

bool QuadLayers::SphereLayer(const QuadDesc& quad) {
    if (!quad.vr() || quad.content != QuadContent::kExternalTexture) return false;
    if (config_.equirectExt) return true;
    if (!equirectFallbackLogged_) {
        XR_LOGW("layer %d: VR video requested but XR_KHR_composition_layer_equirect2 is unavailable; shown flat", quad.id);
        equirectFallbackLogged_ = true;
    }
    return false;
}

bool QuadLayers::CreateSwapchain(Layer& layer, int32_t width, int32_t height, int32_t border, int32_t rim, bool sphere,
                                 bool noMips) {
    DestroySwapchain(layer);
    const int32_t mips = sphere || noMips ? 1 : LayerMipLevels(width, height, rim);
    XrSwapchainCreateInfo info{XR_TYPE_SWAPCHAIN_CREATE_INFO};
    info.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_SAMPLED_BIT;
    info.format = config_.format;
    info.sampleCount = 1;
    info.width = static_cast<uint32_t>(width);
    info.height = static_cast<uint32_t>(height);
    info.faceCount = 1;
    info.arraySize = 1;
    info.mipCount = static_cast<uint32_t>(mips);
    XrResult r = xrCreateSwapchain(config_.session, &info, &layer.swapchain);
    if (XR_FAILED(r)) {
        XR_LOGE("layer %d: xrCreateSwapchain %dx%d (%d mips) failed: %s", layer.id, width, height, mips, ResultName(r));
        layer.swapchain = XR_NULL_HANDLE;
        return false;
    }
    Resources().xrSwapchains++;
    uint32_t count = 0;
    r = xrEnumerateSwapchainImages(layer.swapchain, 0, &count, nullptr);
    if (XR_SUCCEEDED(r)) {
        layer.images.assign(count, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
        r = xrEnumerateSwapchainImages(layer.swapchain, count, &count,
                                       reinterpret_cast<XrSwapchainImageBaseHeader*>(layer.images.data()));
    }
    if (XR_FAILED(r)) {
        XR_LOGE("layer %d: xrEnumerateSwapchainImages failed: %s", layer.id, ResultName(r));
        DestroySwapchain(layer);
        return false;
    }
    // The compositor uses its own sampler; trilinear + clamp here matches what it should do and is harmless.
    for (const auto& image : layer.images) {
        glBindTexture(GL_TEXTURE_2D, image.image);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, mips > 1 ? GL_LINEAR_MIPMAP_LINEAR : GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    glBindTexture(GL_TEXTURE_2D, 0);
    layer.width = width;
    layer.height = height;
    layer.mipLevels = mips;
    layer.border = border;
    layer.borderY = sphere ? 0 : border;
    layer.sphere = sphere;
    layer.noMips = noMips;
    layer.hasImage = false;
    XR_LOGI("layer %d: swapchain %dx%d, %d mips, %u images, format 0x%llx, edge border %d px",
            layer.id, width, height, mips, count, static_cast<unsigned long long>(config_.format), border);
    return true;
}

void QuadLayers::DestroySwapchain(Layer& layer) {
    if (layer.swapchain != XR_NULL_HANDLE) {
        xrDestroySwapchain(layer.swapchain);
        Resources().xrSwapchains--;
    }
    layer.swapchain = XR_NULL_HANDLE;
    layer.images.clear();
    layer.hasImage = false;
}

uint32_t QuadLayers::SettingsFlags(LayerFilter filter) const {
    if (!config_.layerSettingsExt) return 0;
    switch (filter) {
        case LayerFilter::kSuperSampling: return XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SUPER_SAMPLING_BIT_FB;
        case LayerFilter::kSharpening: return XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SHARPENING_BIT_FB;
        case LayerFilter::kBoth:
            return XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SUPER_SAMPLING_BIT_FB |
                   XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SHARPENING_BIT_FB;
        case LayerFilter::kNone:
        default: return 0;
    }
}

XrResult QuadLayers::Copy(Layer& layer, const QuadDesc& quad, const ExternalTexture* texture,
                          const float srcRect[4], int32_t contentWidth, int32_t contentHeight, int32_t synthEye,
                          const RangeWarp& warp, const PictureSharpen& sharpen) {
    uint32_t index = 0;
    XrSwapchainImageAcquireInfo acquireInfo{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
    XrResult r = xrAcquireSwapchainImage(layer.swapchain, &acquireInfo, &index);
    if (XR_FAILED(r)) {
        XR_LOGE("layer %d: xrAcquireSwapchainImage failed: %s", layer.id, ResultName(r));
        return r;
    }
    XrSwapchainImageWaitInfo waitInfo{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
    waitInfo.timeout = XR_INFINITE_DURATION;
    r = xrWaitSwapchainImage(layer.swapchain, &waitInfo);
    if (XR_FAILED(r)) {
        XR_LOGE("layer %d: xrWaitSwapchainImage failed: %s", layer.id, ResultName(r));
        return r;
    }
    const GLuint image = layer.images[index].image;
    if (layer.stats.copies == 0) {
        while (glGetError() != GL_NO_ERROR) {
        }  // drain stale errors so the check after the first copy is attributable
    }
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffer_);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, image, 0);
    if (layer.stats.copies == 0) {
        const GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE) XR_LOGE("layer %d: framebuffer incomplete: 0x%x", layer.id, status);
    }
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    // Clear first (whole image, viewport and scissor do not apply): lets a tiler skip loading the previous image and
    // leaves the edge border at RGBA 0 (transparent, so premultiplied and straight alpha agree there).
    glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    // The content fills the inner rectangle at integer texel offsets (1:1 with the source, no resampling shift).
    glViewport(layer.border, layer.borderY, layer.width - 2 * layer.border, layer.height - 2 * layer.borderY);
    if (!layer.sphere) {
        copy_.DrawFullscreen(quad, texture, srcRect, synthEye, warp, sharpen);
    } else if (texture != nullptr && texture->hasFrame) {  // P5.1; without a frame the surroundings stay black
        if (quad.vrKind >= static_cast<int32_t>(VrKind::kFisheye)) {
            copy_.DrawReprojected(quad, *texture, srcRect, contentWidth, contentHeight);
        } else {
            copy_.DrawFullscreen(quad, texture, srcRect, -1);
        }
    }
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    if (layer.mipLevels > 1) {
        glBindTexture(GL_TEXTURE_2D, image);
        glGenerateMipmap(GL_TEXTURE_2D);
        glBindTexture(GL_TEXTURE_2D, 0);
    }
    if (quad.film && !layer.sphere && texture != nullptr && texture->hasFrame && &layer == &layers_[quad.id]) {  // P7.2
        glow_.OnFilmImage(image, layer.width, layer.height, layer.border, layer.mipLevels);
    }
    const bool firstSharp = sharpen.amount > 0.0f && !sharpChecked_;  // PQ3: another program
    if (layer.stats.copies == 0 || firstSharp) {
        const GLenum err = glGetError();
        if (err != GL_NO_ERROR) XR_LOGE("layer %d: GL error 0x%x after first copy/mipmap generation", layer.id, err);
        if (firstSharp) {
            XR_LOGI("layer %d: picture sharpness %.2f, neighbours %.4f x %.4f of the picture away", layer.id, sharpen.amount,
                    sharpen.step[0], sharpen.step[1]);
        }
        sharpChecked_ = sharpChecked_ || firstSharp;
    }
    XrSwapchainImageReleaseInfo releaseInfo{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
    r = xrReleaseSwapchainImage(layer.swapchain, &releaseInfo);
    if (XR_FAILED(r)) {
        XR_LOGE("layer %d: xrReleaseSwapchainImage failed: %s", layer.id, ResultName(r));
        return r;
    }
    layer.hasImage = true;
    layer.lastImage = image;
    layer.stats.copies++;
    return XR_SUCCESS;
}

RangeWarp QuadLayers::PrepareRange(const QuadDesc& quad, const ExternalTexture& texture, int32_t eye, int32_t contentWidth,
                                   int32_t contentHeight, bool& again) {
    if (!quad.ranged() || quad.flattened() || !texture.hasFrame) return {};
    if (!range_.ready()) {
        range_.InitStep();
        if (range_.failed()) return {};
        if (!range_.ready()) {
            again = eye != RangeReference(quad);
            return {};
        }
    }
    RangeState& s = rangeState_;
    if (s.quadId != quad.id || s.textureId != texture.id || !SameRect(s.rect[0], quad.eyeSrcRect[0]) ||
        !SameRect(s.rect[1], quad.eyeSrcRect[1])) {
        range_.Reset();
        const uint64_t pictures = s.pictures;
        const bool errorsChecked = s.errorsChecked;
        s = {};
        s.quadId = quad.id;
        s.textureId = texture.id;
        std::memcpy(s.rect, quad.eyeSrcRect, sizeof(s.rect));
        s.pictures = pictures;
        s.errorsChecked = errorsChecked;
    }
    const bool sequential = quad.frameSequential != 0;
    const int32_t reference = RangeReference(quad);
    const float aspect = quad.height > 0.0f ? quad.width / quad.height : 0.0f;
    const auto capture = [&](int32_t e) {
        range_.Capture(e, true, texture.name, texture.transform, quad.eyeSrcRect[e], contentWidth, contentHeight, aspect);
        s.frame[e] = sequential ? texture.eyeFrame[quad.taggedEyeFor(e)] : texture.frameCounter;
        s.shifted = false;
    };
    if (sequential && eye == reference) {  // still in the texture now; the other eye follows
        capture(reference);
        return {};
    }
    if (eye == reference) return {};
    // One eye's picture on both eyes (its partner is late): nothing to measure, and nothing to repeat.
    if (sequential && texture.eye != quad.taggedEyeFor(eye)) return {};
    if (!s.errorsChecked) {
        while (glGetError() != GL_NO_ERROR) {
        }
    }
    range_.BeginTimer();
    const uint64_t frame = sequential ? texture.eyeFrame[texture.eye] : texture.frameCounter;
    if (sequential) {
        // Paused, and the slider has only just left 0 or -10: the reference's picture is no longer in the texture. Its layer still
        // has it.
        const Layer& other = reference == 0 ? layers_[quad.id] : rightLayers_[quad.id];
        if (other.hasImage && s.frame[reference] != other.sourceFrame && other.width > 0) {
            const float inner[4] = {static_cast<float>(other.border) / other.width,
                                    static_cast<float>(other.borderY) / other.height,
                                    1.0f - 2.0f * other.border / other.width, 1.0f - 2.0f * other.borderY / other.height};
            range_.Capture(reference, false, other.lastImage, texture.transform, inner, contentWidth, contentHeight, aspect);
            s.frame[reference] = other.sourceFrame;
            s.shifted = false;
        }
    } else if (s.frame[reference] != frame) {
        capture(reference);
    }
    if (s.frame[reference] == 0) {
        range_.EndTimer();
        return {};
    }
    if (s.frame[eye] != frame) capture(eye);
    if (!range_.measured() || s.measured[0] != s.frame[0] || s.measured[1] != s.frame[1]) {
        range_.Measure(eye);
        s.measured[0] = s.frame[0];
        s.measured[1] = s.frame[1];
        s.shifted = false;
        s.pictures++;
    }
    const DepthRangeParams params{quad.rangeGain, quad.rangeFar, quad.rangeNear};
    if (!s.shifted || !(s.params == params)) {
        range_.MakeShift(params);
        s.params = params;
        s.shifted = true;
    }
    range_.EndTimer();
    if (!s.errorsChecked) {
        const GLenum err = glGetError();
        if (err != GL_NO_ERROR) XR_LOGE("depth strength: GL error 0x%x after the first picture", err);
        s.errorsChecked = true;
    }
    if (!(s.logged == params) || s.pictures - s.loggedPictures >= 240) {
        XR_LOGI("depth strength: gain %.2f far %.4f near %.3f, map %dx%d, reference %s, %llu pictures, gpu %.2f ms",
                params.gain, params.farShare, params.nearLimit, range_.width(), range_.height(),
                reference == 0 ? "left" : "right", static_cast<unsigned long long>(s.pictures), range_.gpuMs());
        s.logged = params;
        s.loggedPictures = s.pictures;
    }
    // Width of the whole buffer in texels: a cropped one is scaled down by the transform, less a texel at each side.
    const float across = std::fabs(texture.transform[0]);
    const float width = static_cast<float>(quad.contentWidth);
    return {range_.shift(), across > 0.999f ? width : across > 0.5f ? std::round((width - 2.0f) / across) : 0.0f};
}

QuadLayers::Sharpness QuadLayers::SharpnessFor(const Layer& layer, const QuadDesc& quad, bool sphere, int32_t contentWidth,
                                               int32_t contentHeight, const BorderedLayer& fit) const {
    Sharpness out;
    if (quad.sharpen < 0.0f || sphere || quad.textureAlpha || quad.content != QuadContent::kExternalTexture ||
        contentWidth <= 0 || contentHeight <= 0) {
        return out;
    }
    const float distance = Distance(eyePosition_, quad.pose.position);
    const float across = TexelsPerDisplayPixel(contentWidth, quad.width, distance, pixelsPerTangent_);
    const float down = TexelsPerDisplayPixel(contentHeight, quad.height, distance, pixelsPerTangent_);
    // Before the first view (eyePosition_ unknown) and at a distance of 0 nothing is known: as before.
    if (across <= 0.0f || down <= 0.0f) return out;
    out.on = true;
    out.texels = std::max(across * fit.inner.width / contentWidth, down * fit.inner.height / contentHeight);
    out.noMips = !SharpLayerKeepsMips(out.texels, layer.swapchain == XR_NULL_HANDLE || !layer.noMips);
    out.copy.amount = quad.sharpen;
    out.copy.step[0] = SharpenStep(across) / contentWidth;
    out.copy.step[1] = SharpenStep(down) / contentHeight;
    out.copy.halfTexel[0] = 0.5f / contentWidth;
    out.copy.halfTexel[1] = 0.5f / contentHeight;
    return out;
}

QuadLayers::Prepared QuadLayers::PrepareLayer(Layer& layer, const QuadDesc& quad, const ExternalTexture* texture,
                                              const float srcRect[4], int32_t contentWidth, int32_t contentHeight,
                                              bool edgeAa, bool diagnostics, BorderedLayer& fit, XrResult& error,
                                              int32_t layerEye, int32_t synthEye) {
    const float aspect = quad.height > 0.0f ? quad.width / quad.height : 0.0f;
    const bool shaped = quad.content == QuadContent::kSolid && quad.solidShape != 0;  // P2.12
    const int32_t border = edgeAa && !shaped ? kEdgeBorderPx : 0;
    LayerSize limit{config_.maxWidth, config_.maxHeight};
    const bool sphere = SphereLayer(quad);
    if (!sphere && !quad.textureAlpha && quad.content == QuadContent::kExternalTexture) {  // HF17; HF22: 2D video too
        limit = VideoLayerLimit(contentWidth, contentHeight, limit.width, limit.height, border);
    }
    if (sphere) {
        LayerSize picture = SphereLayerSize(static_cast<VrKind>(quad.vrKind), contentWidth, contentHeight,
                                            quad.vrCoverage, quad.vrFisheyeFov);
        if (picture.width <= 0) picture = {2048, 1024};  // size not known yet
        if (quad.stereo()) picture = LimitStereoSphere(picture);  // BL54
        fit = FitSphereLayer(picture, quad.vrCoverage, limit.width, limit.height, border);
    } else {
        fit = FitBorderedLayer(contentWidth, contentHeight, aspect, limit.width, limit.height, border);
    }
    const LayerSize& size = fit.total;
    // PQ3. A frame-sequential eye takes a change with its next picture: the texture holds only one eye's, so a paused film would
    // become sharper in one eye, or show one eye's picture to both. (The theater asks a paused player for the picture again.)
    Sharpness sharp = SharpnessFor(layer, quad, sphere, contentWidth, contentHeight, fit);
    if (layerEye >= 0 && layer.hasImage && texture != nullptr) {
        const int32_t tagged = quad.taggedEyeFor(layerEye);
        const bool fresh = (texture->eye < 0 || texture->eye == tagged) && texture->eyeFrame[tagged] != layer.sourceFrame;
        if (!fresh) {
            sharp.noMips = layer.noMips;
            sharp.copy.amount = layer.sharpAmount;
            sharp.on = layer.sharpOn;
        }
    }
    const bool sizeChanged = size.width != layer.width || size.height != layer.height || fit.border != layer.border ||
                             sphere != layer.sphere || sharp.noMips != layer.noMips;
    if (sizeChanged) layer.failed = false;
    if (layer.failed) return Prepared::kFallback;
    if (layer.swapchain == XR_NULL_HANDLE || sizeChanged) {
        if (!CreateSwapchain(layer, size.width, size.height, fit.border, shaped ? kSolidShapeRimPx : fit.border, sphere,
                             sharp.noMips)) {
            layer.failed = true;
            layer.width = size.width;
            layer.height = size.height;
            layer.border = fit.border;
            layer.sphere = sphere;
            layer.noMips = sharp.noMips;
            XR_LOGW("layer %d: drawn into the projection layer instead", quad.id);
            return Prepared::kFallback;
        }
    }

    const bool hasFrame = texture != nullptr && texture->hasFrame;
    uint64_t frame = texture != nullptr ? texture->frameCounter : 0;
    bool mayCopy = true;
    if (layerEye >= 0 && texture != nullptr) {
        // P4.3 frame-sequential: this layer follows its own eye's frames; it may only copy while the texture holds a
        // frame of that eye (or an untagged one), else it keeps its image (a first image is taken from any frame).
        const int32_t tagged = quad.taggedEyeFor(layerEye);
        frame = texture->eyeFrame[tagged];
        mayCopy = texture->eye < 0 || texture->eye == tagged || !layer.hasImage;
    }
    const uint64_t colorGeneration = texture != nullptr ? texture->colorGeneration : 0;
    // P3.5: a synthesised eye (ZD-5) re-copies when its shift, the convergence or the depth map changes (paused frame).
    const bool synth = synthEye >= 0 && quad.synth() && texture != nullptr && texture->depthName != 0;
    const float synthShift = synth ? (synthEye == 0 ? -quad.synthShift : quad.synthShift) : 0.0f;
    const float synthConvergence = synth ? quad.synthConvergence : 0.0f;
    const uint64_t depthGeneration = synth ? texture->depthGeneration : 0;
    // P3.6: only the eye that is not the reference depends on the depth strength.
    const int32_t eye = &layer == &layers_[quad.id] ? 0 : 1;
    const bool ranged = quad.ranged() && !quad.flattened() && !sphere && hasFrame && eye != RangeReference(quad);
    const DepthRangeParams range =
            ranged ? DepthRangeParams{quad.rangeGain, quad.rangeFar, quad.rangeNear} : DepthRangeParams{};
    const bool changed = !layer.hasImage || layer.content != quad.content || layer.textureId != quad.textureId ||
                         layer.sourceHadFrame != hasFrame || layer.sourceFrame != frame ||
                         layer.sourceColorGeneration != colorGeneration || !SameColor(layer.color, quad.color) ||
                         layer.solidShape != quad.solidShape || layer.solidState[0] != quad.solidState[0] ||
                         layer.solidState[1] != quad.solidState[1] ||
                         layer.textureAlpha != quad.textureAlpha || !SameRect(layer.srcRect, srcRect) ||
                         layer.synthShift != synthShift || layer.synthConvergence != synthConvergence ||
                         layer.sourceDepthGeneration != depthGeneration || layer.vrKind != quad.vrKind ||
                         layer.vrFisheyeFov != quad.vrFisheyeFov || !(layer.range == range) ||
                         layer.sharpAmount != sharp.copy.amount ||
                         // The same picture at another size or distance needs its neighbours elsewhere (not for each small move).
                         (layerEye < 0 && sharp.copy.amount > 0.0f &&
                          std::fabs(sharp.texels - layer.sharpTexels) > 0.2f * sharp.texels) ||
                         (quad.film && hasFrame && !sphere && &layer == &layers_[quad.id] && glow_.NeedsFilmImage());
    if (changed && mayCopy) {
        bool again = false;
        RangeWarp warp;
        if (hasFrame && !sphere) warp = PrepareRange(quad, *texture, eye, contentWidth, contentHeight, again);
        XrResult r = Copy(layer, quad, texture, srcRect, contentWidth, contentHeight, synth ? synthEye : -1, warp,
                          sharp.copy);
        if (XR_FAILED(r)) {
            error = r;
            return Prepared::kError;
        }
        // Video only, never panels; once per source frame (the left eye's copy of a stereo quad).
        if (diagnostics && hasFrame && texture->color[kColorVideoIndex] > 0.5f) MaybeSampleYuv(*texture);
        layer.content = quad.content;
        layer.textureId = quad.textureId;
        layer.sourceFrame = frame;
        layer.sourceColorGeneration = colorGeneration;
        layer.sourceHadFrame = hasFrame;
        std::memcpy(layer.color, quad.color, sizeof(layer.color));
        layer.solidShape = quad.solidShape;
        std::memcpy(layer.solidState, quad.solidState, sizeof(layer.solidState));
        layer.textureAlpha = quad.textureAlpha;
        std::memcpy(layer.srcRect, srcRect, sizeof(layer.srcRect));
        layer.synthShift = synthShift;
        layer.synthConvergence = synthConvergence;
        layer.sourceDepthGeneration = depthGeneration;
        layer.vrKind = quad.vrKind;
        layer.vrFisheyeFov = quad.vrFisheyeFov;
        layer.range = again ? DepthRangeParams{} : range;
        layer.sharpOn = sharp.on;
        layer.sharpAmount = sharp.copy.amount;
        layer.sharpTexels = sharp.texels;
    }
    return Prepared::kOk;
}

const XrCompositionLayerBaseHeader* QuadLayers::BuildLayer(size_t slot, const Layer& layer, const QuadDesc& quad,
                                                           const BorderedLayer& fit, XrEyeVisibility eye,
                                                           bool& cylinder) {
    XrCompositionLayerQuad& q = quadStructs_[slot];
    XrCompositionLayerSettingsFB& settings = settingsStructs_[slot];
    // Content alpha below 1 (translucent panels): blend with what is below, straight alpha from the copy pass.
    // With an edge border (P2.0a) every layer blends by texture alpha so the transparent border fades the edge;
    // opaque content stays premultiplied (alpha 1 inside, 0 in the border), which also keeps the mip levels right
    // (box-filtering premultiplied texels does not darken the edge as straight alpha would).
    // P2.4: a panel with texture alpha (QuadDesc::textureAlpha) is premultiplied and always blends by it.
    // Rule: LayerBlendMode (layer_math.h; JVM twin LayerMath.layerBlend).
    switch (LayerBlendMode(quad.textureAlpha || quad.solidShape != 0, quad.color[3], layer.border)) {
        case kLayerBlendStraight:
            q.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT |
                           XR_COMPOSITION_LAYER_UNPREMULTIPLIED_ALPHA_BIT;
            break;
        case kLayerBlendPremultiplied:
            q.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
            break;
        default:
            q.layerFlags = 0;
            break;
    }
    q.space = config_.space;
    // Mono: one layer for both eyes. Stereo (P3.1): two layers, LEFT / RIGHT, each with its own swapchain.
    q.eyeVisibility = eye;
    q.subImage.swapchain = layer.swapchain;
    q.subImage.imageRect.offset = {0, 0};
    q.subImage.imageRect.extent = {layer.width, layer.height};
    q.subImage.imageArrayIndex = 0;
    const XrPosef& pose = quad.poseFor(eye == XR_EYE_VISIBILITY_RIGHT ? 1 : 0);  // BL21
    q.pose = pose;
    // The scene quad spans the inner (content) rectangle; the layer also covers the border around it.
    q.size = {quad.width * fit.scaleX, quad.height * fit.scaleY};
    const uint32_t flags = SettingsFlags(quad.layerFilter);
    if (flags != 0) {
        settings.layerFlags = flags;
        q.next = &settings;
    }
    if (layer.sphere) {  // P5.1
        cylinder = false;
        XrCompositionLayerEquirect2KHR& e = equirectStructs_[slot];
        e.next = q.next;
        e.layerFlags = q.layerFlags;
        e.space = q.space;
        e.eyeVisibility = q.eyeVisibility;
        e.subImage = q.subImage;
        // Radius 0 = infinitely far away: the picture turns with the head but does not shift with it. Only the yaw turns
        // the sphere, so its horizon stays level.
        e.pose.orientation = {0.0f, std::sin(quad.vrYaw * 0.5f), 0.0f, std::cos(quad.vrYaw * 0.5f)};
        e.pose.position = {0.0f, 0.0f, 0.0f};
        e.radius = 0.0f;
        e.centralHorizontalAngle = std::min(quad.vrCoverage * fit.scaleX, 2.0f * kPi);
        e.upperVerticalAngle = kPi * 0.5f;
        e.lowerVerticalAngle = -kPi * 0.5f;
        return reinterpret_cast<const XrCompositionLayerBaseHeader*>(&e);
    }
    // P2.3 curved screen surface: same swapchain, flags and settings as a cylinder layer. The section's front centre is
    // the quad pose; the cylinder pose is on the axis (CylinderCenter), the arc and aspect include the border.
    cylinder = false;
    if (quad.curveRadius > 0.0f) {
        const CylinderLayerParams params =
                CylinderLayerFor(quad.width, quad.height, quad.curveRadius, fit.scaleX, fit.scaleY);
        if (!config_.cylinderExt) {
            if (!cylinderFallbackLogged_) {
                XR_LOGW("layer %d: curved screen requested but XR_KHR_composition_layer_cylinder is unavailable; "
                        "submitting a flat quad",
                        quad.id);
                cylinderFallbackLogged_ = true;
            }
        } else if (params.centralAngle > 0.0f && params.centralAngle < 6.2f && params.aspectRatio > 0.0f) {
            XrCompositionLayerCylinderKHR& c = cylinderStructs_[slot];
            c.next = q.next;
            c.layerFlags = q.layerFlags;
            c.space = q.space;
            c.eyeVisibility = q.eyeVisibility;
            c.subImage = q.subImage;
            c.pose.orientation = pose.orientation;
            float position[3] = {pose.position.x, pose.position.y, pose.position.z};
            float orientation[4] = {pose.orientation.x, pose.orientation.y, pose.orientation.z, pose.orientation.w};
            float center[3];
            CylinderCenter(position, orientation, params.radius, center);
            c.pose.position = {center[0], center[1], center[2]};
            c.radius = params.radius;
            c.centralAngle = params.centralAngle;
            c.aspectRatio = params.aspectRatio;
            cylinder = true;
        }
    }
    return cylinder ? reinterpret_cast<const XrCompositionLayerBaseHeader*>(&cylinderStructs_[slot])
                    : reinterpret_cast<const XrCompositionLayerBaseHeader*>(&q);
}

XrResult QuadLayers::FlushEye(const std::vector<QuadDesc>& quads, const std::map<int32_t, ExternalTexture>& textures,
                              int32_t textureId) {
    auto texIt = textures.find(textureId);
    if (texIt == textures.end()) return XR_SUCCESS;
    const ExternalTexture& texture = texIt->second;
    if (texture.eye < 0 || texture.eye == kEyeHeld) return XR_SUCCESS;
    const bool edgeAa = edgeAa_.load();
    for (const QuadDesc& quad : quads) {
        if (quad.frameSequential == 0 || !quad.visible || quad.content != QuadContent::kExternalTexture ||
            quad.textureId != textureId) {
            continue;
        }
        // The layer (LEFT = layers_, RIGHT = rightLayers_) that shows the eye the texture holds now.
        const int32_t layerEye = quad.taggedEyeFor(texture.eye);
        rangeReference_ = layerEye;  // P3.6
        Layer& layer = layerEye == 0 ? layers_[quad.id] : rightLayers_[quad.id];
        layer.id = quad.id;
        layer.stats.id = quad.id;
        const float* rect = quad.eyeSrcRect[layerEye];
        const LayerSize size = EyeContentSize(quad.contentWidth, quad.contentHeight, rect[2], rect[3]);
        BorderedLayer fit;
        XrResult error = XR_SUCCESS;
        if (PrepareLayer(layer, quad, &texture, rect, size.width, size.height, edgeAa, /*diagnostics=*/false, fit,
                         error, layerEye) == Prepared::kError) {
            return error;
        }
    }
    return XR_SUCCESS;
}

XrResult QuadLayers::Update(const std::vector<QuadDesc>& quads, const std::map<int32_t, ExternalTexture>& textures,
                            const XrView& eye, int32_t eyeWidthPx, uint32_t maxQuadLayers,
                            std::vector<const XrCompositionLayerBaseHeader*>& out,
                            std::vector<QuadDesc>& projectionQuads) {
    PollDepthCapture();  // P3.5b: hand a finished capture to Kotlin (never waits)
    glowSubmitted_ = false;
    // Layers whose quad left the scene: free their swapchains.
    std::set<int32_t> ids;
    for (const QuadDesc& quad : quads) ids.insert(quad.id);
    for (auto* map : {&layers_, &rightLayers_}) {
        for (auto it = map->begin(); it != map->end();) {
            if (ids.count(it->first) == 0) {
                XR_LOGI("layer %d%s: removed", it->first, map == &rightLayers_ ? " (right eye)" : "");
                DestroySwapchain(it->second);
                it = map->erase(it);
            } else {
                ++it;
            }
        }
    }

    // Stable storage for this frame's structs (the out pointers point into it); two slots per quad (stereo).
    const size_t slots = quads.size() * 2;
    quadStructs_.assign(slots, XrCompositionLayerQuad{XR_TYPE_COMPOSITION_LAYER_QUAD});
    cylinderStructs_.assign(slots, XrCompositionLayerCylinderKHR{XR_TYPE_COMPOSITION_LAYER_CYLINDER_KHR});
    equirectStructs_.assign(slots, XrCompositionLayerEquirect2KHR{XR_TYPE_COMPOSITION_LAYER_EQUIRECT2_KHR});
    settingsStructs_.assign(slots, XrCompositionLayerSettingsFB{XR_TYPE_COMPOSITION_LAYER_SETTINGS_FB});
    const bool edgeAa = edgeAa_.load();
    const float pixelsPerTangent = PixelsPerTangent(eyeWidthPx, eye.fov.angleLeft, eye.fov.angleRight);
    pixelsPerTangent_ = pixelsPerTangent;  // PQ3
    eyePosition_ = eye.pose.position;
    uint32_t submitted = 0;
    size_t slot = 0;
    bool film = false;  // P7.2

    for (const QuadDesc& quad : quads) {
        // HF17: a solid quad with a content size (laser, cursor) is a small layer of its own; without one it is drawn into
        // the projection layer, which costs a full-size eye buffer and another full-screen layer for the compositor.
        if (quad.content == QuadContent::kSolid && (quad.contentWidth <= 0 || quad.contentHeight <= 0)) {
            // Content changed to solid: its swapchains are no longer used.
            for (auto* map : {&layers_, &rightLayers_}) {
                auto stale = map->find(quad.id);
                if (stale != map->end()) {
                    // HF16: no quad does this on purpose; it means two users of one id (the laser hid the subtitles).
                    if (contentConflictsLogged_.insert(quad.id).second) {
                        XR_LOGW("quad %d: a texture layer was replaced by solid content; is its id used twice?", quad.id);
                    }
                    DestroySwapchain(stale->second);
                    map->erase(stale);
                }
            }
            if (quad.visible) projectionQuads.push_back(quad);
            continue;
        }
        const bool stereo = quad.stereo();
        if (!stereo) {  // back to mono: the right eye's swapchain is no longer used
            auto stale = rightLayers_.find(quad.id);
            if (stale != rightLayers_.end()) {
                XR_LOGI("layer %d: mono again, right-eye swapchain removed", quad.id);
                DestroySwapchain(stale->second);
                rightLayers_.erase(stale);
            }
        }
        Layer& layer = layers_[quad.id];
        layer.id = quad.id;
        layer.stats.id = quad.id;
        layer.stats.visible = quad.visible;
        if (!quad.visible) {  // keep the swapchains, submit nothing
            if (quad.film && !film) {  // P7.2: the glow fades out
                film = true;
                XrResult glowError = XR_SUCCESS;
                const auto* glow = glow_.Frame(quad, false, false, glowError);
                if (XR_FAILED(glowError)) return glowError;
                if (glow != nullptr && submitted < maxQuadLayers) {
                    out.push_back(glow);
                    glowSubmitted_ = true;
                    ++submitted;
                }
            }
            continue;
        }

        const bool perEye = stereo || quad.eyePoses;  // BL21: mono content at another place for each eye
        const uint32_t needed = perEye ? 2 : 1;
        if (submitted + needed > maxQuadLayers) {
            projectionQuads.push_back(quad);
            continue;
        }
        const ExternalTexture* texture = nullptr;
        if (quad.content == QuadContent::kExternalTexture) {
            auto it = textures.find(quad.textureId);
            if (it != textures.end()) texture = &it->second;
        }

        // Mono: eyeSrcRect[0] is the whole frame, so the size is the content size (unchanged P2.0 behaviour).
        XrResult error = XR_SUCCESS;
        BorderedLayer fit;
        const float* leftRect = quad.eyeSrcRect[0];
        const LayerSize leftSize = EyeContentSize(quad.contentWidth, quad.contentHeight, leftRect[2], leftRect[3]);
        const int32_t leftEye = quad.frameSequential != 0 ? 0 : -1;
        Prepared prepared = PrepareLayer(layer, quad, texture, leftRect, leftSize.width, leftSize.height, edgeAa,
                                         /*diagnostics=*/true, fit, error, leftEye, quad.synth() ? 0 : -1);
        if (prepared == Prepared::kError) return error;
        if (prepared == Prepared::kFallback) {
            projectionQuads.push_back(quad);
            continue;
        }
        if (quad.synth() && texture != nullptr && texture->hasFrame) MaybeCaptureDepth(quad, *texture);  // P3.5b
        Layer* right = nullptr;
        BorderedLayer rightFit;
        if (stereo) {
            Layer& r = rightLayers_[quad.id];
            r.id = quad.id;
            r.stats.id = quad.id;
            r.stats.visible = true;
            const float* rightRect = quad.eyeSrcRect[1];
            const LayerSize rightSize =
                    EyeContentSize(quad.contentWidth, quad.contentHeight, rightRect[2], rightRect[3]);
            prepared = PrepareLayer(r, quad, texture, rightRect, rightSize.width, rightSize.height, edgeAa,
                                    /*diagnostics=*/false, rightFit, error,
                                    quad.frameSequential != 0 ? 1 : -1, quad.synth() ? 1 : -1);
            if (prepared == Prepared::kError) return error;
            if (prepared == Prepared::kFallback) {
                projectionQuads.push_back(quad);  // the projection path samples each eye's region itself
                continue;
            }
            right = &r;
        }

        if (quad.film && !film) {  // P7.2: right below the film
            film = true;
            const bool hasFrame = texture != nullptr && texture->hasFrame;
            const auto* glow = glow_.Frame(quad, /*shown=*/!layer.sphere, hasFrame, error);
            if (XR_FAILED(error)) return error;
            if (glow != nullptr && submitted + needed < maxQuadLayers) {
                out.push_back(glow);
                glowSubmitted_ = true;
                ++submitted;
            }
        }
        bool cylinder = false;
        const Layer* leftShown = &layer;
        if (right != nullptr && quad.flattened()) {  // P3.6: one eye's picture for both
            const Layer* reference = RangeReference(quad) == 0 ? &layer : right;
            if (reference->hasImage) leftShown = right = const_cast<Layer*>(reference);
        }
        out.push_back(BuildLayer(slot++, *leftShown, quad, fit, perEye ? XR_EYE_VISIBILITY_LEFT : XR_EYE_VISIBILITY_BOTH,
                                 cylinder));
        ++submitted;
        if (right != nullptr) {
            bool rightCylinder = false;
            out.push_back(BuildLayer(slot++, *right, quad, rightFit, XR_EYE_VISIBILITY_RIGHT, rightCylinder));
            ++submitted;
        } else if (perEye) {
            bool rightCylinder = false;
            out.push_back(BuildLayer(slot++, layer, quad, fit, XR_EYE_VISIBILITY_RIGHT, rightCylinder));
            ++submitted;
        }
        layer.stats.cylinder = cylinder;
        layer.stats.sphere = layer.sphere;
        layer.stats.frames++;

        // Stats: the mono / left-eye layer (the right eye of a stereo quad mirrors it and is not listed).
        const float distance = Distance(eye.pose.position, quad.pose.position);
        layer.stats.width = layer.width;
        layer.stats.height = layer.height;
        layer.stats.mipLevels = layer.mipLevels;
        layer.stats.borderPx = layer.border;
        layer.stats.distanceM = distance;
        layer.stats.rangeGpuMs = quad.ranged() && !quad.flattened() ? range_.gpuMs() : -1.0f;
        // Content texels per eye pixel: the inner region spans the scene quad.
        layer.stats.footprintPx = FootprintPx(quad.width, distance, pixelsPerTangent);
        if (layer.sphere) layer.stats.footprintPx = quad.vrCoverage * pixelsPerTangent;  // at the view's centre
        layer.stats.texelsPerPixel = TexelsPerPixel(fit.inner.width, layer.stats.footprintPx);
        layer.stats.settingsFlags = SettingsFlags(quad.layerFilter);
    }
    if (!film) glow_.Release();  // P7.2

    std::lock_guard<std::mutex> lock(statsMutex_);
    stats_.clear();
    for (const auto& entry : layers_) {
        if (entry.second.swapchain != XR_NULL_HANDLE) stats_.push_back(entry.second.stats);
    }
    return XR_SUCCESS;
}

void QuadLayers::RequestDepthCapture(int32_t textureId, int32_t width, int32_t height, bool restart) {
    std::lock_guard<std::mutex> lock(captureMutex_);
    const bool valid = textureId > 0 && width > 0 && height > 0 && width <= 1024 && height <= 1024;
    captureRequestId_ = valid ? textureId : -1;
    captureRequestWidth_ = width;
    captureRequestHeight_ = height;
    if (restart) {
        captureRestarts_++;
        captureResultId_ = -1;
    }
}

uint64_t QuadLayers::TakeDepthCapture(int32_t textureId, uint64_t lastSeq, std::vector<uint8_t>& out,
                                      int32_t& width, int32_t& height) const {
    std::lock_guard<std::mutex> lock(captureMutex_);
    if (captureSeq_ <= lastSeq || captureResultId_ != textureId || captureResult_.empty()) return 0;
    out = captureResult_;
    width = captureResultWidth_;
    height = captureResultHeight_;
    return captureSeq_;
}

void QuadLayers::MaybeCaptureDepth(const QuadDesc& quad, const ExternalTexture& texture) {
    if (capture_.fence != nullptr || capture_.failed) return;
    int32_t w = 0, h = 0;
    {
        std::lock_guard<std::mutex> lock(captureMutex_);
        if (captureRequestId_ != texture.id) return;
        if (texture.frameCounter == capture_.lastFrame && captureRestarts_ == capture_.restarts) return;
        capture_.restarts = captureRestarts_;
        w = captureRequestWidth_;
        h = captureRequestHeight_;
        captureRequestId_ = -1;  // one-shot
    }
    if (capture_.width != w || capture_.height != h || capture_.texture == 0) {
        if (capture_.texture != 0) glDeleteTextures(1, &capture_.texture);  // immutable storage: new size, new texture
        else Resources().glTextures++;
        glGenTextures(1, &capture_.texture);
        if (capture_.pbo == 0) {
            glGenBuffers(1, &capture_.pbo);
            Resources().glBuffers++;
        }
        // sRGB target when the copy shader outputs linear (sRGB swapchains): the stored bytes are then sRGB-encoded,
        // the same values the model was trained on (8-bit sRGB photos).
        glBindTexture(GL_TEXTURE_2D, capture_.texture);
        glTexStorage2D(GL_TEXTURE_2D, 1, config_.linearOutput ? GL_SRGB8_ALPHA8 : GL_RGBA8, w, h);
        glBindTexture(GL_TEXTURE_2D, 0);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, capture_.pbo);
        glBufferData(GL_PIXEL_PACK_BUFFER, static_cast<GLsizeiptr>(w) * h * 4, nullptr, GL_STREAM_READ);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        capture_.width = w;
        capture_.height = h;
        XR_LOGI("depth capture: %dx%d %s", w, h, config_.linearOutput ? "SRGB8_ALPHA8" : "RGBA8");
    }
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffer_);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, capture_.texture, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
        XR_LOGE("depth capture: framebuffer incomplete, capture disabled");
        capture_.failed = true;
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        return;
    }
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    glViewport(0, 0, w, h);
    QuadDesc plain = quad;  // the model input must not follow a fade or dim of the visible quad
    for (float& c : plain.color) c = 1.0f;
    copy_.DrawFullscreen(plain, &texture, quad.eyeSrcRect[0], -1);  // plain (unwarped) whole frame
    glBindBuffer(GL_PIXEL_PACK_BUFFER, capture_.pbo);
    glPixelStorei(GL_PACK_ALIGNMENT, 4);
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);  // into the PBO: asynchronous
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    capture_.fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    capture_.textureId = texture.id;
    capture_.lastFrame = texture.frameCounter;
}

void QuadLayers::PollDepthCapture() {
    if (capture_.fence == nullptr) return;
    const GLenum status = glClientWaitSync(capture_.fence, 0, 0);  // timeout 0: a query, never a wait
    if (status == GL_TIMEOUT_EXPIRED) return;
    glDeleteSync(capture_.fence);
    capture_.fence = nullptr;
    if (status == GL_WAIT_FAILED) return;
    const int32_t w = capture_.width, h = capture_.height;
    const size_t row = static_cast<size_t>(w) * 4;
    glBindBuffer(GL_PIXEL_PACK_BUFFER, capture_.pbo);
    const auto* mapped = static_cast<const uint8_t*>(
            glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, static_cast<GLsizeiptr>(row * h), GL_MAP_READ_BIT));
    if (mapped != nullptr) {
        std::lock_guard<std::mutex> lock(captureMutex_);
        if (capture_.restarts == captureRestarts_) {  // else it belongs to the worker before
            captureResult_.resize(row * h);
            // GL rows are bottom-up (the copy pass draws the picture upright in GL orientation): flip to top-down.
            for (int32_t y = 0; y < h; y++) std::memcpy(&captureResult_[y * row], mapped + (h - 1 - y) * row, row);
            captureResultId_ = capture_.textureId;
            captureResultWidth_ = w;
            captureResultHeight_ = h;
            captureSeq_++;
        }
        glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
    }
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
}

void QuadLayers::DestroyDepthCapture() {
    if (capture_.fence != nullptr) glDeleteSync(capture_.fence);
    if (capture_.texture != 0) {
        glDeleteTextures(1, &capture_.texture);
        Resources().glTextures--;
    }
    if (capture_.pbo != 0) {
        glDeleteBuffers(1, &capture_.pbo);
        Resources().glBuffers--;
    }
    capture_ = DepthCapture{};
    std::lock_guard<std::mutex> lock(captureMutex_);
    captureRequestId_ = -1;
    captureResultId_ = -1;
    captureResult_.clear();
    captureResult_.shrink_to_fit();
}

void QuadLayers::MaybeSampleYuv(const ExternalTexture& texture) {
    static constexpr uint64_t kSnapshotFrames[] = {30, 90, 240};
    static constexpr int kMaxSnapshots = static_cast<int>(sizeof(kSnapshotFrames) / sizeof(kSnapshotFrames[0]));
    YuvDiag* entry = nullptr;
    {
        std::lock_guard<std::mutex> lock(statsMutex_);  // YuvSamples reads the map from other threads
        entry = &yuvDiag_[texture.id];
        if (!entry->armed || entry->colorGeneration != texture.colorGeneration) {
            // First sample of this texture, or a new colour description (next item): start over and count the frames
            // from here (frameCounter itself is cumulative over the texture's life).
            entry->armed = true;
            entry->colorGeneration = texture.colorGeneration;
            entry->baseFrame = texture.frameCounter;
            entry->snapshots = 0;
            entry->samples.clear();
        }
    }
    YuvDiag& diag = *entry;
    const uint64_t framesSinceArmed = texture.frameCounter - diag.baseFrame;
    if (diag.snapshots >= kMaxSnapshots || framesSinceArmed < kSnapshotFrames[diag.snapshots]) return;
    diag.snapshots++;
    constexpr int n = kYuvDiagGrid;
    if (diagTexture_ == 0) {
        glGenTextures(1, &diagTexture_);
        Resources().glTextures++;
        glBindTexture(GL_TEXTURE_2D, diagTexture_);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, n, n);  // linear (not sRGB): raw values are read back as they are
        glBindTexture(GL_TEXTURE_2D, 0);
    }
    glBindFramebuffer(GL_FRAMEBUFFER, framebuffer_);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, diagTexture_, 0);
    glViewport(0, 0, n, n);
    uint8_t implicitPx[n * n * 4];
    uint8_t yuvPx[n * n * 4];
    copy_.DrawRaw(texture, /*yuvTarget=*/false);
    glReadPixels(0, 0, n, n, GL_RGBA, GL_UNSIGNED_BYTE, implicitPx);
    const bool yuv = copy_.yuvTargetReady();
    if (yuv) {
        copy_.DrawRaw(texture, /*yuvTarget=*/true);
        glReadPixels(0, 0, n, n, GL_RGBA, GL_UNSIGNED_BYTE, yuvPx);
    }
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    std::vector<float> snapshot;
    snapshot.reserve(n * n * 6);
    for (int i = 0; i < n * n; ++i) {
        for (int c = 0; c < 3; ++c) snapshot.push_back(implicitPx[i * 4 + c] / 255.0f);
        for (int c = 0; c < 3; ++c) snapshot.push_back(yuv ? yuvPx[i * 4 + c] / 255.0f : -1.0f);
    }
    // The glReadPixels syncs can cost a missed frame: the probe's missed-frame check excludes these frames (logged here).
    XR_LOGI("texture %d: YUV diagnostic snapshot %d at frame %llu (%llu since armed; GL_EXT_YUV_target %d)", texture.id,
            diag.snapshots, static_cast<unsigned long long>(texture.frameCounter),
            static_cast<unsigned long long>(framesSinceArmed), yuv);
    std::lock_guard<std::mutex> lock(statsMutex_);
    diag.samples.insert(diag.samples.end(), snapshot.begin(), snapshot.end());
}

std::vector<float> QuadLayers::YuvSamples(int32_t textureId) const {
    std::lock_guard<std::mutex> lock(statsMutex_);
    auto it = yuvDiag_.find(textureId);
    return it != yuvDiag_.end() ? it->second.samples : std::vector<float>{};
}

std::vector<LayerStats> QuadLayers::Stats() const {
    std::lock_guard<std::mutex> lock(statsMutex_);
    return stats_;
}

void QuadLayers::LogStats() const {
    for (const LayerStats& s : Stats()) {
        XR_LOGI("layer %d: %dx%d (border %d), %d mips, %.2f texels/eye px (quad %.0f px wide at %.2f m), %llu copies, "
                "%llu frames, %s, settings 0x%x%s",
                s.id, s.width, s.height, s.borderPx, s.mipLevels, s.texelsPerPixel, s.footprintPx, s.distanceM,
                static_cast<unsigned long long>(s.copies), static_cast<unsigned long long>(s.frames),
                s.sphere ? "equirect" : s.cylinder ? "cylinder" : "quad", s.settingsFlags, s.visible ? "" : ", hidden");
    }
}

}  // namespace nuvioxr

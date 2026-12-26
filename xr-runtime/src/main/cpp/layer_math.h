// Pure sizing math for compositor-layer quads (P2.0): swapchain size, mip count and the texel-to-pixel ratio logged
// per layer. Header-only, no GL/OpenXR calls. The Kotlin twin com.nuvio.xr.runtime.math.LayerMath has the same
// formulas and is JVM unit-tested (LayerMathTest); change both together.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace nuvioxr {

struct LayerSize {
    int32_t width = 0;
    int32_t height = 0;
};

// Width used when the content size is unknown (0): enough for 1080p video and UI panels.
constexpr int32_t kDefaultLayerWidth = 1920;

// Number of levels of a full mip chain for a width x height image (1x1 -> 1, 1920x1080 -> 11, 3840x2160 -> 12).
inline int32_t MipLevels(int32_t width, int32_t height) {
    int32_t size = std::max(width, height);
    if (size <= 0) return 1;
    int32_t levels = 1;
    while (size > 1) {
        size >>= 1;
        ++levels;
    }
    return levels;
}

// Swapchain size for a layer showing content of contentWidth x contentHeight pixels on a quad with the given aspect
// (quad width / height, used only when the content size is unknown). The copy pass samples the external texture 1:1
// (OES textures have no mips, so downscaling there would alias), hence native size; only scaled down, keeping the
// aspect ratio, when it exceeds maxWidth x maxHeight (runtime swapchain limits). Never smaller than 1x1.
inline LayerSize FitLayerSize(int32_t contentWidth, int32_t contentHeight, float quadAspect, int32_t maxWidth,
                              int32_t maxHeight) {
    double w = contentWidth;
    double h = contentHeight;
    if (contentWidth <= 0 || contentHeight <= 0) {
        const double aspect = quadAspect > 0.0f && std::isfinite(quadAspect) ? quadAspect : 16.0 / 9.0;
        w = kDefaultLayerWidth;
        h = kDefaultLayerWidth / aspect;
    }
    double scale = 1.0;
    if (maxWidth > 0 && w > maxWidth) scale = std::min(scale, maxWidth / w);
    if (maxHeight > 0 && h > maxHeight) scale = std::min(scale, maxHeight / h);
    LayerSize out;
    out.width = std::max<int32_t>(1, static_cast<int32_t>(std::lround(w * scale)));
    out.height = std::max<int32_t>(1, static_cast<int32_t>(std::lround(h * scale)));
    if (maxWidth > 0) out.width = std::min(out.width, maxWidth);
    if (maxHeight > 0) out.height = std::min(out.height, maxHeight);
    return out;
}

// P3.1 stereo: pixel size of one eye's region (uScale x vScale of the frame) of a contentWidth x contentHeight frame,
// i.e. the per-eye layer's content size (copied 1:1). Unknown (<= 0) sizes stay 0. Kotlin twin:
// StereoMath.eyeContentSize (StereoMathTest).
inline LayerSize EyeContentSize(int32_t contentWidth, int32_t contentHeight, float uScale, float vScale) {
    if (contentWidth <= 0 || contentHeight <= 0) return {};
    LayerSize out;
    out.width = std::max<int32_t>(1, static_cast<int32_t>(std::lround(contentWidth * static_cast<double>(uScale))));
    out.height = std::max<int32_t>(1, static_cast<int32_t>(std::lround(contentHeight * static_cast<double>(vScale))));
    return out;
}

// P2.0a edge anti-aliasing: every layer swapchain gets a transparent (RGBA 0, premultiplied) border of this many texels
// on each side; the content is copied into the inner rectangle and the quad layer is enlarged by the same amount so the
// visible content keeps its exact size. The compositor then filters the quad edge (blend by texture alpha) instead of
// rasterising it hard. The outermost texel of mip level k covers 2^k texels, so a 16 texel border is fully transparent
// through mip 4 (16:1 minification), and LayerMipLevels ends the chain there. HF12: with 4 texels and a full chain,
// Quest's compositor sampled a coarse, partly opaque level along the outermost pixels of the layer: a thin broken line
// around the picture, just outside it, that crawled with every head movement. Costs 32 texels of 1920 (1.7 %).
// Kotlin twin: LayerMath.EDGE_BORDER_PX.
constexpr int32_t kEdgeBorderPx = 16;

// Number of mip levels (from level 0) whose outermost texel is fully inside a border of borderPx texels.
inline int32_t TransparentMipLevels(int32_t borderPx) {
    int32_t levels = 0;
    while (borderPx > 0 && (borderPx >> levels) >= 1) ++levels;
    return levels;
}

// Mip levels of a layer swapchain: the full chain, or with a border only the levels whose outermost texel is fully
// transparent (HF12), so no level can put picture colour on the layer's rim. Kotlin twin: LayerMath.layerMipLevels.
inline int32_t LayerMipLevels(int32_t width, int32_t height, int32_t borderPx) {
    const int32_t full = MipLevels(width, height);
    return borderPx > 0 ? std::min(full, TransparentMipLevels(borderPx)) : full;
}

// P2.12: the pointer's shapes (SolidShape) fade out by themselves this many texels before the edge, so their layers need no
// border: kEdgeBorderPx around a cursor of 16 texels made its layer nine times as large as the cursor.
constexpr int32_t kSolidShapeRimPx = 2;

// Layout of a layer swapchain with a transparent border (see kEdgeBorderPx). inner = content region in texels, total =
// swapchain size, border = texels per side actually used (0 if the swapchain limits leave no room). scaleX/scaleY
// enlarge the quad layer's size over the scene quad's so the inner region spans exactly the scene quad.
struct BorderedLayer {
    LayerSize inner;
    LayerSize total;
    int32_t border = 0;
    float scaleX = 1.0f;
    float scaleY = 1.0f;
};

// Like FitLayerSize but reserving borderPx texels on every side inside maxWidth x maxHeight. With borderPx <= 0, or
// limits too small to hold the border plus at least one content texel, the border is dropped (same result as
// FitLayerSize).
inline BorderedLayer FitBorderedLayer(int32_t contentWidth, int32_t contentHeight, float quadAspect, int32_t maxWidth,
                                      int32_t maxHeight, int32_t borderPx) {
    BorderedLayer out;
    const int32_t border = std::max<int32_t>(0, borderPx);
    const bool fits = (maxWidth <= 0 || maxWidth > 2 * border) && (maxHeight <= 0 || maxHeight > 2 * border);
    out.border = fits ? border : 0;
    out.inner = FitLayerSize(contentWidth, contentHeight, quadAspect, maxWidth > 0 ? maxWidth - 2 * out.border : 0,
                             maxHeight > 0 ? maxHeight - 2 * out.border : 0);
    out.total = {out.inner.width + 2 * out.border, out.inner.height + 2 * out.border};
    out.scaleX = static_cast<float>(out.total.width) / static_cast<float>(out.inner.width);
    out.scaleY = static_cast<float>(out.total.height) / static_cast<float>(out.inner.height);
    return out;
}

// HF17: largest picture of a flat or curved video layer (per eye; since HF22 also of 2D video, where a 3840x2160 layer cost
// the compositor 8 ms per frame instead of 4 and made it drop frames). Each source picture is copied and mip-mapped once per eye, and at
// 3840x2160 those two passes alone took about a third of a Quest 2's GPU time at 24 pictures/s; its screen has 1832 eye
// pixels, and the theater screen usually covers about 1300 of them. Kotlin twin: LayerMath.VIDEO_LAYER_WIDTH / _HEIGHT.
constexpr int32_t kVideoLayerWidth = 2560;
constexpr int32_t kVideoLayerHeight = 1440;

// Swapchain limits for one eye's layer of video: the caps above when the eye's picture is larger in both directions
// (half-width or half-height eyes keep all their texels), else the runtime's own limits. Kotlin twin:
// LayerMath.videoLayerLimit.
inline LayerSize VideoLayerLimit(int32_t contentWidth, int32_t contentHeight, int32_t maxWidth, int32_t maxHeight,
                                int32_t borderPx) {
    if (contentWidth <= kVideoLayerWidth || contentHeight <= kVideoLayerHeight) return {maxWidth, maxHeight};
    const int32_t border = 2 * std::max<int32_t>(0, borderPx);
    LayerSize out{kVideoLayerWidth + border, kVideoLayerHeight + border};
    if (maxWidth > 0) out.width = std::min(out.width, maxWidth);
    if (maxHeight > 0) out.height = std::min(out.height, maxHeight);
    return out;
}

// P5.1 VR projections (D88): values of QuadDesc::vrKind. Kotlin twin: VrProjection.nativeValue.
enum class VrKind : int32_t {
    kNone = 0,
    kErp360 = 1,
    kErp180 = 2,
    kFisheye = 4,
    kCube3x2 = 5,
    kCube6x1 = 6,
    kEac = 7,
};

constexpr float kPi = 3.14159265358979f;
// Widest sphere picture per degree: 6144 px around, 3072 for 180 degrees, a little under Quest 2's ~20 px per degree;
// a larger one costs memory (3 images per eye) and copy time without showing more. Kotlin twin:
// VrProjectionMath.MAX_PX_PER_DEG.
constexpr float kSpherePxPerDeg = 6144.0f / 360.0f;

// Size of the equirectangular picture for one eye's width x height source: the source's own texels per degree, capped.
// coverageRad = its horizontal angle, fovRad = the fisheye's field of view. Kotlin twin: VrProjectionMath.layerSize.
inline LayerSize SphereLayerSize(VrKind kind, int32_t width, int32_t height, float coverageRad, float fovRad) {
    if (width <= 0 || height <= 0) return {};
    float w = static_cast<float>(width);
    float h = static_cast<float>(height);
    if (kind == VrKind::kFisheye) {
        h = h * kPi / fovRad;
    } else if (kind == VrKind::kCube3x2 || kind == VrKind::kEac) {
        w = w * 4.0f / 3.0f;
    } else if (kind == VrKind::kCube6x1) {
        w = w * 4.0f / 6.0f;
        h = h * 2.0f;
    }
    const float scaleW = std::min(1.0f, coverageRad * 180.0f / kPi * kSpherePxPerDeg / w);
    const float scaleH = std::min(1.0f, 180.0f * kSpherePxPerDeg / h);
    LayerSize out;
    out.width = std::max<int32_t>(1, static_cast<int32_t>(std::lround(w * scaleW)));
    out.height = std::max<int32_t>(1, static_cast<int32_t>(std::lround(h * scaleH)));
    return out;
}

// BL54: a stereo sphere keeps two of these pictures' swapchains; at most as many texels per eye as 4096x2048 (a
// 5760x5760 top-bottom video left 34 MB of memory free). Aspect kept; a smaller picture is unchanged, so VR180 up to
// 5760x2880 and 360 up to 3840x3840 are as before. Kotlin twin: VrProjectionMath.layerSize(stereo = true).
constexpr int64_t kMaxStereoSpherePixels = 4096 * 2048;

inline LayerSize LimitStereoSphere(LayerSize size) {
    const int64_t pixels = static_cast<int64_t>(size.width) * size.height;
    if (pixels <= kMaxStereoSpherePixels) return size;
    const float scale = std::sqrt(static_cast<float>(kMaxStereoSpherePixels) / static_cast<float>(pixels));
    LayerSize out;
    out.width = std::max<int32_t>(1, static_cast<int32_t>(std::lround(size.width * scale)));
    out.height = std::max<int32_t>(1, static_cast<int32_t>(std::lround(size.height * scale)));
    return out;
}

// Layer picture of a sphere: transparent border columns at the left and right edge of a picture that does not go all the
// way round (P2.0a edge filtering), none at the poles and none at the +-180 degree seam. scaleX enlarges the layer's
// horizontal angle over the border.
inline BorderedLayer FitSphereLayer(LayerSize size, float coverageRad, int32_t maxWidth, int32_t maxHeight,
                                    int32_t borderPx) {
    BorderedLayer out;
    out.border = coverageRad < 2.0f * kPi - 0.01f ? std::max<int32_t>(0, borderPx) : 0;
    out.inner.width = maxWidth > 0 ? std::min(size.width, maxWidth - 2 * out.border) : size.width;
    out.inner.height = maxHeight > 0 ? std::min(size.height, maxHeight) : size.height;
    out.total = {out.inner.width + 2 * out.border, out.inner.height};
    out.scaleX = static_cast<float>(out.total.width) / static_cast<float>(out.inner.width);
    return out;
}

// Layer blending (P2.0a, P2.4). Opaque content without a border: no blend flags. Content alpha below 1 (translucent
// colour): straight alpha (SOURCE_ALPHA | UNPREMULTIPLIED). A P2.0a edge border or a texture with its own
// premultiplied alpha (UI panel, QuadDesc::textureAlpha): SOURCE_ALPHA, premultiplied. Texture alpha wins over a
// translucent colour (the shader multiplies the colour alpha into the premultiplied output).
// Kotlin twin: LayerMath.layerBlend (LayerMathTest).
constexpr int32_t kLayerBlendOpaque = 0;
constexpr int32_t kLayerBlendPremultiplied = 1;
constexpr int32_t kLayerBlendStraight = 2;

inline int32_t LayerBlendMode(bool textureAlpha, float colorAlpha, int32_t borderPx) {
    if (textureAlpha) return kLayerBlendPremultiplied;
    if (colorAlpha < 1.0f) return kLayerBlendStraight;
    return borderPx > 0 ? kLayerBlendPremultiplied : kLayerBlendOpaque;
}

// P2.3 cylinder layer of a curved screen surface: width = arc length, height along the axis, radius > 0, and the
// P2.0a border scale (BorderedLayer scaleX/scaleY). The layer covers the content arc plus the border:
// centralAngle = width / radius * scaleX, aspectRatio = width * scaleX / (height * scaleY), so the runtime's height
// radius * centralAngle / aspectRatio = height * scaleY. Kotlin twin: RigSurface.cylinderLayerFor (ScreenRigTest).
struct CylinderLayerParams {
    float radius = 0.0f;
    float centralAngle = 0.0f;
    float aspectRatio = 0.0f;
};

inline CylinderLayerParams CylinderLayerFor(float width, float height, float radius, float scaleX, float scaleY) {
    CylinderLayerParams out;
    if (radius <= 0.0f || height <= 0.0f) return out;
    out.radius = radius;
    out.centralAngle = width / radius * scaleX;
    out.aspectRatio = width * scaleX / (height * scaleY);
    return out;
}

// Pose of a cylinder layer for a section whose front centre is `pose` (facing +Z): same orientation, moved by radius
// along the pose's +Z to the axis (the runtime centres the visible arc on the pose's -Z).
inline void CylinderCenter(const float position[3], const float orientation[4], float radius, float out[3]) {
    // Rotate (0, 0, radius) by the unit quaternion (x, y, z, w).
    const float x = orientation[0], y = orientation[1], z = orientation[2], w = orientation[3];
    out[0] = position[0] + radius * 2.0f * (x * z + w * y);
    out[1] = position[1] + radius * 2.0f * (y * z - w * x);
    out[2] = position[2] + radius * (1.0f - 2.0f * (x * x + y * y));
}

// Eye-image pixels per unit of view-space tangent at the centre of a view: image width over the tangent span of its
// field of view (tan(angleRight) - tan(angleLeft)). Quest 2 (1440 px wide eye buffer): ~650.
inline float PixelsPerTangent(int32_t imageWidthPx, float angleLeftRad, float angleRightRad) {
    const float span = std::tan(angleRightRad) - std::tan(angleLeftRad);
    return span > 0.0f ? static_cast<float>(imageWidthPx) / span : 0.0f;
}

// Approximate on-screen width in eye pixels of a quad quadWidthM wide seen from distanceM (to its centre), roughly
// facing the viewer near the view centre: tangent span quadWidth / distance times pixelsPerTangent.
inline float FootprintPx(float quadWidthM, float distanceM, float pixelsPerTangent) {
    return distanceM > 1e-4f ? quadWidthM / distanceM * pixelsPerTangent : 0.0f;
}

// Texels of the layer's top mip level per eye pixel across the quad (> 1: minified, the compositor needs mips /
// super-sampling; < 1: magnified). 0 when the footprint is unknown.
inline float TexelsPerPixel(int32_t textureWidthPx, float footprintPx) {
    return footprintPx > 0.0f ? static_cast<float>(textureWidthPx) / footprintPx : 0.0f;
}

// PQ3 picture sharpness (D115); native only (no Kotlin twin), tried out with xr-scripts/sharppreview. The headset's screen has
// more pixels per degree in its middle than the eye buffer: Quest 2 about 1146 per unit of tangent against 655. The layers are
// sampled for the screen, so this is what counts for them.
constexpr float kDisplayPerEyePixel = 1.75f;

// Texels per pixel of the headset's screen, for texels that span sizeM metres at distanceM. 0 = unknown.
inline float TexelsPerDisplayPixel(int32_t texels, float sizeM, float distanceM, float pixelsPerTangent) {
    return TexelsPerPixel(texels, FootprintPx(sizeM, distanceM, pixelsPerTangent) * kDisplayPerEyePixel);
}

// Whether a sharpened film's layer keeps its mip levels. The compositor takes four samples per pixel (super-sampling), which
// covers about three texels in each direction without gaps, and it takes the smaller pictures only from about two texels on: on
// Quest 2 a 1080p film looks the same with and without them, a 4K one is a little sharper without. So they are not made then,
// which saves their time. Farther or smaller pictures need them. has = what the layer has now.
inline bool SharpLayerKeepsMips(float texelsPerPixel, bool has) { return texelsPerPixel > (has ? 3.1f : 3.4f); }

// Distance in source texels between a texel and the neighbours that the sharpening compares it with.
inline float SharpenStep(float sourceTexelsPerPixel) { return std::min(std::max(0.75f * sourceTexelsPerPixel, 1.0f), 4.0f); }

}  // namespace nuvioxr

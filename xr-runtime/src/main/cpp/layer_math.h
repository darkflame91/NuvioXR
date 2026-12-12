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

}  // namespace nuvioxr

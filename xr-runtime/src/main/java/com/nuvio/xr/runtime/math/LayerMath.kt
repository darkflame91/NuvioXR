package com.nuvio.xr.runtime.math

import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * Sizing math of the compositor-layer path (P2.0). Twin of the native `layer_math.h` (same formulas, used by
 * `quad_layers.cpp`); this copy is what the JVM tests check, so change both together.
 */
object LayerMath {
    /** Width used when the content size is unknown. */
    const val DEFAULT_LAYER_WIDTH = 1920

    data class Size(val width: Int, val height: Int)

    /** Levels of a full mip chain (1x1 → 1, 1920x1080 → 11, 3840x2160 → 12). */
    fun mipLevels(width: Int, height: Int): Int {
        var size = max(width, height)
        if (size <= 0) return 1
        var levels = 1
        while (size > 1) {
            size = size shr 1
            levels++
        }
        return levels
    }

    /**
     * Swapchain size for content of [contentWidth] x [contentHeight] px: native size (the copy pass samples the OES
     * texture 1:1, since it has no mips), scaled down keeping the aspect only past [maxWidth] x [maxHeight] (0 = no
     * limit). Unknown content (≤ 0): [DEFAULT_LAYER_WIDTH] wide at [quadAspect] (16:9 if that is not positive).
     */
    fun fitLayerSize(contentWidth: Int, contentHeight: Int, quadAspect: Float, maxWidth: Int, maxHeight: Int): Size {
        var w = contentWidth.toDouble()
        var h = contentHeight.toDouble()
        if (contentWidth <= 0 || contentHeight <= 0) {
            val aspect = if (quadAspect > 0f && quadAspect.isFinite()) quadAspect.toDouble() else 16.0 / 9.0
            w = DEFAULT_LAYER_WIDTH.toDouble()
            h = DEFAULT_LAYER_WIDTH / aspect
        }
        var scale = 1.0
        if (maxWidth > 0 && w > maxWidth) scale = min(scale, maxWidth / w)
        if (maxHeight > 0 && h > maxHeight) scale = min(scale, maxHeight / h)
        var outW = max(1, Math.round(w * scale).toInt())
        var outH = max(1, Math.round(h * scale).toInt())
        if (maxWidth > 0) outW = min(outW, maxWidth)
        if (maxHeight > 0) outH = min(outH, maxHeight)
        return Size(outW, outH)
    }

    /** Eye-image pixels per unit of view-space tangent at the view centre (image width / tangent span of the FOV). */
    fun pixelsPerTangent(imageWidthPx: Int, angleLeftRad: Float, angleRightRad: Float): Float {
        val span = tan(angleRightRad) - tan(angleLeftRad)
        return if (span > 0f) imageWidthPx / span else 0f
    }

    /** Approximate width in eye pixels of a quad [quadWidthM] wide seen from [distanceM] (to its centre), near the view centre. */
    fun footprintPx(quadWidthM: Float, distanceM: Float, pixelsPerTangent: Float): Float =
        if (distanceM > 1e-4f) quadWidthM / distanceM * pixelsPerTangent else 0f

    /** Top-mip texels per eye pixel across the quad (> 1 minified, < 1 magnified); 0 when the footprint is unknown. */
    fun texelsPerPixel(textureWidthPx: Int, footprintPx: Float): Float =
        if (footprintPx > 0f) textureWidthPx / footprintPx else 0f
}

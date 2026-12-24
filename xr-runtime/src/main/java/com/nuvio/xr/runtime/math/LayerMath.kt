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

    /**
     * P2.0a edge anti-aliasing: transparent (RGBA 0, premultiplied) border in texels on each side of a layer swapchain.
     * The content goes into the inner rectangle and the quad layer grows by the same amount, so the compositor filters
     * the quad edge. 16 texels keep the outermost texel fully transparent through mip 4 (16:1 minification), where
     * [layerMipLevels] ends the chain. HF12: with 4 texels and a full chain the compositor drew a thin broken line
     * around the picture (a coarse, partly opaque level on the layer's rim). Costs 32 texels of 1920 (1.7 %).
     */
    const val EDGE_BORDER_PX = 16

    /** Mip levels (from level 0) whose outermost texel lies fully inside a border of [borderPx] texels. */
    fun transparentMipLevels(borderPx: Int): Int {
        var levels = 0
        while (borderPx > 0 && (borderPx shr levels) >= 1) levels++
        return levels
    }

    /** Mip levels of a layer swapchain: with a border only those whose outermost texel is fully transparent (HF12). */
    fun layerMipLevels(width: Int, height: Int, borderPx: Int): Int {
        val full = mipLevels(width, height)
        return if (borderPx > 0) min(full, transparentMipLevels(borderPx)) else full
    }

    /**
     * Layer swapchain with a transparent border: [inner] = content region, [total] = swapchain size, [border] = texels
     * per side actually used (0 when the limits leave no room), [scaleX]/[scaleY] = factors that enlarge the quad layer
     * over the scene quad so [inner] spans exactly the scene quad.
     */
    data class BorderedLayer(val inner: Size, val total: Size, val border: Int, val scaleX: Float, val scaleY: Float)

    /**
     * [fitLayerSize] with [borderPx] texels reserved on every side inside [maxWidth] x [maxHeight]. A border of 0 or
     * limits too small for the border plus one content texel give no border (same size as [fitLayerSize]).
     */
    fun fitBorderedLayer(
        contentWidth: Int, contentHeight: Int, quadAspect: Float, maxWidth: Int, maxHeight: Int, borderPx: Int,
    ): BorderedLayer {
        val wanted = max(0, borderPx)
        val fits = (maxWidth <= 0 || maxWidth > 2 * wanted) && (maxHeight <= 0 || maxHeight > 2 * wanted)
        val border = if (fits) wanted else 0
        val inner = fitLayerSize(
            contentWidth, contentHeight, quadAspect,
            if (maxWidth > 0) maxWidth - 2 * border else 0,
            if (maxHeight > 0) maxHeight - 2 * border else 0,
        )
        val total = Size(inner.width + 2 * border, inner.height + 2 * border)
        return BorderedLayer(
            inner, total, border,
            total.width.toFloat() / inner.width, total.height.toFloat() / inner.height,
        )
    }

    /** HF17, HF22: largest picture (per eye) of flat and curved video layers (see `kVideoLayerWidth` in layer_math.h for the reasons). */
    const val VIDEO_LAYER_WIDTH = 2560
    const val VIDEO_LAYER_HEIGHT = 1440

    /**
     * Swapchain limits for one eye's layer of video: [VIDEO_LAYER_WIDTH] x [VIDEO_LAYER_HEIGHT] plus the border when the
     * eye's picture is larger in both directions (half-width or half-height eyes keep all their texels), else
     * [maxWidth] x [maxHeight].
     */
    fun videoLayerLimit(contentWidth: Int, contentHeight: Int, maxWidth: Int, maxHeight: Int, borderPx: Int): Size {
        if (contentWidth <= VIDEO_LAYER_WIDTH || contentHeight <= VIDEO_LAYER_HEIGHT) return Size(maxWidth, maxHeight)
        val border = 2 * max(0, borderPx)
        val w = VIDEO_LAYER_WIDTH + border
        val h = VIDEO_LAYER_HEIGHT + border
        return Size(if (maxWidth > 0) min(w, maxWidth) else w, if (maxHeight > 0) min(h, maxHeight) else h)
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

    /** How a compositor layer blends (P2.0a, P2.4); twin of `LayerBlendMode` in `layer_math.h`. */
    enum class LayerBlend { OPAQUE, PREMULTIPLIED, STRAIGHT }

    /**
     * Twin of `LayerBlendMode` (layer_math.h): a texture with its own premultiplied alpha (UI panel,
     * [com.nuvio.xr.runtime.XrQuad.textureAlpha]) → PREMULTIPLIED; colour alpha < 1 → STRAIGHT; else an edge border →
     * PREMULTIPLIED (P2.0a), none → OPAQUE.
     */
    fun layerBlend(textureAlpha: Boolean, colorAlpha: Float, borderPx: Int): LayerBlend = when {
        textureAlpha -> LayerBlend.PREMULTIPLIED
        colorAlpha < 1f -> LayerBlend.STRAIGHT
        borderPx > 0 -> LayerBlend.PREMULTIPLIED
        else -> LayerBlend.OPAQUE
    }
}

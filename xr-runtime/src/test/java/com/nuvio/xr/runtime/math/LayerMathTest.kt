package com.nuvio.xr.runtime.math

import kotlin.math.atan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LayerMathTest {

    @Test
    fun `mip levels cover the full chain`() {
        assertEquals(1, LayerMath.mipLevels(1, 1))
        assertEquals(1, LayerMath.mipLevels(0, 0))
        assertEquals(2, LayerMath.mipLevels(2, 1))
        assertEquals(11, LayerMath.mipLevels(1920, 1080))
        assertEquals(11, LayerMath.mipLevels(1280, 720))
        assertEquals(12, LayerMath.mipLevels(3840, 2160))
        assertEquals(12, LayerMath.mipLevels(2048, 1))
        assertEquals(13, LayerMath.mipLevels(4096, 4096))
    }

    @Test
    fun `layer keeps the content resolution within the limits`() {
        assertEquals(LayerMath.Size(1920, 1080), LayerMath.fitLayerSize(1920, 1080, 16f / 9f, 4096, 4096))
        assertEquals(LayerMath.Size(3840, 2160), LayerMath.fitLayerSize(3840, 2160, 16f / 9f, 4096, 4096))
        assertEquals(LayerMath.Size(1280, 720), LayerMath.fitLayerSize(1280, 720, 1f, 0, 0))
    }

    @Test
    fun `oversized content is scaled down keeping the aspect`() {
        // 8K 2:1 into a 4096 limit.
        assertEquals(LayerMath.Size(4096, 2048), LayerMath.fitLayerSize(7680, 3840, 2f, 4096, 4096))
        // Tall content limited by the height.
        assertEquals(LayerMath.Size(1024, 2048), LayerMath.fitLayerSize(2048, 4096, 0.5f, 4096, 2048))
    }

    @Test
    fun `unknown content size uses the default width at the quad aspect`() {
        assertEquals(LayerMath.Size(1920, 1080), LayerMath.fitLayerSize(0, 0, 2.4f / 1.35f, 4096, 4096))
        assertEquals(LayerMath.Size(1920, 1920), LayerMath.fitLayerSize(0, 720, 1f, 4096, 4096))
        // Non-positive aspect falls back to 16:9.
        assertEquals(LayerMath.Size(1920, 1080), LayerMath.fitLayerSize(0, 0, 0f, 0, 0))
        assertEquals(LayerMath.Size(1920, 1080), LayerMath.fitLayerSize(0, 0, Float.NaN, 0, 0))
    }

    @Test
    fun `size is never below one pixel`() {
        assertEquals(LayerMath.Size(1, 1), LayerMath.fitLayerSize(1, 1, 1f, 4096, 4096))
        assertEquals(LayerMath.Size(4096, 1), LayerMath.fitLayerSize(100_000, 1, 1f, 4096, 4096))
    }

    @Test
    fun `border keeps the content size and enlarges the layer`() {
        val b = LayerMath.fitBorderedLayer(1920, 1080, 16f / 9f, 4096, 4096, 4)
        assertEquals(LayerMath.Size(1920, 1080), b.inner)
        assertEquals(LayerMath.Size(1928, 1088), b.total)
        assertEquals(4, b.border)
        assertEquals(1928f / 1920f, b.scaleX)
        assertEquals(1088f / 1080f, b.scaleY)
        // The inner region spans exactly the scene quad: layer size * inner / total = scene size.
        assertEquals(2.4f, 2.4f * b.scaleX * b.inner.width / b.total.width, 1e-5f)
        assertEquals(1.35f, 1.35f * b.scaleY * b.inner.height / b.total.height, 1e-5f)
        val uhd = LayerMath.fitBorderedLayer(3840, 2160, 16f / 9f, 4096, 4096, 4)
        assertEquals(LayerMath.Size(3840, 2160), uhd.inner)
        assertEquals(LayerMath.Size(3848, 2168), uhd.total)
    }

    @Test
    fun `border fits inside the swapchain limits by shrinking the content`() {
        // 8K 2:1 into a 4096 limit: content scaled to 4088 so that content + border fits.
        val b = LayerMath.fitBorderedLayer(7680, 3840, 2f, 4096, 4096, 4)
        assertEquals(LayerMath.Size(4088, 2044), b.inner)
        assertEquals(LayerMath.Size(4096, 2052), b.total)
        assertTrue(b.total.width <= 4096 && b.total.height <= 4096)
    }

    @Test
    fun `no border when disabled or when the limits leave no room`() {
        val off = LayerMath.fitBorderedLayer(1920, 1080, 1f, 4096, 4096, 0)
        assertEquals(LayerMath.fitLayerSize(1920, 1080, 1f, 4096, 4096), off.total)
        assertEquals(0, off.border)
        assertEquals(1f, off.scaleX)
        assertEquals(1f, off.scaleY)
        assertEquals(0, LayerMath.fitBorderedLayer(1920, 1080, 1f, 8, 8, 4).border)
        assertEquals(0, LayerMath.fitBorderedLayer(1920, 1080, 1f, 4096, 8, 4).border)
        assertEquals(1, LayerMath.fitBorderedLayer(1920, 1080, 1f, 9, 9, 4).inner.width)
        // Unknown content size: border added to the default width.
        val unknown = LayerMath.fitBorderedLayer(0, 0, 16f / 9f, 4096, 4096, 4)
        assertEquals(LayerMath.Size(1920, 1080), unknown.inner)
        assertEquals(LayerMath.Size(1928, 1088), unknown.total)
        // Negative border is treated as none.
        assertEquals(0, LayerMath.fitBorderedLayer(100, 100, 1f, 0, 0, -3).border)
    }

    @Test
    fun `border stays transparent through the coarsest mip that has a full texel in it`() {
        assertEquals(0, LayerMath.transparentMipLevels(0))
        assertEquals(1, LayerMath.transparentMipLevels(1))
        assertEquals(2, LayerMath.transparentMipLevels(2))
        assertEquals(3, LayerMath.transparentMipLevels(4))  // mips 0, 1, 2 (4:1 minification)
        assertEquals(3, LayerMath.transparentMipLevels(7))
        assertEquals(4, LayerMath.transparentMipLevels(8))
        // Mips for the 3-6x video minification measured on Quest 2 at 2-3 m, with room for a smaller or farther screen.
        assertEquals(5, LayerMath.transparentMipLevels(LayerMath.EDGE_BORDER_PX))
    }

    @Test
    fun `no mip level of a bordered layer has picture colour in its outermost texel`() {
        val border = LayerMath.EDGE_BORDER_PX
        for ((w, h) in listOf(1920 to 1080, 960 to 1080, 1920 to 540, 3840 to 2160, 1280 to 720, 40 to 20)) {
            val levels = LayerMath.layerMipLevels(w + 2 * border, h + 2 * border, border)
            assertTrue(1 shl (levels - 1) <= border, "${w}x$h: $levels levels")
        }
        assertEquals(5, LayerMath.layerMipLevels(1952, 1112, border))
        assertEquals(11, LayerMath.layerMipLevels(1920, 1080, 0))  // no border (A/B switch): the full chain
    }

    @Test
    fun `pixels per tangent is the image width over the tangent span`() {
        // Symmetric ±45°: span 2 → 1440 / 2.
        val half = atan(1.0).toFloat()
        assertEquals(720f, LayerMath.pixelsPerTangent(1440, -half, half), 1e-2f)
        // Degenerate FOV.
        assertEquals(0f, LayerMath.pixelsPerTangent(1440, 0.3f, 0.3f))
    }

    @Test
    fun `probe b geometry gives the analysed texel ratios`() {
        // JOURNAL 2026-12-12 analysis: 2.4 m quad at 2.5 m ≈ 630 eye px on Quest 2 → 1080p ≈ 3.0, 4K ≈ 6.1.
        val ppt = 630f / (2.4f / 2.5f)
        val footprint = LayerMath.footprintPx(2.4f, 2.5f, ppt)
        assertEquals(630f, footprint, 1e-2f)
        assertEquals(3.05f, LayerMath.texelsPerPixel(1920, footprint), 0.01f)
        assertEquals(6.10f, LayerMath.texelsPerPixel(3840, footprint), 0.01f)
        // Probe d panel: 1.6 m at 1.5 m, 1280 px wide → ≈ 1.8 (minified, mips + super-sampling help).
        val panel = LayerMath.footprintPx(1.6f, 1.5f, ppt)
        assertEquals(1.83f, LayerMath.texelsPerPixel(1280, panel), 0.01f)
    }

    @Test
    fun `footprint and ratio are zero when undefined`() {
        assertEquals(0f, LayerMath.footprintPx(1f, 0f, 650f))
        assertEquals(0f, LayerMath.texelsPerPixel(1920, 0f))
        // Closer quads cover more pixels: half the distance, twice the footprint, half the ratio.
        val far = LayerMath.footprintPx(1f, 2f, 650f)
        val near = LayerMath.footprintPx(1f, 1f, 650f)
        assertEquals(2f * far, near, 1e-3f)
        assertEquals(LayerMath.texelsPerPixel(1920, far) / 2f, LayerMath.texelsPerPixel(1920, near), 1e-3f)
    }

    @Test
    fun `layer blend mode matches layer_math_h`() {
        // Transcribes LayerBlendMode in layer_math.h (P2.0a border, P2.4 texture alpha).
        assertEquals(LayerMath.LayerBlend.OPAQUE, LayerMath.layerBlend(false, 1f, 0))
        assertEquals(LayerMath.LayerBlend.PREMULTIPLIED, LayerMath.layerBlend(false, 1f, LayerMath.EDGE_BORDER_PX))
        assertEquals(LayerMath.LayerBlend.STRAIGHT, LayerMath.layerBlend(false, 0.5f, 0))
        assertEquals(LayerMath.LayerBlend.STRAIGHT, LayerMath.layerBlend(false, 0.5f, LayerMath.EDGE_BORDER_PX))
        // A panel with its own (premultiplied) alpha always blends premultiplied, even with a translucent colour.
        assertEquals(LayerMath.LayerBlend.PREMULTIPLIED, LayerMath.layerBlend(true, 1f, 0))
        assertEquals(LayerMath.LayerBlend.PREMULTIPLIED, LayerMath.layerBlend(true, 0.5f, LayerMath.EDGE_BORDER_PX))
    }

    @Test
    fun videoLayersAreCappedOnlyWhenLargerInBothDirections() {
        fun eye(w: Int, h: Int): LayerMath.BorderedLayer {
            val limit = LayerMath.videoLayerLimit(w, h, 4096, 4096, LayerMath.EDGE_BORDER_PX)
            return LayerMath.fitBorderedLayer(w, h, 16f / 9f, limit.width, limit.height, LayerMath.EDGE_BORDER_PX)
        }
        assertEquals(LayerMath.Size(2560, 1440), eye(3840, 2160).inner)
        assertEquals(LayerMath.Size(2592, 1472), eye(3840, 2160).total)
        assertEquals(LayerMath.Size(2560, 1067), eye(3840, 1600).inner)
        assertEquals(LayerMath.Size(1920, 2160), eye(1920, 2160).inner)  // half side by side
        assertEquals(LayerMath.Size(3840, 1080), eye(3840, 1080).inner)  // half top and bottom
        assertEquals(LayerMath.Size(1920, 1080), eye(1920, 1080).inner)
        assertEquals(LayerMath.Size(2048, 1472), LayerMath.videoLayerLimit(3840, 2160, 2048, 2048, 16))
        assertEquals(LayerMath.Size(2592, 1472), LayerMath.videoLayerLimit(3840, 2160, 0, 0, 16))
    }
}

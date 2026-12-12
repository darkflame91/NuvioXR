package com.nuvio.xr.runtime.math

import kotlin.math.atan
import kotlin.test.Test
import kotlin.test.assertEquals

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
}

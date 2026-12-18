package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class XrLayerStatsTest {

    @Test
    fun `parses the native layout`() {
        val values = floatArrayOf(
            10f, 1928f, 1088f, 11f, 542f, 3.05f, 630f, 2.5f, 2f, 1f, 4f, 0f,
            20f, 1280f, 720f, 11f, 3f, 1.83f, 700f, 1.5f, 0f, 0f, 0f, 1f,
            99f, // trailing partial record is ignored
        )
        val stats = XrLayerStats.fromNative(values)
        assertEquals(2, stats.size)
        assertEquals(XrLayerStats(10, 1928, 1088, 11, 542, 3.05f, 630f, 2.5f, 2, true, 4), stats[0])
        assertEquals(20, stats[1].id)
        assertEquals(false, stats[1].visible)
        assertEquals(true, stats[1].cylinder)
        assertEquals("cylinder", stats[1].toMap()["shape"])
        val map = stats[0].toMap()
        assertEquals("1928x1088", map["swapchain"])
        assertEquals(4, map["edgeBorderPx"])
        assertEquals(3.05, map["texelsPerEyePx"])
        assertEquals("0x2", map["settingsFlags"])
        assertEquals("quad", map["shape"])
    }

    @Test
    fun `empty input gives no layers`() {
        assertTrue(XrLayerStats.fromNative(FloatArray(0)).isEmpty())
    }

    @Test
    fun `render path and layer filter parse the probe extras`() {
        assertEquals(XrImmersiveSession.RenderPath.PROJECTION, XrImmersiveSession.RenderPath.parse("projection"))
        assertEquals(XrImmersiveSession.RenderPath.COMPOSITOR_LAYERS, XrImmersiveSession.RenderPath.parse(" Layers "))
        assertEquals(null, XrImmersiveSession.RenderPath.parse("bogus"))
        assertEquals(null, XrImmersiveSession.RenderPath.parse(null))
        assertEquals(XrQuad.LayerFilter.NONE, XrQuad.LayerFilter.parse("none"))
        assertEquals(XrQuad.LayerFilter.SUPER_SAMPLING, XrQuad.LayerFilter.parse("ss"))
        assertEquals(XrQuad.LayerFilter.SHARPENING, XrQuad.LayerFilter.parse("sharpen"))
        assertEquals(XrQuad.LayerFilter.BOTH, XrQuad.LayerFilter.parse("BOTH"))
        assertEquals(null, XrQuad.LayerFilter.parse("x"))
    }

    @Test
    fun `quad native params keep their layout`() {
        val quad = XrQuad(1, com.nuvio.xr.runtime.math.Pose(), 2f, 1f, contentWidthPx = 1920, contentHeightPx = 1080)
        assertEquals(15, quad.nativeParams().size)
        assertEquals(0f, quad.nativeParams()[13])
        assertEquals(1.5f, quad.copy(curveRadius = 1.5f).nativeParams()[13])
        // P2.4: 15th float = texture alpha (UI panels).
        assertEquals(0f, quad.nativeParams()[14])
        assertEquals(1f, quad.copy(textureAlpha = true).nativeParams()[14])
        assertEquals(XrQuad.LayerFilter.SUPER_SAMPLING, quad.layerFilter)
    }
}

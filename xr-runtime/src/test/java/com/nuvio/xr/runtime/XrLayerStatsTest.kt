package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class XrLayerStatsTest {

    @Test
    fun `parses the native layout`() {
        val values = floatArrayOf(
            10f, 1928f, 1088f, 11f, 542f, 3.05f, 630f, 2.5f, 2f, 1f, 4f, 0f, 1300f, -1f,
            20f, 1280f, 720f, 11f, 3f, 1.83f, 700f, 1.5f, 0f, 0f, 0f, 1f, 7f, 0.75f,
            99f, // trailing partial record is ignored
        )
        val stats = XrLayerStats.fromNative(values)
        assertEquals(2, stats.size)
        assertEquals(XrLayerStats(10, 1928, 1088, 11, 542, 3.05f, 630f, 2.5f, 2, true, 4, frames = 1300), stats[0])
        assertEquals(20, stats[1].id)
        assertEquals(false, stats[1].visible)
        assertEquals(true, stats[1].cylinder)
        assertEquals("cylinder", stats[1].toMap()["shape"])
        assertEquals(7L, stats[1].frames)
        assertEquals(0.75f, stats[1].rangeGpuMs)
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
        assertEquals(56, quad.nativeParams().size)
        assertEquals(0f, quad.nativeParams()[13])
        // P7.2: film, glow mode, strength, gap
        assertEquals(listOf(0f, 0f, 0f, 0f), quad.nativeParams().slice(45..48))
        val glowing = quad.copy(film = true, glow = XrQuad.Glow(XrQuad.Glow.Mode.PICTURE, 0.25f, gapM = 0.5f))
        assertEquals(listOf(1f, 2f, 0.25f, 0.5f), glowing.nativeParams().slice(45..48))
        // P3.6: gain, share of infinity, near limit; 1 = as filmed
        assertEquals(listOf(1f, 0f, 0f), quad.nativeParams().slice(49..51))
        val deeper = quad.copy(depthRange = com.nuvio.xr.runtime.math.DepthRange(1.5f, 0.0095f, 0.5f))
        assertEquals(listOf(1f, 0f, 0f), deeper.nativeParams().slice(49..51), "a 2D picture has no depth")
        val film = deeper.copy(stereo = com.nuvio.xr.runtime.math.StereoLayout(com.nuvio.xr.runtime.math.StereoPacking.SBS_FULL))
        assertEquals(listOf(1.5f, 0.0095f, 0.5f), film.nativeParams().slice(49..51))
        // P2.12: pointer shape, over something clickable, pressed
        assertEquals(listOf(0f, 0f, 0f), quad.nativeParams().slice(52..54))
        // PQ3: picture sharpness, -1 = off
        assertEquals(-1f, quad.nativeParams()[55])
        assertEquals(0.6f, quad.copy(sharpen = 0.6f).nativeParams()[55])
        assertEquals(1.5f, quad.copy(curveRadius = 1.5f).nativeParams()[13])
        // P2.4: 15th float = texture alpha (UI panels).
        assertEquals(0f, quad.nativeParams()[14])
        assertEquals(1f, quad.copy(textureAlpha = true).nativeParams()[14])
        assertEquals(XrQuad.LayerFilter.SUPER_SAMPLING, quad.layerFilter)
        // P3.1: floats 15..22 = left and right eye source rects (u0, v0, uScale, vScale); MONO = the full frame twice.
        assertEquals(listOf(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f), quad.nativeParams().drop(15).take(8))
        val hsbsRl = quad.copy(stereo = com.nuvio.xr.runtime.math.StereoLayout(
            com.nuvio.xr.runtime.math.StereoPacking.SBS_HALF, swapEyes = true))
        assertEquals(listOf(0.5f, 0f, 0.5f, 1f, 0f, 0f, 0.5f, 1f), hsbsRl.nativeParams().drop(15).take(8))
        // P4.3: float 23 = frame-sequential eyes (0 off, 1 on, 2 swapped).
        assertEquals(0f, hsbsRl.nativeParams()[23])
        val fs = com.nuvio.xr.runtime.math.StereoLayout(com.nuvio.xr.runtime.math.StereoPacking.FRAME_SEQUENTIAL)
        assertEquals(1f, quad.copy(stereo = fs).nativeParams()[23])
        assertEquals(2f, quad.copy(stereo = fs.copy(swapEyes = true)).nativeParams()[23])
        assertEquals(listOf(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f), quad.copy(stereo = fs).nativeParams().drop(15).take(8))
        // BL21: float 30 = own places per eye, 31..37 / 38..44 the left / right eye's pose. The left eye's goes right.
        assertEquals(0f, quad.nativeParams()[30])
        val near = quad.copy(eyeShiftM = 0.02f).nativeParams()
        assertEquals(1f, near[30])
        listOf(0.02f, 0f, 0f, 0f, 0f, 0f, 1f).forEachIndexed { i, v -> assertEquals(v, near[31 + i], 1e-6f) }
        assertEquals(-0.02f, near[38], 1e-6f)
        assertEquals(quad.nativeParams().take(30), near.take(30))
    }
}

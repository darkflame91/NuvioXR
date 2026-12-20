package com.nuvio.xr.runtime.math

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StereoMathTest {
    private fun rects(packing: StereoPacking, swap: Boolean = false) = StereoMath.eyeRects(StereoLayout(packing, swap))

    @Test
    fun `mono shows the whole frame to both eyes`() {
        assertEquals(UvRect.FULL to UvRect.FULL, rects(StereoPacking.MONO))
        // Swapping has nothing to swap in 2D.
        assertEquals(UvRect.FULL to UvRect.FULL, rects(StereoPacking.MONO, swap = true))
        assertFalse(StereoLayout.MONO.stereo)
    }

    @Test
    fun `side by side splits the width, left half to the left eye`() {
        val left = UvRect(0f, 0f, 0.5f, 1f)
        val right = UvRect(0.5f, 0f, 1f, 1f)
        assertEquals(left to right, rects(StereoPacking.SBS_HALF))
        assertEquals(left to right, rects(StereoPacking.SBS_FULL))
        assertTrue(StereoLayout(StereoPacking.SBS_HALF).stereo)
    }

    @Test
    fun `top bottom splits the height, top half (v above 0_5) to the left eye`() {
        val top = UvRect(0f, 0.5f, 1f, 1f)
        val bottom = UvRect(0f, 0f, 1f, 0.5f)
        assertEquals(top to bottom, rects(StereoPacking.TB_HALF))
        assertEquals(top to bottom, rects(StereoPacking.TB_FULL))
    }

    @Test
    fun `swap eyes exchanges the regions (RL and BT order)`() {
        for (packing in StereoPacking.entries.filter { it != StereoPacking.MONO && it != StereoPacking.FRAME_SEQUENTIAL }) {
            val (l, r) = rects(packing)
            assertEquals(r to l, rects(packing, swap = true), packing.name)
        }
    }

    @Test
    fun `eye rects never overlap and cover the frame`() {
        for (packing in StereoPacking.entries.filter { it != StereoPacking.MONO && it != StereoPacking.FRAME_SEQUENTIAL }) {
            val (l, r) = rects(packing)
            assertEquals(0.5f, l.width * l.height, packing.name)
            assertEquals(0.5f, r.width * r.height, packing.name)
            val disjoint = l.u1 <= r.u0 || r.u1 <= l.u0 || l.v1 <= r.v0 || r.v1 <= l.v0
            assertTrue(disjoint, packing.name)
        }
    }

    @Test
    fun `eye aspect - half formats keep the frame aspect, full formats are 16 by 9 per eye`() {
        val wide = 16f / 9f
        // HSBS 1920x1080 and HTB 1920x1080: each eye is stretched back to 16:9.
        assertEquals(wide, StereoMath.eyeAspect(1920f / 1080f, StereoPacking.SBS_HALF), 1e-6f)
        assertEquals(wide, StereoMath.eyeAspect(1920f / 1080f, StereoPacking.TB_HALF), 1e-6f)
        // FSBS 3840x1080 and FTB 1920x2160: 1920x1080 per eye.
        assertEquals(wide, StereoMath.eyeAspect(3840f / 1080f, StereoPacking.SBS_FULL), 1e-6f)
        assertEquals(wide, StereoMath.eyeAspect(1920f / 2160f, StereoPacking.TB_FULL), 1e-6f)
        // MONO unchanged (the 2D path's aspect).
        assertEquals(2.39f, StereoMath.eyeAspect(2.39f, StereoPacking.MONO))
        // Unknown aspect stays unknown.
        assertEquals(0f, StereoMath.eyeAspect(0f, StereoPacking.SBS_FULL))
        assertEquals(0f, StereoMath.eyeAspect(Float.NaN, StereoPacking.TB_HALF))
        assertEquals(0f, StereoMath.eyeAspect(Float.POSITIVE_INFINITY, StereoPacking.MONO))
    }

    @Test
    fun `eye aspect follows a non-square pixel aspect`() {
        // 1440x1080 HSBS with 4:3 pixels = 1920x1080 display: 16:9 per eye.
        assertEquals(16f / 9f, StereoMath.eyeAspect(1440f * (4f / 3f) / 1080f, StereoPacking.SBS_HALF), 1e-6f)
    }

    @Test
    fun `eye content size is the eye's own pixels`() {
        fun size(w: Int, h: Int, packing: StereoPacking) = StereoMath.eyeContentSize(w, h, rects(packing).first)
        assertEquals(LayerMath.Size(960, 1080), size(1920, 1080, StereoPacking.SBS_HALF))
        assertEquals(LayerMath.Size(1920, 1080), size(3840, 1080, StereoPacking.SBS_FULL))
        assertEquals(LayerMath.Size(1920, 540), size(1920, 1080, StereoPacking.TB_HALF))
        assertEquals(LayerMath.Size(1920, 1080), size(1920, 2160, StereoPacking.TB_FULL))
        assertEquals(LayerMath.Size(1920, 1080), size(1920, 1080, StereoPacking.MONO))
        // Odd sizes round half up (lround in the native twin), never below 1.
        assertEquals(LayerMath.Size(961, 1080), size(1921, 1080, StereoPacking.SBS_HALF))
        assertEquals(LayerMath.Size(1, 1), StereoMath.eyeContentSize(1, 1, UvRect(0f, 0f, 0.5f, 0.5f)))
        // Unknown stays unknown (the layer then uses the default width at the quad aspect).
        assertEquals(LayerMath.Size(0, 0), size(0, 0, StereoPacking.SBS_HALF))
    }

    @Test
    fun `packing parses catalog names and common tokens`() {
        assertEquals(StereoPacking.SBS_HALF, StereoPacking.parse("SBS_HALF"))
        assertEquals(StereoPacking.SBS_HALF, StereoPacking.parse("hsbs"))
        assertEquals(StereoPacking.SBS_HALF, StereoPacking.parse("Half-SBS"))
        assertEquals(StereoPacking.SBS_FULL, StereoPacking.parse("fsbs"))
        assertEquals(StereoPacking.SBS_FULL, StereoPacking.parse("sbs_full"))
        assertEquals(StereoPacking.TB_HALF, StereoPacking.parse("htb"))
        assertEquals(StereoPacking.TB_HALF, StereoPacking.parse("H-OU"))
        assertEquals(StereoPacking.TB_FULL, StereoPacking.parse("ftb"))
        assertEquals(StereoPacking.TB_FULL, StereoPacking.parse("TAB"))
        assertEquals(StereoPacking.MONO, StereoPacking.parse("mono"))
        assertEquals(StereoPacking.MONO, StereoPacking.parse(" 2D "))
        assertNull(StereoPacking.parse("mv_hevc"))
        assertNull(StereoPacking.parse(null))
    }

    @Test
    fun frameSequentialShowsTheWholeFrameToEachEye() {
        val layout = StereoLayout(StereoPacking.FRAME_SEQUENTIAL)
        assertTrue(layout.stereo)
        assertEquals(UvRect.FULL to UvRect.FULL, StereoMath.eyeRects(layout))
        assertEquals(UvRect.FULL to UvRect.FULL, StereoMath.eyeRects(layout.copy(swapEyes = true)))
        assertEquals(16f / 9f, StereoMath.eyeAspect(16f / 9f, StereoPacking.FRAME_SEQUENTIAL), 1e-6f)
        assertEquals(StereoPacking.FRAME_SEQUENTIAL, StereoPacking.parse("mv"))
        assertEquals(StereoPacking.FRAME_SEQUENTIAL, StereoPacking.parse("frame_sequential"))
    }
}

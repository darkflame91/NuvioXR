package com.nuvio.tv.xr.theater

import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.runtime.math.UvRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** P4.4: the reason named to the viewer; P2.11: the film's window on the recommendation page. */
class Unsupported3dTest {
    private fun why(reason: String) = Unsupported3d.of(ParseResult.Unsupported(reason).toString())

    @Test
    fun `the rewriters' reasons map to one the viewer can understand`() {
        assertEquals(Unsupported3d.INTERLACED, why("MBAFF (mb_adaptive_frame_field_flag 1)"))
        assertEquals(Unsupported3d.INTERLACED, why("field pictures (field_pic_flag 1)"))
        assertEquals(Unsupported3d.INTERLACED, why("field_seq_flag = 1 (field coding)"))
        assertEquals(Unsupported3d.VIEWS, why("3 layers (only two-view MV-HEVC is supported)"))
        assertEquals(Unsupported3d.VIEWS, why("3 views (only stereo, 2 views)"))
        assertEquals(Unsupported3d.ONE_VIEW, why("access unit without a second-view picture (the second layer is missing)"))
        assertEquals(Unsupported3d.ONE_VIEW, why("first access unit without the second view"))
        assertEquals(Unsupported3d.ENCODING, why("long-term reference pictures"))
        assertEquals(Unsupported3d.DAMAGED, Unsupported3d.of(ParseResult.Malformed("x").toString()))
    }

    @Test
    fun `nothing is said while 3D plays`() {
        assertNull(Unsupported3d.of(null))
    }

    @Test
    fun `the film window is upstream's 32 percent box at the top right`() {
        val r = TheaterFilmWindow.rect(960f, 540f, 16f / 9f)
        assertEquals(928f / 960f, r.u1, 1e-4f)
        assertEquals(32f / 540f, r.v0, 1e-4f)
        assertEquals(928f * 0.32f / 960f, r.width, 1e-4f)
        assertEquals(16f / 9f, r.width * 960f / (r.height * 540f), 1e-3f)
        // A wide film is letterboxed inside it.
        val wide = TheaterFilmWindow.rect(960f, 540f, 2.4f)
        assertEquals(r.width, wide.width, 1e-4f)
        assertEquals(2.4f, wide.width * 960f / (wide.height * 540f), 1e-3f)
        assertEquals((r.v0 + r.v1) / 2f, (wide.v0 + wide.v1) / 2f, 1e-4f)
        assert(r != UvRect.FULL)
    }

    @Test
    fun `in a right-to-left language the film window is at the top left, like upstream's mirrored page`() {
        val ltr = TheaterFilmWindow.rect(960f, 540f, 2.4f)
        val rtl = TheaterFilmWindow.rect(960f, 540f, 2.4f, rightToLeft = true)
        assertEquals(1f - ltr.u1, rtl.u0, 1e-4f)
        assertEquals(1f - ltr.u0, rtl.u1, 1e-4f)
        assertEquals(ltr.v0, rtl.v0, 1e-4f)
        assertEquals(ltr.v1, rtl.v1, 1e-4f)
    }
}

package com.nuvio.tv.xr.theater

import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.runtime.math.UvRect
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The reason named to the viewer; the film's window on the recommendation page. */
class Unsupported3dTest {
    private fun why(reason: String) = Unsupported3d.of(ParseResult.Unsupported(reason).toString())

    /** Every reason the rewriters' sources give, with N where a value is filled in. */
    private val reasons = listOf("h264/MvcRewriter.kt", "hevc/MvHevcRewriter.kt").flatMap { name ->
        val source = File("../xr-bitstream/src/main/kotlin/com/nuvio/xr/bitstream/$name").readText()
        Regex("""\bunsupported\("((?:[^"\\]|\\.)*)"""").findAll(source)
            .map { it.groupValues[1].replace(Regex("""\$\{[^}]*\}"""), "N") }.toList()
    }

    /** Fails when a rewriter's reason is reworded: then see that [Unsupported3d.of] still knows it. */
    @Test
    fun `the rewriters' reasons map to one the viewer can understand`() {
        val byWhat = reasons.groupBy(::why).mapValues { it.value.toSet() }
        assertEquals(
            mapOf<Unsupported3d?, Set<String>>(
                Unsupported3d.INTERLACED to setOf("MBAFF (mb_adaptive_frame_field_flag 1)",
                    "field pictures (field_pic_flag 1)", "field_seq_flag = 1 (field coding)"),
                Unsupported3d.VIEWS to setOf("N layers (only two-view MV-HEVC is supported)", "N views (only stereo, 2 views)"),
                Unsupported3d.ONE_VIEW to setOf("access unit without a second-view picture (the second layer is missing)",
                    "access unit without the second view", "first access unit without the second view"),
            ),
            byWhat - Unsupported3d.ENCODING,
        )
        assertTrue("long-term reference pictures" in byWhat.getValue(Unsupported3d.ENCODING))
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

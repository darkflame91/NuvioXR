package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.math.DepthRange
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** P3.6 (D108): the "3D depth strength" slider. The formula itself: DepthRangeTest. */
class DepthStrengthTest {
    private val width = 6.64f
    private val distance = 5.25f

    private fun range(level: Int) = DepthStrength.forFilm(level, width, distance, 0f)

    /** Metres in front of the screen of a layer that is shifted by [shiftM] per eye. */
    private fun inFront(shiftM: Float) = distance * 2 * shiftM / (SubtitleDepth.EYE_DISTANCE_M + 2 * shiftM)

    @Test
    fun `from flat to twice as deep`() {
        assertEquals(listOf(0f, 0.5f, 1f, 1.5f, 2f), listOf(-10, -5, 0, 5, 10).map(DepthStrength::gain))
        assertEquals(2f, DepthStrength.gain(50))
        assertNull(range(0))
        assertEquals(0f, range(-10)!!.gain)
        assertEquals(DepthRange.MAX_GAIN, range(10)!!.gain)
        assertNull(DepthStrength.forFilm(10, 1.5f, distance, 0f, inWindow = true), "the small window: never out of its page")
        assertEquals(0f, DepthStrength.forFilm(-10, 1.5f, distance, 0f, inWindow = true)!!.gain)
        assertEquals(listOf("-10", "0", "+3"), listOf(-10, 0, 3).map(DepthStrength::format))
    }

    @Test
    fun `text of a disc keeps its place among the film's objects`() {
        val oneMetre = SubtitleDepth.shiftForDepth(1f, distance)
        assertEquals(1f, inFront(oneMetre), 0.01f)
        for ((level, metres) in mapOf(-10 to 0f, -5 to 0.5f)) {
            assertEquals(metres, inFront(DepthStrength.subtitleShiftM(oneMetre, byDisc = true, range(level), width)), 0.02f, "$level")
        }
        // Deeper: as the film's object that had the same place, the frame's own move on top for both.
        for (level in listOf(1, 5, 10)) {
            val r = range(level)!!
            val object_ = r.map(-2 * oneMetre / width) * width
            assertEquals(object_, -2 * DepthStrength.subtitleShiftM(oneMetre, byDisc = true, r, width), 1e-6f, "$level")
        }
        assertEquals(oneMetre, DepthStrength.subtitleShiftM(oneMetre, byDisc = true, null, width))
    }

    @Test
    fun `in every scene more depth keeps the eyes within comfort`() {
        for (mode in com.nuvio.tv.xr.view.XrEnvironmentMode.entries) for (aspect in listOf(16f / 9, 2.39f)) {
            val spec = com.nuvio.tv.xr.env.EnvironmentSpec.of(mode) ?: continue
            val rig = spec.rig(0f)
            val w = spec.filmRect(aspect).width * rig.widthM
            val screen = FilmPosition.eyeShiftM(true, w)
            val r = assertNotNull(DepthStrength.forFilm(10, w, rig.distanceM, screen))
            val shift = screen + r.frameShiftM(w)
            assertTrue(Math.toDegrees(2.0 * shift / rig.distanceM) <= 1.01, "$mode $aspect")
            assertTrue(r.gain > 1.6f, "$mode $aspect: ${r.gain}")
            // xr_environment.cpp kMaskInset: the film still covers the part of the scene that is not drawn.
            assertTrue(shift / w < 0.025f, "$mode $aspect")
        }
    }

    @Test
    fun `the user's own text depth stays, and grows only with a deeper film`() {
        val own = SubtitleDepth.shiftForDepth(0.5f, distance)
        assertEquals(own, DepthStrength.subtitleShiftM(own, byDisc = false, range(-10), width))
        assertTrue(DepthStrength.subtitleShiftM(own, byDisc = false, range(10), width) > own)
        assertEquals(0f, DepthStrength.subtitleShiftM(0f, byDisc = false, assertNotNull(range(10)), width), 1e-6f)
    }

    @Test
    fun `what lies over the film moves with it`() {
        fun shifts(level: Int, real3d: Boolean = true, inWindow: Boolean = false, widthM: Float = width) =
            DepthStrength.overlayShifts(real3d, inWindow, level, widthM, widthM, distance)
        fun assertNone(s: OverlayShifts, what: String) =
            assertEquals(listOf(0f, 0f, 0f, 0f), listOf(s.filmM, s.panelM, s.statsM, s.noticeM), what)

        assertNone(shifts(10, real3d = false), "2D or VR film")
        assertNone(shifts(0, widthM = 3.98f), "as filmed on the own screen")
        assertNone(shifts(10, inWindow = true), "the small window")
        assertNone(shifts(-5, inWindow = true), "the small window, flatter")

        val wide = 10f  // wide enough for D107's own shift
        val screen = FilmPosition.eyeShiftM(true, wide)
        assertTrue(screen > 0f)
        val asFilmed = shifts(0, widthM = wide)
        assertEquals(listOf(screen, 0f, 0f, screen), listOf(asFilmed.filmM, asFilmed.panelM, asFilmed.statsM, asFilmed.noticeM))

        val deeper = shifts(10, widthM = wide)
        val frame = assertNotNull(deeper.range).frameShiftM(wide)
        assertTrue(frame > 0f)
        assertEquals(listOf(screen + frame, frame, frame, screen + frame),
            listOf(deeper.filmM, deeper.panelM, deeper.statsM, deeper.noticeM))

        val flatter = shifts(-5, widthM = wide)
        assertNotNull(flatter.range)
        assertEquals(listOf(screen, 0f, 0f, screen), listOf(flatter.filmM, flatter.panelM, flatter.statsM, flatter.noticeM))
    }
}

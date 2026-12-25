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
        assertEquals(listOf("-10", "0", "+3"), listOf(-10, 0, 3).map(DepthStrength::format))
    }

    @Test
    fun `text of a disc keeps its place among the film's objects`() {
        val oneMetre = SubtitleDepth.shiftForDepth(1f, distance)
        assertEquals(1f, inFront(oneMetre), 0.01f)
        for ((level, metres) in mapOf(-10 to 0f, -5 to 0.5f, 5 to 1.5f, 10 to 2f)) {
            assertEquals(metres, inFront(DepthStrength.subtitleShiftM(oneMetre, byDisc = true, range(level), width)), 0.02f, "$level")
        }
        assertEquals(oneMetre, DepthStrength.subtitleShiftM(oneMetre, byDisc = true, null, width))
    }

    @Test
    fun `the user's own text depth stays, and grows only with a deeper film`() {
        val own = SubtitleDepth.shiftForDepth(0.5f, distance)
        assertEquals(own, DepthStrength.subtitleShiftM(own, byDisc = false, range(-10), width))
        assertTrue(DepthStrength.subtitleShiftM(own, byDisc = false, range(10), width) > own)
        assertEquals(0f, DepthStrength.subtitleShiftM(0f, byDisc = false, assertNotNull(range(10)), width), 1e-6f)
    }
}

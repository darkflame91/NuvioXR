package com.nuvio.tv.xr.mvstereo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** HF17: late 3D pictures are shown or dropped with both eyes. */
class LatePairPolicyTest {
    private val gapUs = 31_250L
    private val pictureUs = 41_708L
    private val eyeUs = 20_854L

    /** ExoPlayer's order of questions (`VideoFrameReleaseControl`): force, then drop. True when the frame is shown. */
    private fun LatePairPolicy.shows(timeUs: Long, lead: Boolean, earlyUs: Long, nowUs: Long, sinceLastUs: Long = 20_000): Boolean {
        onFrame(timeUs, lead, gapUs)
        return forces(earlyUs, sinceLastUs) || !drops(earlyUs, nowUs)
    }

    /** A policy that found the delay not shrinking; the next picture's index and the time. */
    private fun dropping(): LatePairPolicy {
        val p = LatePairPolicy()
        assertTrue(p.shows(0, true, -300_000, 0))
        assertTrue(p.shows(eyeUs, false, -300_000, 1_000))
        assertFalse(p.shows(pictureUs, true, -300_000, 300_000))
        return p
    }

    @Test
    fun aShortDelayDropsNothing() {
        val p = LatePairPolicy()
        for (i in 0 until 100) {
            assertTrue(p.shows(i * pictureUs, true, -90_000, i * pictureUs))
            assertTrue(p.shows(i * pictureUs + eyeUs, false, -95_000, i * pictureUs))
        }
        assertEquals(0, p.droppedPairs)
    }

    @Test
    fun aLongDelayThatShrinksDropsNothing() {
        // 400 ms behind, the decoder is 1.5 times as fast as the film.
        val p = LatePairPolicy()
        var now = 0L
        for (i in 0 until 60) {
            val early = minOf(0L, -400_000 + i * pictureUs / 3)
            assertTrue(p.shows(i * pictureUs, true, early, now), "picture $i")
            assertTrue(p.shows(i * pictureUs + eyeUs, false, early, now))
            now += pictureUs * 2 / 3
        }
    }

    @Test
    fun aDelayThatStaysIsDroppedWithBothEyesUntilInStep() {
        val p = dropping()
        assertFalse(p.shows(pictureUs + eyeUs, false, -50_000, 301_000), "the second eye follows the first")
        assertFalse(p.shows(2 * pictureUs, true, -100_000, 310_000))
        assertTrue(p.shows(3 * pictureUs, true, -55_000, 320_000))
        assertTrue(p.shows(4 * pictureUs, true, -110_000, 330_000), "in step again: the usual tolerance")
        assertEquals(2, p.droppedPairs)
    }

    @Test
    fun aShownFirstEyeAlwaysGetsItsPartner() {
        val p = LatePairPolicy()
        assertTrue(p.shows(0, true, -119_000, 0))
        assertTrue(p.shows(eyeUs, false, -400_000, 900_000))
    }

    @Test
    fun whileDroppingAWholePictureIsForcedNowAndThen() {
        val p = dropping()
        assertFalse(p.shows(pictureUs + eyeUs, false, -300_000, 310_000, sinceLastUs = 110_000), "a second eye does not start a picture")
        assertTrue(p.shows(2 * pictureUs, true, -300_000, 320_000, sinceLastUs = 110_000))
        assertTrue(p.shows(2 * pictureUs + eyeUs, false, -300_000, 321_000, sinceLastUs = 1_000))
        assertFalse(p.shows(3 * pictureUs, true, -300_000, 340_000))
    }

    @Test
    fun aWaitingFrameIsAskedAgain() {
        val p = LatePairPolicy()
        assertTrue(p.shows(0, true, 60_000, 0))
        assertTrue(p.shows(0, true, 40_000, 20_000))
        assertTrue(p.shows(eyeUs, false, 60_000, 21_000))
        assertTrue(p.shows(eyeUs, false, 40_000, 41_000))
    }

    @Test
    fun aSecondEyeWithoutItsFirstIsJudgedAlone() {
        assertTrue(LatePairPolicy().shows(eyeUs, false, -10_000, 0))
        val p = dropping()
        assertFalse(p.shows(500_000, false, -130_000, 310_000))
    }
}

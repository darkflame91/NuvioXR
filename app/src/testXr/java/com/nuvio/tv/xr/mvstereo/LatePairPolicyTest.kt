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

    private fun LatePairPolicy.ask(timeUs: Long, lead: Boolean, playing: Boolean, isLast: Boolean = false): Long {
        onFrame(timeUs, lead, gapUs)
        return releaseTime(playing, isLast)
    }

    private val usual = LatePairPolicy.USUAL_RULES
    private val skip = LatePairPolicy.SKIP

    @Test
    fun aPauseBetweenTheEyesStillShowsTheSecondOne() {
        val p = LatePairPolicy()
        assertEquals(usual, p.ask(0, true, playing = true))
        p.onReleased(0, 5_000_000)
        assertEquals(usual, p.ask(eyeUs, false, playing = true), "playing: at its own time")
        assertEquals(5_000_000 + eyeUs * 1000, p.ask(eyeUs, false, playing = false), "paused while it waited")
        p.onReleased(eyeUs, 5_000_000 + eyeUs * 1000)
        assertEquals(usual, p.ask(pictureUs, true, playing = false), "the next picture waits for the film")
        assertEquals(usual, p.ask(pictureUs, true, playing = false))
    }

    @Test
    fun aPausedSeekBetweenTheEyesShowsTheNextWholePicture() {
        val p = LatePairPolicy()
        p.ask(0, true, playing = false)  // before the seek position: decoded, never released
        assertEquals(skip, p.ask(eyeUs, false, playing = false))
        assertEquals(usual, p.ask(pictureUs, true, playing = false))
        p.onReleased(pictureUs, 7)
        assertEquals(7 + eyeUs * 1000, p.ask(pictureUs + eyeUs, false, playing = false))
    }

    @Test
    fun seekingWithinThePictureOnScreenDoesNotCountItsOldFirstEye() {
        val p = LatePairPolicy()
        p.ask(0, true, playing = true)
        p.onReleased(0, 1)
        p.ask(eyeUs, false, playing = true)
        p.onReleased(eyeUs, 2)
        p.ask(pictureUs, true, playing = false)
        p.ask(0, true, playing = false)  // decoded again, not released
        assertEquals(skip, p.ask(eyeUs, false, playing = false))
    }

    @Test
    fun aNewSurfaceStartsWithAFirstEye() {
        val p = LatePairPolicy()
        p.ask(0, true, playing = false)
        p.onReleased(0, 1)
        p.reset()
        assertEquals(skip, p.ask(eyeUs, false, playing = false))
        assertEquals(usual, p.ask(pictureUs, true, playing = false))
    }

    @Test
    fun aStreamOfSecondEyesOnlyIsStillShownAndTheLastFrameToo() {
        val p = LatePairPolicy()
        for (i in 0 until LatePairPolicy.MAX_STRAYS) assertEquals(skip, p.ask(i * pictureUs + eyeUs, false, playing = true))
        assertEquals(usual, p.ask(9 * pictureUs + eyeUs, false, playing = true))
        assertEquals(usual, LatePairPolicy().ask(eyeUs, false, playing = false, isLast = true))
    }

    @Test
    fun aDroppedPictureIsStillCountedByTheUsualRules() {
        val p = dropping()
        assertEquals(usual, p.ask(pictureUs + eyeUs, false, playing = true))
        assertFalse(p.shows(pictureUs + eyeUs, false, -300_000, 310_000))
    }
}

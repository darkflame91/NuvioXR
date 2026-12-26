package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.C
import com.nuvio.tv.xr.player.XrMediaHooks
import com.nuvio.tv.xr.player.XrMediaHooks.LateFrames.Frame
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

    private fun LatePairPolicy.ask(
        timeUs: Long, lead: Boolean, playing: Boolean, isLast: Boolean = false, decodeOnly: Boolean = false, toLastUs: Long = C.TIME_UNSET,
    ): Long {
        onFrame(timeUs, lead, gapUs)
        return releaseTime(Frame(playing, isLast, decodeOnly, toLastUs), NOW)
    }

    /** Playback showed the picture at [timeUs] with both eyes. */
    private fun LatePairPolicy.showsPicture(timeUs: Long) {
        for ((t, lead) in listOf(timeUs to true, timeUs + eyeUs to false)) {
            assertEquals(usual, ask(t, lead, playing = true))
            onReleased(t, t * 1000)
        }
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

    @Test
    fun theFirstPictureAfterASeekDoesNotWaitForTheSoundBetweenItsEyes() {
        val p = LatePairPolicy()
        p.showsPicture(0)
        val t = 100 * pictureUs
        assertEquals(usual, p.ask(t - eyeUs, false, playing = false, decodeOnly = true), "before the seek position")
        assertEquals(usual, p.ask(t, true, playing = false))
        p.onReleased(t, 5_000_000)
        assertEquals(5_000_000 + eyeUs * 1000, p.ask(t + eyeUs, false, playing = true), "playback started in between")
        p.onReleased(t + eyeUs, 5_000_000 + eyeUs * 1000)
        p.showsPicture(t + pictureUs)
    }

    @Test
    fun aFirstEyeThatWaitedThroughAPauseIsFollowedAtTheUsualTime() {
        val p = LatePairPolicy()
        assertEquals(usual, p.ask(0, true, playing = false))
        assertEquals(usual, p.ask(0, true, playing = true))
        p.onReleased(0, 1)
        assertEquals(usual, p.ask(eyeUs, false, playing = true))
    }

    @Test
    fun aSeekToTheEndShowsTheLastPictureWithBothEyes() {
        for (playing in listOf(true, false)) {
            val p = LatePairPolicy()
            p.showsPicture(0)
            val t = 100 * pictureUs
            assertEquals(usual, p.ask(t - pictureUs, true, playing, decodeOnly = true, toLastUs = pictureUs + eyeUs))
            assertEquals(usual, p.ask(t - eyeUs, false, playing, decodeOnly = true, toLastUs = pictureUs))
            assertEquals(NOW, p.ask(t, true, playing, decodeOnly = true, toLastUs = eyeUs))
            p.onReleased(t, NOW)
            assertEquals(NOW + eyeUs * 1000, p.ask(t + eyeUs, false, playing, isLast = true, decodeOnly = true, toLastUs = 0))
        }
    }

    @Test
    fun aSeekIntoTheLastPictureShowsBothEyesToo() {
        val p = LatePairPolicy()
        assertEquals(NOW, p.ask(0, true, playing = false, decodeOnly = true, toLastUs = eyeUs))
        p.onReleased(0, NOW)
        assertEquals(NOW + eyeUs * 1000, p.ask(eyeUs, false, playing = true, isLast = true, toLastUs = 0))
    }

    @Test
    fun aLastEyeAloneLeavesThePictureBefore() {
        // The first eye was decoded before the end of the stream was known.
        val p = LatePairPolicy()
        p.showsPicture(0)
        assertEquals(usual, p.ask(pictureUs, true, playing = false, decodeOnly = true))
        assertEquals(skip, p.ask(pictureUs + eyeUs, false, playing = false, isLast = true, decodeOnly = true, toLastUs = 0))
        // An odd number of frames.
        val q = LatePairPolicy()
        q.showsPicture(0)
        assertEquals(skip, q.ask(pictureUs, true, playing = true, isLast = true, toLastUs = 0))
    }

    @Test
    fun aFilmWhoseSecondViewStoppedIsShownToItsLastFrame() {
        val p = LatePairPolicy()
        p.showsPicture(0)
        for (i in 1L..3L) {
            assertEquals(usual, p.ask(i * pictureUs, true, playing = true))
            p.onReleased(i * pictureUs, i)
        }
        assertEquals(usual, p.ask(4 * pictureUs, true, playing = true, isLast = true, toLastUs = 0))
        assertEquals(usual, p.ask(9 * pictureUs, true, playing = false, isLast = true, decodeOnly = true, toLastUs = 0), "seek to its end")
    }

    @Test
    fun aSeekBetweenTheEyesKeepsThePictureBefore() {
        val p = LatePairPolicy()
        p.showsPicture(0)
        p.ask(pictureUs, true, playing = true)
        p.onReleased(pictureUs, 1)
        p.onSeek()
        // Then to an end without a first eye: the picture on screen still has both.
        assertEquals(skip, p.ask(9 * pictureUs + eyeUs, false, playing = false, isLast = true, decodeOnly = true, toLastUs = 0))
    }

    @Test
    fun theSecondClipOfATitlePlaysAsTheFirst() {
        val p = LatePairPolicy()
        val endOfFirstClipUs = eyeUs
        p.showsPicture(0)
        for (i in 1L..5L) for (eye in 0L..1L) {
            val t = i * pictureUs + eye * eyeUs
            val last = XrMediaHooks.isLastFrame(flag = true, lastUs = endOfFirstClipUs, timeUs = t)
            assertEquals(usual, p.ask(t, eye == 0L, playing = true, isLast = last, toLastUs = endOfFirstClipUs - t), "picture $i, eye $eye")
            p.onReleased(t, i)
        }
        assertTrue(XrMediaHooks.isLastFrame(flag = true, lastUs = 9 * eyeUs, timeUs = 9 * eyeUs))
    }

    @Test
    fun aSeekForgetsTheFirstEyeBeforeIt() {
        val p = LatePairPolicy()
        p.ask(0, true, playing = true)
        p.onReleased(0, 1)
        p.onSeek()
        assertEquals(skip, p.ask(eyeUs, false, playing = false), "its second eye alone is left out")
    }

    @Test
    fun theLastPictureInPlaybackKeepsItsTimes() {
        val p = LatePairPolicy()
        p.showsPicture(0)
        assertEquals(usual, p.ask(pictureUs, true, playing = true, toLastUs = eyeUs))
        p.onReleased(pictureUs, 1)
        assertEquals(usual, p.ask(pictureUs + eyeUs, false, playing = true, isLast = true, toLastUs = 0))
    }

    private companion object {
        const val NOW = 77_000_000_000L
    }
}

package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.Format
import com.nuvio.tv.xr.detect.StereoLayout
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class NativeFrameSequentialTest {
    private val fps = 47.952045f
    private val hint = listOf("3D (FILENAME)", "3D (STREAM_DESCRIPTION)")

    @Test fun avatarLikeFileQualifies() {
        assertTrue(NativeFrameSequential.qualifies(StereoLayout.MONO, hint, fps))
        assertFalse(NativeFrameSequential.qualifies(StereoLayout.MONO, emptyList(), fps))
        assertFalse(NativeFrameSequential.qualifies(StereoLayout.MONO, hint, 23.976f))
        assertFalse(NativeFrameSequential.qualifies(StereoLayout.SBS_HALF, hint, fps))
    }

    @Test fun eyesAlternateOnFrameIndexDespiteRoundedTimestamps() {
        // MP4/MKV timestamps rounded to ms still alternate L, R, L, R by frame index.
        val eyes = (0 until 200).map { i ->
            val exactUs = (i * 1_000_000.0 / fps).toLong()
            NativeFrameSequential.eyeOf((exactUs / 1000) * 1000, fps)
        }
        assertEquals((0 until 200).map { it % 2 }, eyes)
    }

    @Test fun eyesStayInPhaseLateInTheFile() {
        val i = 250_000  // about 87 minutes
        val us = (i * 1_000_000.0 / fps).toLong()
        assertEquals(i % 2, NativeFrameSequential.eyeOf(us, fps))
        assertEquals((i + 1) % 2, NativeFrameSequential.eyeOf(us + 20_854, fps))
    }

    @Test fun aNameThatSaysItNeedsNoRate() {
        val said = listOf("FRAMESEQ (FILENAME)")
        assertTrue(NativeFrameSequential.qualifies(StereoLayout.MONO, said, 23.976f))
        assertFalse(NativeFrameSequential.qualifies(StereoLayout.SBS_HALF, said, 23.976f))
        assertFalse(NativeFrameSequential.qualifies(StereoLayout.MONO, said, -1f), "not before the rate is known")
    }

    @Test fun aLateFirstFrameIsStillTheLeftEye() {
        for (startFrames in 0..3) {
            val firstUs = (startFrames * 1_000_000.0 / fps).toLong()
            val eyes = listOf(0, 1, 2, 90_001, 200_000).map { i ->
                NativeFrameSequential.eyeOf(((startFrames + i) * 1_000_000.0 / fps).toLong(), fps, firstUs)
            }
            assertEquals(listOf(0, 1, 0, 1, 0), eyes, "starts $startFrames frames late")
        }
    }

    private fun format(rate: Float) = Format.Builder().setSampleMimeType("video/avc").setFrameRate(rate).build()

    @After fun off() {
        NativeFrameSequential.detected = false
        NativeFrameSequential.chosen = false
    }

    @Test fun theWindowShowsOneEyeOfAFilmTheTheaterShowedLikeThis() {
        val film = format(fps)
        val times = (0 until 6).map { (it * 1_000_000.0 / fps).toLong() }
        assertFalse(times.any { NativeFrameSequential.windowSkips(film, it) }, "not known yet")
        NativeFrameSequential.chosen = true
        times.forEach { assertEquals(fps, NativeFrameSequential.onTheaterFrame(film, it)) }
        NativeFrameSequential.chosen = false  // the theater closes
        assertEquals(listOf(false, true, false, true, false, true), times.map { NativeFrameSequential.windowSkips(film, it) })
        assertFalse(times.any { NativeFrameSequential.windowSkips(format(fps), it) }, "another film")
        NativeFrameSequential.onTheaterFrame(film, 0)
        assertFalse(times.any { NativeFrameSequential.windowSkips(film, it) }, "the viewer chose another layout")
    }

    @Test fun aChoiceTakenBackWhilePausedForgetsTheFilm() {
        val film = format(fps)
        val right = 20_854L
        NativeFrameSequential.choose(true)
        NativeFrameSequential.onTheaterFrame(film, right)
        assertTrue(NativeFrameSequential.windowSkips(film, right))
        NativeFrameSequential.choose(false)  // no frame follows
        assertFalse(NativeFrameSequential.windowSkips(film, right))

        NativeFrameSequential.detected = true
        NativeFrameSequential.choose(true)
        NativeFrameSequential.onTheaterFrame(film, right)
        NativeFrameSequential.choose(false)
        assertTrue(NativeFrameSequential.windowSkips(film, right), "still recognised")
    }

    @Test fun aRateTheContainerDoesNotNameIsMeasured() {
        fun measured(rate: Double, frames: Int, wholeMs: Boolean = false, from: Int = 0): Float {
            val m = FrameRateMeter()
            for (i in from until from + frames) (i * 1_000_000.0 / rate).toLong().let { m.onFrame(if (wholeMs) it / 1000 * 1000 else it) }
            return m.rate
        }
        assertEquals((48 / 1.001).toFloat(), measured(48 / 1.001, 30))
        assertEquals(48f, measured(48.0, 30, from = 12_345))
        assertEquals((60 / 1.001).toFloat(), measured(60 / 1.001, 30))
        assertEquals(0f, measured(48 / 1.001, 30, wholeMs = true), "too coarse yet")
        assertEquals((48 / 1.001).toFloat(), measured(48 / 1.001, 260, wholeMs = true))
        assertEquals(48f, measured(48.0, 260, wholeMs = true))
    }

    @Test fun seeksAndMissingFramesDoNotSpoilTheMeasuredRate() {
        val m = FrameRateMeter()
        fun play(frames: Iterable<Int>) = frames.forEach { m.onFrame((it * 1_000_000.0 / 48).toLong()) }
        play(0..9)
        play(5_000..5_009)  // a seek
        play(listOf(5_010, 5_012, 5_013))  // one missing
        assertEquals(0f, m.rate)
        play(5_014..5_040)
        assertEquals(48f, m.rate)
    }
}

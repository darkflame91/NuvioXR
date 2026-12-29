package com.nuvio.tv.xr.theater

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import com.nuvio.tv.xr.detect.Media3DetectionAdapter
import com.nuvio.xr.runtime.math.StereoPacking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the theater asks as a film starts, in the order the player tells it. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class StereoDecisionTest {
    private fun format(fps: Float) = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(1920).setHeight(1080)
        .setFrameRate(fps).build()

    /** As `TheaterStereoDetection.refresh` asks: [format] is null while the tracks are known but nothing decodes yet. */
    private fun stream(name: String, format: Format?, baseOnly: Boolean = false, rewritten: Boolean = false) = StereoDecision.Stream(
        Media3DetectionAdapter.inputFrom(format, fallbackWidth = 1920, fallbackHeight = 1080, filename = name)!!,
        format?.frameRate ?: -1f, rewritten, baseOnly)

    @Test
    fun aFilmOpenedInTheTheaterIsRecognisedOnceItsRateIsKnown() {
        val d = StereoDecision()
        val early = assertNotNull(d.update(stream("(3D) Film.mp4", null)))
        assertEquals(StereoPacking.MONO, early.layout.packing)
        val late = assertNotNull(d.update(stream("(3D) Film.mp4", format(47.952045f))), "the rate alone is news")
        assertTrue(late.alternates)
        assertEquals(StereoPacking.FRAME_SEQUENTIAL, late.layout.packing)
        assertNull(d.update(stream("(3D) Film.mp4", format(47.952045f))), "and only once")
    }

    @Test
    fun aFilmFromTheWindowIsRecognisedAtOnce() {
        assertTrue(assertNotNull(StereoDecision().update(stream("Film 3D.mkv", format(48f)))).alternates)
        assertTrue(assertNotNull(StereoDecision().update(stream("Film.Frame-Sequential.mkv", format(23.976f)))).alternates)
    }

    @Test
    fun ordinaryFilmsStayAsTheyAre() {
        for ((name, fps) in listOf("Film.mp4" to 47.952f, "Film.2160p.60fps.mkv" to 59.94f, "Film 3D.mp4" to 23.976f, "Film 3D.ts" to C.RATE_UNSET)) {
            val d = StereoDecision()
            d.update(stream(name, null))
            assertFalse(d.update(stream(name, format(fps)))?.alternates ?: false, name)
        }
        assertEquals(StereoPacking.SBS_HALF, StereoDecision().update(stream("Film.3D.HSBS.mkv", format(48f)))!!.layout.packing)
    }

    @Test
    fun aDecoderThatCannotKeepUpIsNewsToo() {
        val d = StereoDecision()
        val mv = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_MV_HEVC).setWidth(3840).setHeight(2160).setFrameRate(47.952f).build()
        assertEquals(StereoPacking.FRAME_SEQUENTIAL, d.update(stream("Film.mp4", mv, rewritten = true))!!.layout.packing)
        assertEquals(StereoPacking.MONO, d.update(stream("Film.mp4", mv, baseOnly = true, rewritten = true))!!.layout.packing)
    }
}

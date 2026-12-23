package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.StereoMath
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.UvRect
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class TheaterSubtitlePlacementTest {

    @Test
    fun sameAspectFitsOneToOneScaled() {
        val fit = assertNotNull(TheaterSubtitlePlacement.fit(1280, 720, 1920, 1080))
        assertEquals(1.5f, fit.scale, 1e-6f)
        assertEquals(0f, fit.dx, 1e-4f)
        assertEquals(0f, fit.dy, 1e-4f)
    }

    @Test
    fun narrowerWindowIsPillarboxedCentred() {
        // A 4:3 2D window in a 16:9 panel: full height, centred horizontally.
        val fit = assertNotNull(TheaterSubtitlePlacement.fit(1440, 1080, 1920, 1080))
        assertEquals(1f, fit.scale, 1e-6f)
        assertEquals(240f, fit.dx, 1e-4f)
        assertEquals(0f, fit.dy, 1e-4f)
    }

    @Test
    fun widerWindowIsLetterboxedCentred() {
        val fit = assertNotNull(TheaterSubtitlePlacement.fit(2400, 1000, 1920, 1080))
        assertEquals(0.8f, fit.scale, 1e-6f)
        assertEquals(0f, fit.dx, 1e-4f)
        assertEquals(140f, fit.dy, 1e-3f)
    }

    @Test
    fun emptySizesHaveNoFit() {
        assertNull(TheaterSubtitlePlacement.fit(0, 1080, 1920, 1080))
        assertNull(TheaterSubtitlePlacement.fit(1920, 1080, 1920, 0))
    }

    @Test
    fun scopeVideoGivesTopAndBottomMargins() {
        // 2.39:1 letterboxed in the 16:9 rig screen -> the libass frame is the picture, margins are the bars.
        val rect = ScreenRig.fitContent(2.39f, 16f / 9f)
        val px = TheaterSubtitlePlacement.videoRectPx(rect, 1920, 1080)
        val m = assertNotNull(TheaterSubtitlePlacement.assMargins(px, 1920, 1080))
        val pictureH = 1920f / 2.39f
        assertEquals(((1080f - pictureH) / 2f).toInt().toFloat(), m.top.toFloat(), 1f)
        assertEquals(m.top.toFloat(), m.bottom.toFloat(), 1f)
        assertEquals(0, m.left)
        assertEquals(0, m.right)
    }

    @Test
    fun fullScreenVideoHasNoMargins() {
        val px = TheaterSubtitlePlacement.videoRectPx(UvRect.FULL, 1920, 1080)
        assertEquals(TheaterSubtitlePlacement.Margins(0, 0, 0, 0), TheaterSubtitlePlacement.assMargins(px, 1920, 1080))
    }

    @Test
    fun emptyOrInvalidRectHasNoMargins() {
        assertNull(TheaterSubtitlePlacement.assMargins(TheaterSubtitlePlacement.PxRect(10f, 10f, 10f, 20f), 1920, 1080))
        assertNull(TheaterSubtitlePlacement.assMargins(TheaterSubtitlePlacement.PxRect(0f, Float.NaN, 10f, 20f), 1920, 1080))
        assertNull(TheaterSubtitlePlacement.assMargins(TheaterSubtitlePlacement.PxRect(0f, 0f, 10f, 20f), 0, 1080))
    }

    @Test
    fun stereoEyeRectMatchesTheScreenQuad() {
        // FSBS 3840x1080: each eye is 16:9 and fills the 16:9 screen, as XrTheater letterboxes the screen quad.
        val eyeAspect = StereoMath.eyeAspect(3840f / 1080f, StereoPacking.SBS_FULL)
        val rect = ScreenRig.fitContent(eyeAspect, 16f / 9f)
        val m = TheaterSubtitlePlacement.assMargins(TheaterSubtitlePlacement.videoRectPx(rect, 1920, 1080), 1920, 1080)
        assertEquals(TheaterSubtitlePlacement.Margins(0, 0, 0, 0), m)
    }

    @Test
    fun assStorageUsesTheEyeDisplayAspect() {
        val fsbs = StereoMath.eyeAspect(3840f / 1080f, StereoPacking.SBS_FULL)
        assertEquals(1920 to 1080, TheaterSubtitlePlacement.assStorageSize(3840, 1080, StereoPacking.SBS_FULL, fsbs))
        val hsbs = StereoMath.eyeAspect(1920f / 1080f, StereoPacking.SBS_HALF)
        assertEquals(1920 to 1080, TheaterSubtitlePlacement.assStorageSize(1920, 1080, StereoPacking.SBS_HALF, hsbs))
        val ftb = StereoMath.eyeAspect(1920f / 2160f, StereoPacking.TB_FULL)
        assertEquals(3840 to 2160, TheaterSubtitlePlacement.assStorageSize(1920, 2160, StereoPacking.TB_FULL, ftb))
    }

    @Test
    fun monoAndFrameSequentialKeepThePlayerSize() {
        assertNull(TheaterSubtitlePlacement.assStorageSize(1920, 1080, StereoPacking.MONO, 16f / 9f))
        assertNull(TheaterSubtitlePlacement.assStorageSize(1920, 1080, StereoPacking.FRAME_SEQUENTIAL, 16f / 9f))
        assertNull(TheaterSubtitlePlacement.assStorageSize(0, 1080, StereoPacking.SBS_FULL, 16f / 9f))
    }

    @Test
    fun tvTextSizeIsTheSameShareOfFrameHeightAsOnA1080pTv() {
        // 24 sp at 100 % on a 540 dp (1080 px at 2x) TV = 48 px of 1080 = 4.44 %.
        assertEquals(48f, TheaterSubtitlePlacement.tvTextSizePx(24f, 100, 1080), 1e-3f)
        // A 3072 px tall panel (1536 dp at 2x) gets the same share, and 150 % is a relative multiplier.
        assertEquals(24f * 3072 / 540f, TheaterSubtitlePlacement.tvTextSizePx(24f, 100, 3072), 1e-3f)
        assertEquals(1.5f * TheaterSubtitlePlacement.tvTextSizePx(24f, 100, 3072),
            TheaterSubtitlePlacement.tvTextSizePx(24f, 150, 3072), 1e-3f)
        assertEquals(0f, TheaterSubtitlePlacement.tvTextSizePx(24f, 100, 0), 0f)
    }

    @Test
    fun handlerMarginsAreComparedWithOurs() {
        val ours = TheaterSubtitlePlacement.Margins(top = 1, bottom = 2, left = 3, right = 4)
        assertFalse(ours.differsFrom(intArrayOf(1, 2, 3, 4)))
        assertTrue(ours.differsFrom(intArrayOf(0, 0, 0, 0)), "the 2D window set its own")
        assertTrue(ours.differsFrom(intArrayOf(1, 2, 3, 5)))
        assertFalse(ours.differsFrom(null), "unknown: leave them")
    }

    /** The theater reads these private fields of the libass AAR; a renamed one must show up here. */
    @Test
    fun libassHandlerStillHasTheReflectedFields() {
        val handler = com.nuvio.tv.libass.media.AssHandler::class.java
        assertEquals(IntArray::class.java, handler.getDeclaredField("margins").type)
        handler.getDeclaredField("videoFrameMetadataListener")
    }
}

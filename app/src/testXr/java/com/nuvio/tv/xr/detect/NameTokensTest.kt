package com.nuvio.tv.xr.detect

import com.nuvio.tv.xr.detect.DetectionSource.FILENAME
import com.nuvio.tv.xr.detect.Projection.CUBEMAP_3X2
import com.nuvio.tv.xr.detect.Projection.CUBEMAP_6X1
import com.nuvio.tv.xr.detect.Projection.EAC
import com.nuvio.tv.xr.detect.Projection.ERP_180
import com.nuvio.tv.xr.detect.Projection.ERP_360
import com.nuvio.tv.xr.detect.Projection.FISHEYE_180
import com.nuvio.tv.xr.detect.Projection.FISHEYE_190
import com.nuvio.tv.xr.detect.Projection.FISHEYE_200
import com.nuvio.tv.xr.detect.Projection.FISHEYE_220
import com.nuvio.tv.xr.detect.Projection.FLAT
import com.nuvio.tv.xr.detect.Projection.HEQ_180
import com.nuvio.tv.xr.detect.StereoLayout.MONO
import com.nuvio.tv.xr.detect.StereoLayout.SBS_FULL
import com.nuvio.tv.xr.detect.StereoLayout.SBS_HALF
import com.nuvio.tv.xr.detect.StereoLayout.TB_FULL
import com.nuvio.tv.xr.detect.StereoLayout.TB_HALF
import kotlin.test.Test
import kotlin.test.assertEquals

/** Token table: positive and negative cases. */
class NameTokensTest {

    private fun detect(name: String, w: Int? = null, h: Int? = null) =
        FormatDetector.detect(DetectionInput.of(StreamMetadata(width = w, height = h), filename = name))

    private fun assertLayout(expected: StereoLayout, name: String, w: Int? = 1920, h: Int? = 1080) {
        val r = detect(name, w, h)
        assertEquals(expected, r.layout, "$name ${w}x$h -> $r")
        if (expected != MONO) assertEquals(FILENAME, r.source, "$name -> $r")
    }

    private fun assertProjection(expected: Projection, expectedLayout: StereoLayout, name: String, w: Int?, h: Int?) {
        val r = detect(name, w, h)
        assertEquals(expected to expectedLayout, r.projection to r.layout, "$name ${w}x$h -> $r")
    }

    @Test
    fun strongHalfSbsTokens() {
        for (n in listOf(
            "Movie.2010.HSBS.1080p.mkv", "Movie.2010.Half-SBS.1080p.mkv", "Movie 2010 Half SBS 1080p", "Movie.2010.H-SBS.mkv",
            "Movie_2010_HalfSBS.mkv", "movie.2010.hsbs.mkv", "Movie [3D] [H-SBS]", "Movie (Half Side by Side).mkv",
        )) assertLayout(SBS_HALF, n)
        // Explicit half wins over a full-looking frame.
        assertLayout(SBS_HALF, "Movie.HSBS.mkv", 3840, 1080)
    }

    @Test
    fun strongFullSbsTokens() {
        for (n in listOf("Movie.FSBS.mkv", "Movie.Full-SBS.mkv", "Movie Full SBS", "Movie.F-SBS.mkv", "Movie.FullSBS.mkv")) {
            assertLayout(SBS_FULL, n)
        }
    }

    @Test
    fun strongTopBottomTokens() {
        for (n in listOf("Movie.HOU.mkv", "Movie.H-OU.mkv", "Movie.Half-OU.mkv", "Movie.HTB.mkv", "Movie.H-TB.mkv", "Movie.Half.TAB.mkv")) {
            assertLayout(TB_HALF, n)
        }
        for (n in listOf("Movie.FTB.mkv", "Movie.Full-OU.mkv", "Movie.F-TB.mkv", "Movie.Full.TAB.mkv")) assertLayout(TB_FULL, n)
    }

    @Test
    fun deoVrDirectionTokens() {
        // "_3dh" / "_3dv" = horizontal / vertical stereo; half vs full from the frame.
        assertLayout(SBS_HALF, "clip_3dh.mp4")
        assertLayout(SBS_FULL, "clip_3dh.mp4", 3840, 1080)
        assertLayout(TB_HALF, "clip_3dv.mp4")
        assertLayout(TB_FULL, "clip_3dv.mp4", 1920, 2160)
    }

    @Test
    fun weakLayoutTokensNeedContextOrAspect() {
        // With 3D / VR context.
        assertLayout(SBS_HALF, "Movie.3D.SBS.1080p.mkv")
        assertLayout(SBS_FULL, "Movie.3D.SBS.1080p.mkv", 3840, 1080)
        assertLayout(TB_HALF, "Movie.3D.OU.mkv")
        assertLayout(TB_FULL, "Movie.3D.TAB.mkv", 1920, 2160)
        assertLayout(TB_HALF, "Movie.3D.TB.mkv")
        assertLayout(SBS_HALF, "Movie 3D Side by Side")
        // Alone on a 16:9 frame: not enough (SBS is also a TV network, OU is French "or").
        assertLayout(MONO, "Running.Man.E500.SBS.720p.mkv", 1280, 720)
        assertLayout(MONO, "Tout.ou.rien.2020.1080p.mkv")
        assertLayout(MONO, "Movie.TAB.1080p.mkv")
        // Alone, but the frame is clearly full-packed.
        assertLayout(SBS_FULL, "Movie.SBS.mkv", 3840, 1080)
        assertLayout(TB_FULL, "Movie.OU.mkv", 1920, 2160)
        // Unconfirmed weak tokens are reported as hints.
        val r = detect("Movie.SBS.1080p.mkv", 1920, 1080)
        assertEquals(DetectionConfidence.LOW, r.confidence)
        assertEquals(listOf("SBS? (FILENAME)"), r.hints)
    }

    @Test
    fun eyeOrderTokens() {
        val rl = detect("clip_180_RL.mp4", 3840, 1920)
        assertEquals(SBS_FULL to EyeOrder.RIGHT_FIRST, rl.layout to rl.eyeOrder)
        val lr = detect("clip_180_LR.mp4", 3840, 1920)
        assertEquals(SBS_FULL to EyeOrder.LEFT_FIRST, lr.layout to lr.eyeOrder)
        assertEquals(EyeOrder.LEFT_FIRST, detect("Movie.3D.HSBS.mkv").eyeOrder)
    }

    @Test
    fun bare3dIsWeak() {
        // A film called "... 3D" in 2D.
        val r = detect("Piranha.3D.2010.1080p.BluRay.x264.mkv", 1920, 1080)
        assertEquals(MONO to DetectionSource.DEFAULT, r.layout to r.source)
        assertEquals(listOf("3D (FILENAME)"), r.hints)
        // 3D plus a double-width / double-height frame.
        assertLayout(SBS_FULL, "Piranha.3D.2010.mkv", 3840, 1080)
        assertLayout(TB_FULL, "Piranha.3D.2010.mkv", 1920, 2160)
        assertLayout(MONO, "Jaws.3-D.1983.mkv", 1920, 800)
        // No frame size: no packing.
        assertLayout(MONO, "Piranha.3D.2010.mkv", null, null)
    }

    @Test
    fun wordBoundaries() {
        for (n in listOf(
            "SBSX.Show.mkv", "Show.XSBS.mkv", "Hsbsmovie.mkv", "Movie.TABLE.mkv", "Movie.OUT.mkv", "Movie.LRB.mkv", "Movie.TBS.mkv",
            "Movie3D.mkv", "Movie.3DS.mkv", "Movie.360p.mkv", "Movie.1080p.DDP5.1.EAC3.mkv", "Movie.E-AC-3.mkv", "Movie.EAC-3.mkv",
            "Fisheyes.mkv", "Movie.VR1800.mkv", "Movie.2024.HDR10.x265.mkv",
        )) {
            val r = detect(n, 3840, 1920)
            assertEquals(MONO to FLAT, r.layout to r.projection, "$n -> $r")
        }
    }

    @Test
    fun sizesAndResolutionsAreNotProjections() {
        for (n in listOf("Movie 360 MB", "Movie.640x360.mkv", "Movie [180 min]", "Movie 1.2 TB")) {
            val r = detect(n, 3840, 1920)
            assertEquals(MONO to FLAT, r.layout to r.projection, "$n -> $r")
        }
    }

    @Test
    fun projectionTokens() {
        assertProjection(ERP_180, SBS_FULL, "clip.VR180.mkv", 3840, 1920)
        assertProjection(HEQ_180, MONO, "clip.VR180.mkv", 1920, 1920)
        assertProjection(ERP_180, SBS_FULL, "clip_180x180_3dh_LR.mp4", 3840, 1920)
        assertProjection(ERP_360, MONO, "clip.VR360.mkv", 3840, 1920)
        assertProjection(ERP_360, TB_FULL, "clip.360VR.mkv", 2880, 2880)
        assertProjection(ERP_360, MONO, "clip.equirect.mkv", 3840, 1920)
        assertProjection(ERP_180, SBS_FULL, "clip.equirectangular.180.mkv", 3840, 1920)
        assertProjection(EAC, MONO, "clip.360.EAC.mkv", 3072, 2048)
        assertProjection(CUBEMAP_3X2, MONO, "clip.cubemap.mkv", 3072, 2048)
        assertProjection(CUBEMAP_6X1, MONO, "clip.cubemap.6x1.mkv", 6144, 1024)
        assertProjection(FISHEYE_180, SBS_FULL, "clip_FISHEYE.mp4", 3840, 1920)
        assertProjection(FISHEYE_190, SBS_FULL, "clip_fisheye190.mp4", 3840, 1920)
        assertProjection(FISHEYE_190, SBS_FULL, "clip_RF52.mp4", 3840, 1920)
        assertProjection(FISHEYE_200, SBS_FULL, "clip_MKX200.mp4", 3840, 1920)
        assertProjection(FISHEYE_220, SBS_FULL, "clip_MKX220.mp4", 3840, 1920)
        assertProjection(FISHEYE_220, SBS_FULL, "clip_VRCA220.mp4", 3840, 1920)
        assertProjection(FISHEYE_200, SBS_FULL, "clip Fisheye 200", 3840, 1920)
    }

    @Test
    fun bareDegreesAreWeak() {
        // Aspect fits the projection.
        assertProjection(ERP_360, MONO, "Movie.2024.360.mkv", 3840, 1920)
        assertProjection(HEQ_180, MONO, "clip_180.mp4", 1920, 1920)
        assertProjection(ERP_180, SBS_FULL, "clip_180.mp4", 3840, 1920)
        // Context in the same name.
        assertProjection(ERP_360, TB_FULL, "Movie.360.3D.TB.mkv", 1920, 1080)
        // No support: a 16:9 film called "... 360".
        val r = detect("Hotel.360.2019.1080p.mkv", 1920, 1080)
        assertEquals(MONO to FLAT, r.layout to r.projection)
        assertEquals(listOf("360? (FILENAME)"), r.hints)
    }

    @Test
    fun specificProjectionBeatsGenericDegrees() {
        assertProjection(CUBEMAP_3X2, MONO, "Movie.2024.360.CUBEMAP.mkv", 3072, 2048)
        assertProjection(FISHEYE_190, SBS_FULL, "Movie.2024.FISHEYE190.3D.SBS.mkv", 3840, 1920)
        assertProjection(HEQ_180, MONO, "Movie.VR180.HEQ.mkv", 1920, 1920)
    }

    @Test
    fun oldTokenNamesWereDetectedByFilename() {
        assertEquals(StereoLayout.SBS_HALF, detect("hsbs_1920x1080_nometa.mkv", 1920, 1080).layout)
        assertEquals(StereoLayout.TB_FULL, detect("ftb_1920x2160_nometa.mkv", 1920, 2160).layout)
        val fish = detect("fisheye190_sbs_3840x1920_nometa.mkv", 3840, 1920)
        assertEquals(StereoLayout.SBS_FULL to Projection.FISHEYE_190, fish.layout to fish.projection)
        assertEquals(Projection.EAC, detect("eac_mono_3072x2048_nometa.mkv", 3072, 2048).projection)
    }
    @Test
    fun tokenizer() {
        assertEquals(listOf("MOVIE", "2024", "3D", "HALF", "SBS", "1080P", "MKV"), NameTokens.tokenize("Movie.2024.3D.Half-SBS.1080p.mkv"))
        assertEquals(listOf("A", "B", "C"), NameTokens.tokenize("  a__b--c  "))
        assertEquals(emptyList(), NameTokens.tokenize("..."))
    }
}

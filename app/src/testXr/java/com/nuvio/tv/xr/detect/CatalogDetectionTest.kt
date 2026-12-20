package com.nuvio.tv.xr.detect

import com.nuvio.tv.xr.detect.DetectionSource.DEFAULT
import com.nuvio.tv.xr.detect.DetectionSource.FILENAME
import com.nuvio.tv.xr.detect.DetectionSource.METADATA
import com.nuvio.tv.xr.detect.Projection.CUBEMAP_3X2
import com.nuvio.tv.xr.detect.Projection.EAC
import com.nuvio.tv.xr.detect.Projection.ERP_180
import com.nuvio.tv.xr.detect.Projection.ERP_360
import com.nuvio.tv.xr.detect.Projection.FISHEYE_180
import com.nuvio.tv.xr.detect.Projection.FISHEYE_190
import com.nuvio.tv.xr.detect.Projection.FISHEYE_200
import com.nuvio.tv.xr.detect.Projection.FLAT
import com.nuvio.tv.xr.detect.Projection.HEQ_180
import com.nuvio.tv.xr.detect.StereoLayout.MONO
import com.nuvio.tv.xr.detect.StereoLayout.MVC
import com.nuvio.tv.xr.detect.StereoLayout.MV_HEVC
import com.nuvio.tv.xr.detect.StereoLayout.SBS_FULL
import com.nuvio.tv.xr.detect.StereoLayout.SBS_HALF
import com.nuvio.tv.xr.detect.StereoLayout.TB_FULL
import com.nuvio.tv.xr.detect.StereoLayout.TB_HALF
import com.nuvio.tv.xr.detect.DetectionTestData.LR
import com.nuvio.tv.xr.detect.DetectionTestData.TB
import com.nuvio.tv.xr.detect.DetectionTestData.VR180_BOUND
import com.nuvio.tv.xr.detect.DetectionTestData.mkvCubemap
import com.nuvio.tv.xr.detect.DetectionTestData.mkvEqui
import com.nuvio.tv.xr.detect.DetectionTestData.mp4ProjEqui
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One test per row of TESTING-media.md §5 (`xr-scripts/catalog.json`, 87 items), with the expected detection.
 *
 * Inputs model what the app sees for each file: frame size, the container metadata it carries (`*_meta_*`: MKV
 * StereoMode/ProjectionPrivate via mkvmerge, MP4 st3d/sv3d via spatial-media; see `xr-scripts/make_test_media.sh`),
 * codec markers for MV-HEVC/MVC (Media3 `video/mv-hevc`; NAL 20 / PID 0x1012 / SSIF from P4.3 probes), and the
 * file's own name (its catalog basename) on every row. The bare "nometa" files have neutral names (`clip02_1920x1080_nometa.mkv`,
 * P3.2b) so they exercise "no metadata, no token: 2D"; [filenameMatchesCatalogJson]
 * keeps every row's file name and `xr-scripts/catalog.json` in step.
 */
@RunWith(Parameterized::class)
class CatalogDetectionTest(private val row: Row) {

    data class Row(
        val id: String,
        val metadata: StreamMetadata,
        val filename: String,
        val layout: StereoLayout,
        val projection: Projection,
        val source: DetectionSource,
    ) {
        override fun toString() = id
    }

    @Test
    fun expectedDetection() {
        val result = FormatDetector.detect(DetectionInput.of(row.metadata, filename = row.filename))
        assertEquals(Triple(row.layout, row.projection, row.source), Triple(result.layout, result.projection, result.source), "${row.id}: $result")
    }

    /**
     * `device.sh play` passes the catalog title to the app, where it is a name hint (source TITLE). Detection with the
     * title added must give the same layout and projection for every row, so no title can leak a stereo/VR token.
     */
    @Test
    fun catalogTitleDoesNotChangeDetection() {
        val json = listOf("../xr-scripts/catalog.json", "xr-scripts/catalog.json").map(::File).firstOrNull { it.isFile }
        assumeTrue("catalog.json not found", json != null)
        val title = Regex(""""id": "${Regex.escape(row.id)}",\s*"title": "((?:[^"\\]|\\.)*)"""").find(json!!.readText())?.groupValues?.get(1)
        assertTrue(title != null, "${row.id}: not in catalog.json")
        val result = FormatDetector.detect(DetectionInput.of(row.metadata, filename = row.filename, title = title))
        assertEquals(Pair(row.layout, row.projection), Pair(result.layout, result.projection), "${row.id}: title \"$title\" changed detection: $result")
        if (row.source == DEFAULT) assertEquals(DEFAULT, result.source, "${row.id}: title \"$title\" gave a name hint: $result")
    }

    /** The row's file name is the basename of its `path` in `xr-scripts/catalog.json` (skipped when run outside the repo). */
    @Test
    fun filenameMatchesCatalogJson() {
        val json = listOf("../xr-scripts/catalog.json", "xr-scripts/catalog.json").map(::File).firstOrNull { it.isFile }
        assumeTrue("catalog.json not found", json != null)
        val path = Regex(""""id": "${Regex.escape(row.id)}",\s*"title": "(?:[^"\\]|\\.)*",\s*"path": "([^"]+)"""").find(json!!.readText())?.groupValues?.get(1)
        assertTrue(path != null, "${row.id}: not in catalog.json")
        assertEquals(path!!.substringAfterLast('/'), row.filename, "${row.id}: file name differs from catalog.json path $path")
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun rows(): List<Row> = ROWS

        val ROWS = listOf(
        Row("2d_1080p_h264_mp4", StreamMetadata(width = 1920, height = 1080), "ref_1080p_h264_sdr_30fps.mp4", MONO, FLAT, DEFAULT),
        Row("2d_1080p_h264_mkv", StreamMetadata(width = 1920, height = 1080), "ref_1080p_h264_sdr_30fps.mkv", MONO, FLAT, DEFAULT),
        Row("2d_2160p_hevc_sdr", StreamMetadata(width = 3840, height = 2160), "ref_2160p_hevc_sdr_30fps.mp4", MONO, FLAT, DEFAULT),
        Row("2d_2160p_hevc_hdr10", StreamMetadata(width = 3840, height = 2160), "ref_2160p_hevc_hdr10_30fps.mp4", MONO, FLAT, DEFAULT),
        Row("2d_2160p_hevc_hlg", StreamMetadata(width = 3840, height = 2160), "ref_2160p_hevc_hlg_30fps.mp4", MONO, FLAT, DEFAULT),
        Row("2d_fps_23_976", StreamMetadata(width = 1920, height = 1080), "fps_23.976_1080p.mp4", MONO, FLAT, DEFAULT),
        Row("2d_fps_25", StreamMetadata(width = 1920, height = 1080), "fps_25_1080p.mp4", MONO, FLAT, DEFAULT),
        Row("2d_fps_29_97", StreamMetadata(width = 1920, height = 1080), "fps_29.97_1080p.mp4", MONO, FLAT, DEFAULT),
        Row("2d_fps_59_94", StreamMetadata(width = 1920, height = 1080), "fps_59.94_1080p.mp4", MONO, FLAT, DEFAULT),
        Row("real_bbb_1080p", StreamMetadata(width = 1920, height = 1080), "bbb_1080p_60s.mp4", MONO, FLAT, DEFAULT),
        Row("3d_fsbs_nometa", StreamMetadata(width = 3840, height = 1080), "clip01_3840x1080_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("3d_fsbs_meta_mkv", StreamMetadata(width = 3840, height = 1080, stereoMode = LR), "fsbs_3840x1080_meta.mkv", SBS_FULL, FLAT, METADATA),
        Row("3d_hsbs_nometa", StreamMetadata(width = 1920, height = 1080), "clip02_1920x1080_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("3d_hsbs_meta_mkv", StreamMetadata(width = 1920, height = 1080, stereoMode = LR), "hsbs_1920x1080_meta.mkv", SBS_HALF, FLAT, METADATA),
        Row("3d_ftb_nometa", StreamMetadata(width = 1920, height = 2160), "clip03_1920x2160_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("3d_ftb_meta_mkv", StreamMetadata(width = 1920, height = 2160, stereoMode = TB), "ftb_1920x2160_meta.mkv", TB_FULL, FLAT, METADATA),
        Row("3d_htb_nometa", StreamMetadata(width = 1920, height = 1080), "clip04_1920x1080_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("3d_htb_meta_mkv", StreamMetadata(width = 1920, height = 1080, stereoMode = TB), "htb_1920x1080_meta.mkv", TB_HALF, FLAT, METADATA),
        Row("3d_fsbs_meta_mp4", StreamMetadata(width = 3840, height = 1080, stereoMode = LR), "fsbs_3840x1080_meta.mp4", SBS_FULL, FLAT, METADATA),
        Row("3d_hsbs_meta_mp4", StreamMetadata(width = 1920, height = 1080, stereoMode = LR), "hsbs_1920x1080_meta.mp4", SBS_HALF, FLAT, METADATA),
        Row("3d_ftb_meta_mp4", StreamMetadata(width = 1920, height = 2160, stereoMode = TB), "ftb_1920x2160_meta.mp4", TB_FULL, FLAT, METADATA),
        Row("3d_htb_meta_mp4", StreamMetadata(width = 1920, height = 1080, stereoMode = TB), "htb_1920x1080_meta.mp4", TB_HALF, FLAT, METADATA),
        Row("3d_token_hsbs", StreamMetadata(width = 1920, height = 1080), "Movie.2024.3D.HSBS.1080p.mkv", SBS_HALF, FLAT, FILENAME),
        Row("3d_token_halfsbs", StreamMetadata(width = 1920, height = 1080), "Movie.2024.3D.Half-SBS.1080p.mkv", SBS_HALF, FLAT, FILENAME),
        Row("3d_token_fsbs", StreamMetadata(width = 3840, height = 1080), "Movie.2024.3D.FSBS.1080p.mkv", SBS_FULL, FLAT, FILENAME),
        Row("3d_token_sbs", StreamMetadata(width = 3840, height = 1080), "Movie.2024.3D.SBS.1080p.mkv", SBS_FULL, FLAT, FILENAME),
        Row("3d_token_htb", StreamMetadata(width = 1920, height = 1080), "Movie.2024.3D.HTB.1080p.mkv", TB_HALF, FLAT, FILENAME),
        Row("3d_token_hou", StreamMetadata(width = 1920, height = 1080), "Movie.2024.3D.H-OU.1080p.mkv", TB_HALF, FLAT, FILENAME),
        Row("3d_token_ftb", StreamMetadata(width = 1920, height = 2160), "Movie.2024.3D.FTB.1080p.mkv", TB_FULL, FLAT, FILENAME),
        Row("3d_token_tab", StreamMetadata(width = 1920, height = 2160), "Movie.2024.3D.TAB.1080p.mkv", TB_FULL, FLAT, FILENAME),
        Row("3d_mvhevc_1080p", StreamMetadata(width = 1920, height = 1080, codecMarkers = setOf(CodecMarker.MV_HEVC_MIME)), "mvhevc_1080p_labelled.mov", MV_HEVC, FLAT, METADATA),
        Row("3d_mvhevc_fate", StreamMetadata(codecMarkers = setOf(CodecMarker.MV_HEVC_MIME)), "fate_hevc_multiview.mov", MV_HEVC, FLAT, METADATA),
        Row("3d_mvhevc_fate_annexb", StreamMetadata(codecMarkers = setOf(CodecMarker.MV_HEVC_LAYER1_NAL)), "fate_hevc_frame-packing-multiview.hevc", MV_HEVC, FLAT, METADATA),
        Row("mvc_itu_mvcnv_2", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), "MVCNV-2.264", MVC, FLAT, METADATA),
        Row("mvc_itu_mvcnv_3", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), "MVCNV-3.264", MVC, FLAT, METADATA),
        Row("mvc_itu_mvcds_4", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), "MVCDS-4.264", MVC, FLAT, METADATA),
        Row("mvc_itu_mvcsps_1", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), "MVCSPS-1.264", MVC, FLAT, METADATA),
        Row("mvc_itu_mvcict_1", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), "MVCICT-1.264", MVC, FLAT, METADATA),
        Row("mvc_itu_mvcrp_3", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), "MVCRP_3.264", MVC, FLAT, METADATA),
        Row("mvc_itu_mvcnv1", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), "MVCNV1.264", MVC, FLAT, METADATA),
        Row("mvc_ssif_small", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_SSIF, CodecMarker.MVC_PID_1012)), "ffmpeg_3D_small-00000.ssif", MVC, FLAT, METADATA),
        Row("mvc_mts_999", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_PID_1012, CodecMarker.MVC_NAL20)), "ffmpeg_3D_999.MTS", MVC, FLAT, METADATA),
        Row("mvc_trailer_mts", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_PID_1012, CodecMarker.MVC_NAL20)), "ffmpeg_Trailer_3D_MVC.mts", MVC, FLAT, METADATA),
        // P4.3: the xr extractor marks the rewritten MKV MVC track (MvStereoInfo -> MVC_NAL20).
        Row("mvc_trailer_mkv", StreamMetadata(width = 1920, height = 1080, codecMarkers = setOf(CodecMarker.MVC_NAL20)), "mvc_trailer_40s.mkv", MVC, FLAT, METADATA),
        Row("3d_sisvel_tile", StreamMetadata(width = 1920, height = 1080), "ffmpeg_3D_Sisvel3DTile.ts", MONO, FLAT, DEFAULT),
        Row("3d_lg_cinema", StreamMetadata(width = 1920, height = 1080), "ffmpeg_3D_lg_cinema_3d_world_2-DWEU.m2ts", MONO, FLAT, DEFAULT),
        Row("vr_erp360_mono_nometa", StreamMetadata(width = 3840, height = 1920), "clip11_3840x1920_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("vr_erp360_mono_meta_mkv", StreamMetadata(width = 3840, height = 1920, projectionData = mkvEqui(0)), "erp360_mono_3840x1920_meta.mkv", MONO, ERP_360, METADATA),
        Row("vr_erp360_mono_meta_mp4", StreamMetadata(width = 3840, height = 1920, projectionData = mp4ProjEqui(0)), "erp360_mono_3840x1920_meta.mp4", MONO, ERP_360, METADATA),
        Row("vr_erp360_tb_nometa", StreamMetadata(width = 2880, height = 2880), "clip12_2880x2880_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("vr_erp360_tb_meta_mkv", StreamMetadata(width = 2880, height = 2880, stereoMode = TB, projectionData = mkvEqui(0)), "erp360_tb_2880x2880_meta.mkv", TB_FULL, ERP_360, METADATA),
        Row("vr_erp360_tb_meta_mp4", StreamMetadata(width = 2880, height = 2880, stereoMode = TB, projectionData = mp4ProjEqui(0)), "erp360_tb_2880x2880_meta.mp4", TB_FULL, ERP_360, METADATA),
        Row("vr_erp180_sbs_nometa", StreamMetadata(width = 3840, height = 1920), "clip13_3840x1920_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("vr_erp180_sbs_meta_mkv", StreamMetadata(width = 3840, height = 1920, stereoMode = LR, projectionData = mkvEqui(VR180_BOUND)), "erp180_sbs_3840x1920_meta.mkv", SBS_FULL, ERP_180, METADATA),
        Row("vr_erp180_sbs_meta_mp4", StreamMetadata(width = 3840, height = 1920, stereoMode = LR, projectionData = mp4ProjEqui(VR180_BOUND)), "erp180_sbs_3840x1920_meta.mp4", SBS_FULL, ERP_180, METADATA),
        Row("vr_heq180_mono_nometa", StreamMetadata(width = 1920, height = 1920), "clip14_1920x1920_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("vr_heq180_mono_meta_mkv", StreamMetadata(width = 1920, height = 1920, projectionData = mkvEqui(VR180_BOUND)), "heq180_mono_1920x1920_meta.mkv", MONO, HEQ_180, METADATA),
        Row("vr_heq180_mono_meta_mp4", StreamMetadata(width = 1920, height = 1920, projectionData = mp4ProjEqui(VR180_BOUND)), "heq180_mono_1920x1920_meta.mp4", MONO, HEQ_180, METADATA),
        Row("vr_cubemap3x2_nometa", StreamMetadata(width = 3072, height = 2048), "clip15_3072x2048_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("vr_cubemap3x2_meta_mkv", StreamMetadata(width = 3072, height = 2048, projectionData = mkvCubemap()), "cubemap3x2_mono_3072x2048_meta.mkv", MONO, CUBEMAP_3X2, METADATA),
        Row("vr_eac_nometa", StreamMetadata(width = 3072, height = 2048), "clip16_3072x2048_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("vr_fisheye180_nometa", StreamMetadata(width = 3840, height = 1920), "clip17_3840x1920_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("vr_fisheye190_nometa", StreamMetadata(width = 3840, height = 1920), "clip18_3840x1920_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("vr_fisheye200_nometa", StreamMetadata(width = 3840, height = 1920), "clip19_3840x1920_nometa.mkv", MONO, FLAT, DEFAULT),
        Row("vr_erp360_mono_nometa_mp4", StreamMetadata(width = 3840, height = 1920), "clip11_3840x1920_nometa.mp4", MONO, FLAT, DEFAULT),
        Row("vr_erp180_sbs_nometa_mp4", StreamMetadata(width = 3840, height = 1920), "clip13_3840x1920_nometa.mp4", MONO, FLAT, DEFAULT),
        Row("vr_token_360", StreamMetadata(width = 3840, height = 1920), "Movie.2024.360.mkv", MONO, ERP_360, FILENAME),
        Row("vr_token_360_3d_tb", StreamMetadata(width = 2880, height = 2880), "Movie.2024.360.3D.TB.mkv", TB_FULL, ERP_360, FILENAME),
        Row("vr_token_vr180_3d_sbs", StreamMetadata(width = 3840, height = 1920), "Movie.2024.VR180.3D.SBS.mkv", SBS_FULL, ERP_180, FILENAME),
        Row("vr_token_vr180_heq", StreamMetadata(width = 1920, height = 1920), "Movie.2024.VR180.HEQ.mkv", MONO, HEQ_180, FILENAME),
        Row("vr_token_360_cubemap", StreamMetadata(width = 3072, height = 2048), "Movie.2024.360.CUBEMAP.mkv", MONO, CUBEMAP_3X2, FILENAME),
        Row("vr_token_360_eac", StreamMetadata(width = 3072, height = 2048), "Movie.2024.360.EAC.mkv", MONO, EAC, FILENAME),
        Row("vr_token_fisheye180_3d_sbs", StreamMetadata(width = 3840, height = 1920), "Movie.2024.FISHEYE180.3D.SBS.mkv", SBS_FULL, FISHEYE_180, FILENAME),
        Row("vr_token_fisheye190_3d_sbs", StreamMetadata(width = 3840, height = 1920), "Movie.2024.FISHEYE190.3D.SBS.mkv", SBS_FULL, FISHEYE_190, FILENAME),
        Row("vr_token_mkx200_3d_sbs", StreamMetadata(width = 3840, height = 1920), "Movie.2024.MKX200.3D.SBS.mkv", SBS_FULL, FISHEYE_200, FILENAME),
        Row("vr_cubemap_atlas", StreamMetadata(), "labelled_faces_atlas.png", MONO, FLAT, DEFAULT),
        Row("ambi_aac_meta", StreamMetadata(projectionData = mp4ProjEqui(0)), "ambi_foa_erp360_aac.mp4", MONO, ERP_360, METADATA),
        Row("ambi_aac_nometa", StreamMetadata(), "ambi_foa_erp360_aac_nometa.mp4", MONO, FLAT, DEFAULT),
        Row("ambi_opus_meta", StreamMetadata(projectionData = mp4ProjEqui(0)), "ambi_foa_erp360_opus.mp4", MONO, ERP_360, METADATA),
        Row("ambi_opus_nometa", StreamMetadata(), "ambi_foa_erp360_opus_nometa.mp4", MONO, FLAT, DEFAULT),
        Row("ambi_hl_meta", StreamMetadata(projectionData = mp4ProjEqui(0)), "ambi_foa_headlocked_erp360_opus.mp4", MONO, ERP_360, METADATA),
        Row("ambi_hl_nometa", StreamMetadata(), "ambi_foa_headlocked_erp360_opus_nometa.mp4", MONO, FLAT, DEFAULT),
        Row("sub_ext_srt", StreamMetadata(width = 1920, height = 1080), "sub_ext_srt.mp4", MONO, FLAT, DEFAULT),
        Row("sub_srt_file", StreamMetadata(width = 1920, height = 1080), "sub_ext_srt.en.srt", MONO, FLAT, DEFAULT),
        Row("sub_ass_embedded", StreamMetadata(width = 1920, height = 1080), "sub_ass_embedded.mkv", MONO, FLAT, DEFAULT),
        Row("sub_pgs_embedded", StreamMetadata(width = 1920, height = 1080), "sub_pgs_embedded.mkv", MONO, FLAT, DEFAULT),
        Row("sub_multi_embedded", StreamMetadata(width = 1920, height = 1080), "sub_multi_embedded.mkv", MONO, FLAT, DEFAULT),
        Row("sub_ass_file", StreamMetadata(width = 1920, height = 1080), "styled.ass", MONO, FLAT, DEFAULT),
        )
    }
}

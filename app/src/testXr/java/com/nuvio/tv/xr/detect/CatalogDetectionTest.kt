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
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.assertEquals

/**
 * One test per row of TESTING-media.md §5 (`xr-scripts/catalog.json`, 87 items), with the expected detection.
 *
 * Inputs model what the app sees for each file: frame size, the container metadata it carries (`*_meta_*`: MKV
 * StereoMode/ProjectionPrivate via mkvmerge, MP4 st3d/sv3d via spatial-media; see `xr-scripts/make_test_media.sh`),
 * codec markers for MV-HEVC/MVC (Media3 `video/mv-hevc`; NAL 20 / PID 0x1012 / SSIF from P4.3 probes), and the
 * filename only for the "token" rows. The nometa files' own names carry tokens too (`hsbs_1920x1080_nometa.mkv`);
 * the catalog expects "default" for them, so they are tested without a name (see [CatalogFilenameTest]).
 */
@RunWith(Parameterized::class)
class CatalogDetectionTest(private val row: Row) {

    data class Row(
        val id: String,
        val metadata: StreamMetadata,
        val filename: String?,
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

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun rows(): List<Row> = ROWS

        val ROWS = listOf(
        Row("2d_1080p_h264_mp4", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("2d_1080p_h264_mkv", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("2d_2160p_hevc_sdr", StreamMetadata(width = 3840, height = 2160), null, MONO, FLAT, DEFAULT),
        Row("2d_2160p_hevc_hdr10", StreamMetadata(width = 3840, height = 2160), null, MONO, FLAT, DEFAULT),
        Row("2d_2160p_hevc_hlg", StreamMetadata(width = 3840, height = 2160), null, MONO, FLAT, DEFAULT),
        Row("2d_fps_23_976", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("2d_fps_25", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("2d_fps_29_97", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("2d_fps_59_94", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("real_bbb_1080p", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("3d_fsbs_nometa", StreamMetadata(width = 3840, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("3d_fsbs_meta_mkv", StreamMetadata(width = 3840, height = 1080, stereoMode = LR), null, SBS_FULL, FLAT, METADATA),
        Row("3d_hsbs_nometa", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("3d_hsbs_meta_mkv", StreamMetadata(width = 1920, height = 1080, stereoMode = LR), null, SBS_HALF, FLAT, METADATA),
        Row("3d_ftb_nometa", StreamMetadata(width = 1920, height = 2160), null, MONO, FLAT, DEFAULT),
        Row("3d_ftb_meta_mkv", StreamMetadata(width = 1920, height = 2160, stereoMode = TB), null, TB_FULL, FLAT, METADATA),
        Row("3d_htb_nometa", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("3d_htb_meta_mkv", StreamMetadata(width = 1920, height = 1080, stereoMode = TB), null, TB_HALF, FLAT, METADATA),
        Row("3d_fsbs_meta_mp4", StreamMetadata(width = 3840, height = 1080, stereoMode = LR), null, SBS_FULL, FLAT, METADATA),
        Row("3d_hsbs_meta_mp4", StreamMetadata(width = 1920, height = 1080, stereoMode = LR), null, SBS_HALF, FLAT, METADATA),
        Row("3d_ftb_meta_mp4", StreamMetadata(width = 1920, height = 2160, stereoMode = TB), null, TB_FULL, FLAT, METADATA),
        Row("3d_htb_meta_mp4", StreamMetadata(width = 1920, height = 1080, stereoMode = TB), null, TB_HALF, FLAT, METADATA),
        Row("3d_token_hsbs", StreamMetadata(width = 1920, height = 1080), "Movie.2024.3D.HSBS.1080p.mkv", SBS_HALF, FLAT, FILENAME),
        Row("3d_token_halfsbs", StreamMetadata(width = 1920, height = 1080), "Movie.2024.3D.Half-SBS.1080p.mkv", SBS_HALF, FLAT, FILENAME),
        Row("3d_token_fsbs", StreamMetadata(width = 3840, height = 1080), "Movie.2024.3D.FSBS.1080p.mkv", SBS_FULL, FLAT, FILENAME),
        Row("3d_token_sbs", StreamMetadata(width = 3840, height = 1080), "Movie.2024.3D.SBS.1080p.mkv", SBS_FULL, FLAT, FILENAME),
        Row("3d_token_htb", StreamMetadata(width = 1920, height = 1080), "Movie.2024.3D.HTB.1080p.mkv", TB_HALF, FLAT, FILENAME),
        Row("3d_token_hou", StreamMetadata(width = 1920, height = 1080), "Movie.2024.3D.H-OU.1080p.mkv", TB_HALF, FLAT, FILENAME),
        Row("3d_token_ftb", StreamMetadata(width = 1920, height = 2160), "Movie.2024.3D.FTB.1080p.mkv", TB_FULL, FLAT, FILENAME),
        Row("3d_token_tab", StreamMetadata(width = 1920, height = 2160), "Movie.2024.3D.TAB.1080p.mkv", TB_FULL, FLAT, FILENAME),
        Row("3d_mvhevc_1080p", StreamMetadata(width = 1920, height = 1080, codecMarkers = setOf(CodecMarker.MV_HEVC_MIME)), null, MV_HEVC, FLAT, METADATA),
        Row("3d_mvhevc_fate", StreamMetadata(codecMarkers = setOf(CodecMarker.MV_HEVC_MIME)), null, MV_HEVC, FLAT, METADATA),
        Row("3d_mvhevc_fate_annexb", StreamMetadata(codecMarkers = setOf(CodecMarker.MV_HEVC_LAYER1_NAL)), null, MV_HEVC, FLAT, METADATA),
        Row("mvc_itu_mvcnv_2", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), null, MVC, FLAT, METADATA),
        Row("mvc_itu_mvcnv_3", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), null, MVC, FLAT, METADATA),
        Row("mvc_itu_mvcds_4", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), null, MVC, FLAT, METADATA),
        Row("mvc_itu_mvcsps_1", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), null, MVC, FLAT, METADATA),
        Row("mvc_itu_mvcict_1", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), null, MVC, FLAT, METADATA),
        Row("mvc_itu_mvcrp_3", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), null, MVC, FLAT, METADATA),
        Row("mvc_itu_mvcnv1", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MVC_SUBSET_SPS)), null, MVC, FLAT, METADATA),
        Row("mvc_ssif_small", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_SSIF, CodecMarker.MVC_PID_1012)), null, MVC, FLAT, METADATA),
        Row("mvc_mts_999", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_PID_1012, CodecMarker.MVC_NAL20)), null, MVC, FLAT, METADATA),
        Row("mvc_trailer_mts", StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_PID_1012, CodecMarker.MVC_NAL20)), null, MVC, FLAT, METADATA),
        Row("3d_sisvel_tile", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("3d_lg_cinema", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("vr_erp360_mono_nometa", StreamMetadata(width = 3840, height = 1920), null, MONO, FLAT, DEFAULT),
        Row("vr_erp360_mono_meta_mkv", StreamMetadata(width = 3840, height = 1920, projectionData = mkvEqui(0)), null, MONO, ERP_360, METADATA),
        Row("vr_erp360_mono_meta_mp4", StreamMetadata(width = 3840, height = 1920, projectionData = mp4ProjEqui(0)), null, MONO, ERP_360, METADATA),
        Row("vr_erp360_tb_nometa", StreamMetadata(width = 2880, height = 2880), null, MONO, FLAT, DEFAULT),
        Row("vr_erp360_tb_meta_mkv", StreamMetadata(width = 2880, height = 2880, stereoMode = TB, projectionData = mkvEqui(0)), null, TB_FULL, ERP_360, METADATA),
        Row("vr_erp360_tb_meta_mp4", StreamMetadata(width = 2880, height = 2880, stereoMode = TB, projectionData = mp4ProjEqui(0)), null, TB_FULL, ERP_360, METADATA),
        Row("vr_erp180_sbs_nometa", StreamMetadata(width = 3840, height = 1920), null, MONO, FLAT, DEFAULT),
        Row("vr_erp180_sbs_meta_mkv", StreamMetadata(width = 3840, height = 1920, stereoMode = LR, projectionData = mkvEqui(VR180_BOUND)), null, SBS_FULL, ERP_180, METADATA),
        Row("vr_erp180_sbs_meta_mp4", StreamMetadata(width = 3840, height = 1920, stereoMode = LR, projectionData = mp4ProjEqui(VR180_BOUND)), null, SBS_FULL, ERP_180, METADATA),
        Row("vr_heq180_mono_nometa", StreamMetadata(width = 1920, height = 1920), null, MONO, FLAT, DEFAULT),
        Row("vr_heq180_mono_meta_mkv", StreamMetadata(width = 1920, height = 1920, projectionData = mkvEqui(VR180_BOUND)), null, MONO, HEQ_180, METADATA),
        Row("vr_heq180_mono_meta_mp4", StreamMetadata(width = 1920, height = 1920, projectionData = mp4ProjEqui(VR180_BOUND)), null, MONO, HEQ_180, METADATA),
        Row("vr_cubemap3x2_nometa", StreamMetadata(width = 3072, height = 2048), null, MONO, FLAT, DEFAULT),
        Row("vr_cubemap3x2_meta_mkv", StreamMetadata(width = 3072, height = 2048, projectionData = mkvCubemap()), null, MONO, CUBEMAP_3X2, METADATA),
        Row("vr_eac_nometa", StreamMetadata(width = 3072, height = 2048), null, MONO, FLAT, DEFAULT),
        Row("vr_fisheye180_nometa", StreamMetadata(width = 3840, height = 1920), null, MONO, FLAT, DEFAULT),
        Row("vr_fisheye190_nometa", StreamMetadata(width = 3840, height = 1920), null, MONO, FLAT, DEFAULT),
        Row("vr_fisheye200_nometa", StreamMetadata(width = 3840, height = 1920), null, MONO, FLAT, DEFAULT),
        Row("vr_erp360_mono_nometa_mp4", StreamMetadata(width = 3840, height = 1920), null, MONO, FLAT, DEFAULT),
        Row("vr_erp180_sbs_nometa_mp4", StreamMetadata(width = 3840, height = 1920), null, MONO, FLAT, DEFAULT),
        Row("vr_token_360", StreamMetadata(width = 3840, height = 1920), "Movie.2024.360.mkv", MONO, ERP_360, FILENAME),
        Row("vr_token_360_3d_tb", StreamMetadata(width = 2880, height = 2880), "Movie.2024.360.3D.TB.mkv", TB_FULL, ERP_360, FILENAME),
        Row("vr_token_vr180_3d_sbs", StreamMetadata(width = 3840, height = 1920), "Movie.2024.VR180.3D.SBS.mkv", SBS_FULL, ERP_180, FILENAME),
        Row("vr_token_vr180_heq", StreamMetadata(width = 1920, height = 1920), "Movie.2024.VR180.HEQ.mkv", MONO, HEQ_180, FILENAME),
        Row("vr_token_360_cubemap", StreamMetadata(width = 3072, height = 2048), "Movie.2024.360.CUBEMAP.mkv", MONO, CUBEMAP_3X2, FILENAME),
        Row("vr_token_360_eac", StreamMetadata(width = 3072, height = 2048), "Movie.2024.360.EAC.mkv", MONO, EAC, FILENAME),
        Row("vr_token_fisheye180_3d_sbs", StreamMetadata(width = 3840, height = 1920), "Movie.2024.FISHEYE180.3D.SBS.mkv", SBS_FULL, FISHEYE_180, FILENAME),
        Row("vr_token_fisheye190_3d_sbs", StreamMetadata(width = 3840, height = 1920), "Movie.2024.FISHEYE190.3D.SBS.mkv", SBS_FULL, FISHEYE_190, FILENAME),
        Row("vr_token_mkx200_3d_sbs", StreamMetadata(width = 3840, height = 1920), "Movie.2024.MKX200.3D.SBS.mkv", SBS_FULL, FISHEYE_200, FILENAME),
        Row("vr_cubemap_atlas", StreamMetadata(), null, MONO, FLAT, DEFAULT),
        Row("ambi_aac_meta", StreamMetadata(projectionData = mp4ProjEqui(0)), null, MONO, ERP_360, METADATA),
        Row("ambi_aac_nometa", StreamMetadata(), null, MONO, FLAT, DEFAULT),
        Row("ambi_opus_meta", StreamMetadata(projectionData = mp4ProjEqui(0)), null, MONO, ERP_360, METADATA),
        Row("ambi_opus_nometa", StreamMetadata(), null, MONO, FLAT, DEFAULT),
        Row("ambi_hl_meta", StreamMetadata(projectionData = mp4ProjEqui(0)), null, MONO, ERP_360, METADATA),
        Row("ambi_hl_nometa", StreamMetadata(), null, MONO, FLAT, DEFAULT),
        Row("sub_ext_srt", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("sub_srt_file", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("sub_ass_embedded", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("sub_pgs_embedded", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("sub_multi_embedded", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        Row("sub_ass_file", StreamMetadata(width = 1920, height = 1080), null, MONO, FLAT, DEFAULT),
        )
    }
}

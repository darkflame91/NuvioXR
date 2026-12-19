package com.nuvio.tv.xr.detect

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Media3DetectionAdapterTest {

    @Test
    fun mapsMatroskaStereoModeAndSize() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(1920).setHeight(1080)
            .setStereoMode(C.STEREO_MODE_LEFT_RIGHT).build()
        val meta = Media3DetectionAdapter.metadataFrom(format)
        assertEquals(StreamMetadata(width = 1920, height = 1080, stereoMode = MetaStereoMode.LEFT_RIGHT), meta)
        assertEquals(StereoLayout.SBS_HALF, FormatDetector.detect(DetectionInput.of(meta)).layout)
    }

    @Test
    fun mapsProjectionDataAndTopBottom() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).setWidth(2880).setHeight(2880)
            .setStereoMode(C.STEREO_MODE_TOP_BOTTOM).setProjectionData(DetectionTestData.mp4ProjEqui(0)).build()
        val result = FormatDetector.detect(DetectionInput.of(Media3DetectionAdapter.metadataFrom(format)))
        assertEquals(StereoLayout.TB_FULL to Projection.ERP_360, result.layout to result.projection)
        assertEquals(DetectionSource.METADATA, result.source)
    }

    @Test
    fun mvHevcMimeAndExtraMarkers() {
        val mv = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_MV_HEVC).setWidth(1920).setHeight(1080)
            .setStereoMode(C.STEREO_MODE_INTERLEAVED_RIGHT_PRIMARY).build()
        val meta = Media3DetectionAdapter.metadataFrom(mv)
        assertTrue(CodecMarker.MV_HEVC_MIME in meta.codecMarkers)
        val result = FormatDetector.detect(DetectionInput.of(meta))
        assertEquals(StereoLayout.MV_HEVC, result.layout)
        assertEquals(EyeOrder.RIGHT_FIRST, result.eyeOrder)

        val avc = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build()
        val mvc = Media3DetectionAdapter.metadataFrom(avc, setOf(CodecMarker.MVC_NAL20))
        assertEquals(StereoLayout.MVC, FormatDetector.detect(DetectionInput.of(mvc)).layout)
    }

    @Test
    fun unsetFieldsBecomeNull() {
        val meta = Media3DetectionAdapter.metadataFrom(Format.Builder().build())
        assertEquals(StreamMetadata(), meta)
        assertNull(Media3DetectionAdapter.stereoMode(Format.NO_VALUE))
        assertEquals(MetaStereoMode.STEREO_MESH, Media3DetectionAdapter.stereoMode(C.STEREO_MODE_STEREO_MESH))
        assertEquals(MetaStereoMode.MULTIVIEW_LEFT_PRIMARY, Media3DetectionAdapter.stereoMode(C.STEREO_MODE_INTERLEAVED_LEFT_PRIMARY))
    }
}

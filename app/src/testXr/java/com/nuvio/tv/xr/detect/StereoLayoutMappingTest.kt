package com.nuvio.tv.xr.detect

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.VrProjection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import com.nuvio.xr.runtime.math.StereoLayout as RuntimeLayout

/** P3.2b: the explicit detect-enum to runtime-layout map, and the Media3 input builder the theater uses. */
class StereoLayoutMappingTest {
    private fun map(l: StereoLayout, p: Projection = Projection.FLAT, e: EyeOrder = EyeOrder.LEFT_FIRST) = StereoLayoutMapping.toRuntime(l, p, e)

    @Test
    fun framePackedLayoutsMapOneToOne() {
        assertEquals(RuntimeLayout(StereoPacking.SBS_HALF), map(StereoLayout.SBS_HALF))
        assertEquals(RuntimeLayout(StereoPacking.SBS_FULL), map(StereoLayout.SBS_FULL))
        assertEquals(RuntimeLayout(StereoPacking.TB_HALF), map(StereoLayout.TB_HALF))
        assertEquals(RuntimeLayout(StereoPacking.TB_FULL), map(StereoLayout.TB_FULL))
        assertEquals(RuntimeLayout.MONO, map(StereoLayout.MONO))
    }

    @Test
    fun everyDetectedLayoutIsMapped() {
        // Guards the `when` against a new enum entry silently falling through: each entry has a defined result.
        val expected = mapOf(
            StereoLayout.MONO to StereoPacking.MONO, StereoLayout.SBS_HALF to StereoPacking.SBS_HALF,
            StereoLayout.SBS_FULL to StereoPacking.SBS_FULL, StereoLayout.TB_HALF to StereoPacking.TB_HALF,
            StereoLayout.TB_FULL to StereoPacking.TB_FULL, StereoLayout.MV_HEVC to StereoPacking.MONO, StereoLayout.MVC to StereoPacking.MONO,
        )
        assertEquals(StereoLayout.values().toSet(), expected.keys)
        for ((layout, packing) in expected) assertEquals(packing, map(layout).packing, layout.name)
    }

    @Test
    fun rightEyeFirstSwapsOnlyFramePacked() {
        assertEquals(RuntimeLayout(StereoPacking.SBS_HALF, swapEyes = true), map(StereoLayout.SBS_HALF, e = EyeOrder.RIGHT_FIRST))
        assertEquals(RuntimeLayout(StereoPacking.TB_FULL, swapEyes = true), map(StereoLayout.TB_FULL, e = EyeOrder.RIGHT_FIRST))
        // Multiview and mono stay unswapped (2D base view until Phase 4).
        assertEquals(RuntimeLayout.MONO, map(StereoLayout.MV_HEVC, e = EyeOrder.RIGHT_FIRST))
        assertEquals(RuntimeLayout.MONO, map(StereoLayout.MVC, e = EyeOrder.RIGHT_FIRST))
        assertEquals(RuntimeLayout.MONO, map(StereoLayout.MONO, e = EyeOrder.RIGHT_FIRST))
    }

    @Test
    fun rewrittenMultiviewIsFrameSequentialWithoutDetectedSwap() {
        val fs = RuntimeLayout(StereoPacking.FRAME_SEQUENTIAL)
        for (layout in listOf(StereoLayout.MV_HEVC, StereoLayout.MVC)) {
            assertEquals(fs, StereoLayoutMapping.toRuntime(layout, Projection.FLAT, EyeOrder.LEFT_FIRST, frameSequential = true))
            assertEquals(fs, StereoLayoutMapping.toRuntime(layout, Projection.FLAT, EyeOrder.RIGHT_FIRST, frameSequential = true))
            assertEquals(RuntimeLayout.MONO, StereoLayoutMapping.toRuntime(layout, Projection.FLAT, frameSequential = false))
        }
        // Only multiview layouts use it; frame-packed ones keep their packing.
        assertEquals(RuntimeLayout(StereoPacking.SBS_HALF),
            StereoLayoutMapping.toRuntime(StereoLayout.SBS_HALF, Projection.FLAT, frameSequential = true))
    }

    @Test
    fun vrVideosKeepTheirPackingAndGetAProjection() {
        for (p in Projection.values().filter { it.isVr && it != Projection.MESH }) {
            assertEquals(RuntimeLayout(StereoPacking.SBS_FULL), map(StereoLayout.SBS_FULL, p), p.name)
            assertEquals(RuntimeLayout(StereoPacking.TB_FULL, swapEyes = true), map(StereoLayout.TB_FULL, p, EyeOrder.RIGHT_FIRST), p.name)
            assertEquals(p.fovDegrees.toFloat(), StereoLayoutMapping.toVrProjection(p)?.coverageDeg, p.name)
        }
        assertEquals(RuntimeLayout(StereoPacking.FRAME_SEQUENTIAL),
            StereoLayoutMapping.toRuntime(StereoLayout.MV_HEVC, Projection.ERP_180, frameSequential = true))
        // Not rendered: the whole frame on the flat screen, as before P5.1.
        assertEquals(RuntimeLayout.MONO, map(StereoLayout.SBS_FULL, Projection.MESH))
        assertNull(StereoLayoutMapping.toVrProjection(Projection.MESH))
        assertNull(StereoLayoutMapping.toVrProjection(Projection.FLAT))
    }

    @Test
    fun packingOfAnUnknownVrVideoComesFromItsShape() {
        fun guess(p: VrProjection, w: Int, h: Int) = StereoLayoutMapping.guessVrPacking(p, w.toFloat() / h)
        assertEquals(StereoPacking.SBS_FULL, guess(VrProjection.ERP_180, 5760, 2880))
        assertEquals(StereoPacking.SBS_FULL, guess(VrProjection.ERP_180, 3840, 2160))
        assertEquals(StereoPacking.MONO, guess(VrProjection.ERP_180, 1920, 1920))
        assertEquals(StereoPacking.MONO, guess(VrProjection.ERP_360, 3840, 1920))
        assertEquals(StereoPacking.MONO, guess(VrProjection.ERP_360, 3840, 2160))
        assertEquals(StereoPacking.TB_FULL, guess(VrProjection.ERP_360, 2880, 2880))
        assertEquals(StereoPacking.SBS_FULL, guess(VrProjection.FISHEYE_200, 8192, 4096))
        assertEquals(StereoPacking.MONO, StereoLayoutMapping.guessVrPacking(VrProjection.ERP_180, 0f))
    }

    @Test
    fun mapsADetectedFormat() {
        val f = FormatDetector.detect(DetectionInput.of(StreamMetadata(width = 1920, height = 1080), filename = "Movie.2024.3D.HSBS.1080p.mkv"))
        assertEquals(RuntimeLayout(StereoPacking.SBS_HALF), StereoLayoutMapping.toRuntime(f))
        assertEquals(RuntimeLayout.MONO, StereoLayoutMapping.toRuntime(DetectedFormat.DEFAULT_2D))
    }

    @Test
    fun inputFromFormatCarriesMetadataAndNames() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(1920).setHeight(1080)
            .setStereoMode(C.STEREO_MODE_TOP_BOTTOM).build()
        val input = Media3DetectionAdapter.inputFrom(format, filename = "clip.mkv", streamName = "Addon 1080p", title = "Movie")!!
        assertEquals(MetaStereoMode.TOP_BOTTOM, input.metadata?.stereoMode)
        assertEquals(listOf(DetectionSource.FILENAME, DetectionSource.STREAM_NAME, DetectionSource.TITLE), input.names.map { it.source })
        assertEquals(StereoLayout.TB_HALF, FormatDetector.detect(input).layout)
    }

    @Test
    fun inputFromWaitsForAVideoFormatOrSize() {
        assertNull(Media3DetectionAdapter.inputFrom(null, filename = "Movie.3D.HSBS.mkv"))
        assertNull(Media3DetectionAdapter.inputFrom(null, fallbackWidth = 0, fallbackHeight = 0))
        val mpv = Media3DetectionAdapter.inputFrom(null, fallbackWidth = 3840, fallbackHeight = 1080, filename = "x.mkv")!!
        assertEquals(StreamMetadata(width = 3840, height = 1080), mpv.metadata)
    }
}

package com.nuvio.tv.xr.detect

import com.nuvio.tv.xr.detect.DetectionTestData.LR
import com.nuvio.tv.xr.detect.DetectionTestData.TB
import com.nuvio.tv.xr.detect.DetectionTestData.VR180_BOUND
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Ordering, metadata, conflicts (D15), aspect hints, default 2D and the override seam. */
class FormatDetectorTest {

    private fun detect(meta: StreamMetadata? = null, filename: String? = null, streamName: String? = null,
                       description: String? = null, title: String? = null, override: DetectedFormat? = null) =
        FormatDetector.detect(DetectionInput.of(meta, filename, streamName, description, title, override))

    private fun size(w: Int, h: Int) = StreamMetadata(width = w, height = h)

    // --- default 2D ---

    @Test
    fun nothingKnownIsDefault2d() {
        assertEquals(DetectedFormat.DEFAULT_2D, detect())
        assertEquals(DetectedFormat.DEFAULT_2D, detect(size(1920, 1080), filename = "Movie.2024.1080p.WEB-DL.mkv", title = "Movie"))
    }

    @Test
    fun aspectAloneNeverDecides() {
        // Double-width, double-height, 2:1 and square frames without metadata or tokens stay 2D.
        for ((w, h) in listOf(3840 to 1080, 1920 to 2160, 3840 to 1920, 2880 to 2880)) {
            assertEquals(DetectedFormat.DEFAULT_2D, detect(size(w, h)), "${w}x$h")
        }
    }

    // --- metadata ---

    @Test
    fun metadataStereoModeHalfOrFullByAspect() {
        assertEquals(StereoLayout.SBS_HALF, detect(StreamMetadata(1920, 1080, LR)).layout)
        assertEquals(StereoLayout.SBS_FULL, detect(StreamMetadata(3840, 1080, LR)).layout)
        assertEquals(StereoLayout.TB_HALF, detect(StreamMetadata(1920, 1080, TB)).layout)
        assertEquals(StereoLayout.TB_FULL, detect(StreamMetadata(1920, 2160, TB)).layout)
        // 2.39:1 scope: half SBS 1920x800 stays half; full SBS of 4:3 (2880x1080) is full; full TB of scope (1920x1600) is full.
        assertEquals(StereoLayout.SBS_HALF, detect(StreamMetadata(1920, 800, LR)).layout)
        assertEquals(StereoLayout.SBS_FULL, detect(StreamMetadata(2880, 1080, LR)).layout)
        assertEquals(StereoLayout.TB_FULL, detect(StreamMetadata(1920, 1600, TB)).layout)
        // Unknown size: half (the common release packing).
        assertEquals(StereoLayout.SBS_HALF, detect(StreamMetadata(stereoMode = LR)).layout)
        val r = detect(StreamMetadata(1920, 1080, LR))
        assertEquals(DetectionSource.METADATA to DetectionConfidence.HIGH, r.source to r.confidence)
    }

    @Test
    fun metadataEyeOrder() {
        assertEquals(EyeOrder.RIGHT_FIRST, detect(StreamMetadata(3840, 1080, MetaStereoMode.RIGHT_LEFT)).eyeOrder)
        assertEquals(EyeOrder.RIGHT_FIRST, detect(StreamMetadata(1920, 2160, MetaStereoMode.BOTTOM_TOP)).eyeOrder)
        assertEquals(EyeOrder.LEFT_FIRST, detect(StreamMetadata(3840, 1080, LR)).eyeOrder)
    }

    @Test
    fun codecMarkers() {
        for (m in CodecMarker.entries) {
            val r = detect(StreamMetadata(1920, 1080, codecMarkers = setOf(m)))
            assertEquals(m.layout to DetectionSource.METADATA, r.layout to r.source, "$m")
            assertEquals(Projection.FLAT, r.projection)
        }
        val mixed = detect(StreamMetadata(codecMarkers = setOf(CodecMarker.MVC_NAL20, CodecMarker.MV_HEVC_LAYER1_NAL)))
        assertEquals(StereoLayout.MV_HEVC, mixed.layout)
        assertEquals(1, mixed.conflicts.size)
        // MV-HEVC stereo signalling without the mime still means MV-HEVC.
        assertEquals(StereoLayout.MV_HEVC, detect(StreamMetadata(stereoMode = MetaStereoMode.MULTIVIEW_LEFT_PRIMARY)).layout)
    }

    @Test
    fun codecBeatsFramePackingSignal() {
        val r = detect(StreamMetadata(1920, 1080, LR, codecMarkers = setOf(CodecMarker.MVC_NAL20)), filename = "Movie.3D.HSBS.mkv")
        assertEquals(StereoLayout.MVC, r.layout)
        assertTrue(r.conflicts.any { "codec MVC vs stereo mode" in it })
        assertTrue(r.conflicts.any { "METADATA MVC vs FILENAME SBS" in it })
    }

    @Test
    fun metadataProjection() {
        val erp = detect(StreamMetadata(3840, 1920, projectionData = DetectionTestData.mp4ProjEqui(0)))
        assertEquals(StereoLayout.MONO to Projection.ERP_360, erp.layout to erp.projection)
        assertEquals(DetectionSource.METADATA, erp.source)
        // Packing of a VR video from its frame when only the projection is signalled.
        assertEquals(StereoLayout.TB_FULL, detect(StreamMetadata(2880, 2880, projectionData = DetectionTestData.mkvEqui(0))).layout)
        assertEquals(StereoLayout.SBS_FULL, detect(StreamMetadata(3840, 1920, projectionData = DetectionTestData.mkvEqui(VR180_BOUND))).layout)
        assertEquals(StereoLayout.SBS_FULL, detect(StreamMetadata(7680, 1920, projectionData = DetectionTestData.mkvEqui(0))).layout)
        // 16:9 ERP (common for 360 uploads) is mono.
        assertEquals(StereoLayout.MONO, detect(StreamMetadata(3840, 2160, projectionData = DetectionTestData.mkvEqui(0))).layout)
        // 180 mono = HEQ_180, stereo = ERP_180 (catalog vocabulary).
        assertEquals(Projection.HEQ_180, detect(StreamMetadata(1920, 1920, projectionData = DetectionTestData.mkvEqui(VR180_BOUND))).projection)
        assertEquals(Projection.ERP_180, detect(StreamMetadata(3840, 1920, LR, projectionData = DetectionTestData.mkvEqui(VR180_BOUND))).projection)
        // VR packing is always full (each eye square or 2:1).
        assertEquals(StereoLayout.SBS_FULL, detect(StreamMetadata(1920, 1080, LR, projectionData = DetectionTestData.mkvEqui(VR180_BOUND))).layout)
        assertEquals(Projection.MESH, detect(StreamMetadata(projectionData = DetectionTestData.mp4ProjMesh())).projection)
        assertEquals(Projection.CUBEMAP_3X2, detect(StreamMetadata(3072, 2048, projectionType = MetaProjectionType.CUBEMAP)).projection)
    }

    @Test
    fun explicitMonoMetadata() {
        // Alone: MONO from metadata.
        val mono = detect(StreamMetadata(1920, 1080, MetaStereoMode.MONO))
        assertEquals(StereoLayout.MONO to DetectionSource.METADATA, mono.layout to mono.source)
        // Muxers write mono by default, so a name token still wins (and the disagreement is logged).
        val named = detect(StreamMetadata(1920, 1080, MetaStereoMode.MONO), filename = "Movie.3D.HSBS.mkv")
        assertEquals(StereoLayout.SBS_HALF to DetectionSource.FILENAME, named.layout to named.source)
        assertTrue(named.conflicts.single().startsWith("layout: METADATA mono vs FILENAME"))
        // Explicit mono VR is not re-packed from the aspect.
        val vr = detect(StreamMetadata(2880, 2880, MetaStereoMode.MONO, DetectionTestData.mkvEqui(0)))
        assertEquals(StereoLayout.MONO to Projection.ERP_360, vr.layout to vr.projection)
    }

    @Test
    fun stereoMeshSignalAloneIsNotALayout() {
        assertEquals(StereoLayout.MONO, detect(StreamMetadata(stereoMode = MetaStereoMode.STEREO_MESH)).layout)
    }

    // --- conflicts (D15: metadata before names) ---

    @Test
    fun metadataBeatsFilename() {
        val r = detect(StreamMetadata(1920, 1080, TB), filename = "Movie.2024.3D.HSBS.mkv")
        assertEquals(StereoLayout.TB_HALF to DetectionSource.METADATA, r.layout to r.source)
        assertEquals(listOf("layout: METADATA TB vs FILENAME SBS; METADATA wins"), r.conflicts)
    }

    @Test
    fun filenameRefinesMetadataHalfFull() {
        // Metadata says SBS but not half/full; an explicit token decides before the aspect.
        assertEquals(StereoLayout.SBS_FULL, detect(StreamMetadata(1920, 1080, LR), filename = "Movie.FSBS.mkv").layout)
        assertEquals(StereoLayout.SBS_HALF, detect(StreamMetadata(3840, 1080, LR), filename = "Movie.HSBS.mkv").layout)
    }

    @Test
    fun metadataProjectionBeatsNameProjection() {
        val r = detect(StreamMetadata(3840, 1920, projectionData = DetectionTestData.mp4ProjEqui(0)), filename = "clip.VR180.mkv")
        assertEquals(Projection.ERP_360, r.projection)
        assertTrue(r.conflicts.single().startsWith("projection: METADATA ERP_360 vs FILENAME ERP_180"))
    }

    @Test
    fun attributesComeFromDifferentSources() {
        // Projection from sv3d, packing from the filename.
        val r = detect(StreamMetadata(3840, 1920, projectionData = DetectionTestData.mp4ProjEqui(VR180_BOUND)), filename = "clip_180_LR.mp4")
        assertEquals(StereoLayout.SBS_FULL to Projection.ERP_180, r.layout to r.projection)
        assertEquals(DetectionSource.FILENAME, r.layoutSource)
        assertEquals(DetectionSource.METADATA, r.projectionSource)
        assertEquals(DetectionSource.METADATA, r.source)
        assertEquals(DetectionConfidence.MEDIUM, r.confidence)
    }

    @Test
    fun nameOrderFilenameThenStreamNameThenDescriptionThenTitle() {
        val r = detect(size(1920, 1080), filename = "Movie.HOU.mkv", streamName = "Movie HSBS", description = "Movie.FSBS", title = "Movie 3D")
        assertEquals(StereoLayout.TB_HALF to DetectionSource.FILENAME, r.layout to r.source)
        assertEquals(2, r.conflicts.size, "${r.conflicts}")
        val fromName = detect(size(1920, 1080), filename = "video.mkv", streamName = "Addon\n4K", description = "Avatar.2009.3D.HSBS.1080p.BluRay\n💾 2.3 GB")
        assertEquals(StereoLayout.SBS_HALF to DetectionSource.STREAM_DESCRIPTION, fromName.layout to fromName.source)
        val fromTitle = detect(size(1920, 1080), title = "Avatar (Half-SBS)")
        assertEquals(DetectionSource.TITLE, fromTitle.source)
    }

    @Test
    fun weakTokenContextMustBeInTheSameName() {
        // "3D" in the title does not confirm a bare "SBS" in the stream name.
        val r = detect(size(1920, 1080), streamName = "SBS 1080p", title = "Avatar 3D")
        assertEquals(StereoLayout.MONO, r.layout)
        assertEquals(listOf("SBS? (STREAM_NAME)", "3D (TITLE)"), r.hints)
        assertEquals(DetectionConfidence.LOW, r.confidence)
    }

    // --- confidence ---

    @Test
    fun confidenceLevels() {
        assertEquals(DetectionConfidence.HIGH, detect(size(1920, 1080), filename = "Movie.HSBS.mkv").confidence)
        assertEquals(DetectionConfidence.MEDIUM, detect(size(1920, 1080), filename = "Movie.3D.SBS.mkv").confidence)
        assertEquals(DetectionConfidence.MEDIUM, detect(size(3840, 1080), filename = "Movie.3D.mkv").confidence)
        assertEquals(DetectionConfidence.LOW, detect(size(1920, 1080), filename = "Movie.3D.mkv").confidence)
        assertEquals(DetectionConfidence.NONE, detect(size(1920, 1080), filename = "Movie.mkv").confidence)
    }

    // --- override seam (P3.3) ---

    @Test
    fun overrideWins() {
        val choice = DetectedFormat.override(StereoLayout.SBS_HALF, Projection.FLAT, EyeOrder.RIGHT_FIRST)
        val r = detect(StreamMetadata(1920, 1080, TB, codecMarkers = setOf(CodecMarker.MVC_NAL20)), filename = "Movie.HOU.mkv", override = choice)
        assertEquals(choice, r)
        assertEquals(DetectionSource.OVERRIDE, r.source)
        // A "2D" override beats detected stereo too.
        val flat = DetectedFormat.override(StereoLayout.MONO, Projection.FLAT)
        assertEquals(StereoLayout.MONO, detect(StreamMetadata(3840, 1080, LR), override = flat).layout)
    }

    @Test
    fun blankNamesIgnored() {
        assertEquals(emptyList(), DetectionInput.of(null, filename = " ", streamName = "", title = null).names)
    }
}

/**
 * P3.2b: the bare catalog files have neutral names (`clip02_1920x1080_nometa.mkv`), so a nometa item without metadata and
 * without a token detects as 2D. The old token-carrying names are kept here to show why they were renamed.
 */
class CatalogFilenameTest {
    private fun detect(file: String, w: Int, h: Int) =
        FormatDetector.detect(DetectionInput.of(StreamMetadata(width = w, height = h), filename = file))

    @Test
    fun neutralNometaNamesStayTwoD() {
        for ((file, w, h) in listOf(Triple("clip01_3840x1080_nometa.mkv", 3840, 1080), Triple("clip02_1920x1080_nometa.mkv", 1920, 1080),
            Triple("clip03_1920x2160_nometa.mkv", 1920, 2160), Triple("clip04_1920x1080_nometa.mkv", 1920, 1080),
            Triple("clip17_3840x1920_nometa.mkv", 3840, 1920), Triple("clip16_3072x2048_nometa.mkv", 3072, 2048))) {
            val r = detect(file, w, h)
            assertEquals(StereoLayout.MONO to Projection.FLAT, r.layout to r.projection, file)
            assertEquals(DetectionSource.DEFAULT, r.source, file)
        }
    }

    @Test
    fun oldTokenNamesWereDetectedByFilename() {
        assertEquals(StereoLayout.SBS_HALF, detect("hsbs_1920x1080_nometa.mkv", 1920, 1080).layout)
        assertEquals(StereoLayout.TB_FULL, detect("ftb_1920x2160_nometa.mkv", 1920, 2160).layout)
        val fish = detect("fisheye190_sbs_3840x1920_nometa.mkv", 3840, 1920)
        assertEquals(StereoLayout.SBS_FULL to Projection.FISHEYE_190, fish.layout to fish.projection)
        assertEquals(Projection.EAC, detect("eac_mono_3072x2048_nometa.mkv", 3072, 2048).projection)
    }
}

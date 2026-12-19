package com.nuvio.tv.xr.detect

/**
 * Detection model (P3.2, ARCHITECTURE.md §6, D15, D73). Pure Kotlin, no Android or Media3 types, so it is JVM-testable;
 * [Media3DetectionAdapter] maps a Media3 `Format` to [StreamMetadata].
 * Vocabulary matches TESTING-media.md §5 ("Expected detection" column).
 */

/** How the two eye views are stored. `*_HALF` = each eye squeezed to half the frame, `*_FULL` = each eye at full size. */
enum class StereoLayout(val isStereo: Boolean, val isFramePacked: Boolean) {
    MONO(false, false),
    SBS_HALF(true, true),
    SBS_FULL(true, true),
    TB_HALF(true, true),
    TB_FULL(true, true),

    /** Two-layer HEVC (MV-HEVC); playback in Phase 4 (P4.3/P4.4: 2D base view until then). */
    MV_HEVC(true, false),

    /** H.264 MVC (Blu-ray 3D); playback in Phase 4 (P4.3/P4.4: 2D base view until then). */
    MVC(true, false),
}

/** Which eye is stored first (left/top half, or the base/primary view for multiview codecs). */
enum class EyeOrder { LEFT_FIRST, RIGHT_FIRST }

/** Projection of each eye's picture. [HEQ_180] is ERP 180 of mono content (TESTING-media.md §5.1 caveats). */
enum class Projection(val isVr: Boolean, val fovDegrees: Int) {
    FLAT(false, 0),
    ERP_360(true, 360),
    ERP_180(true, 180),
    HEQ_180(true, 180),
    CUBEMAP_3X2(true, 360),
    CUBEMAP_6X1(true, 360),
    EAC(true, 360),
    FISHEYE_180(true, 180),
    FISHEYE_190(true, 190),
    FISHEYE_200(true, 200),
    FISHEYE_220(true, 220),

    /** Custom mesh from MP4 `sv3d`/`mshp` (P5.1). */
    MESH(true, 0),
}

/** Where the answer came from, in D15 order. Name sources are ordered too: filename before stream name before title. */
enum class DetectionSource { OVERRIDE, METADATA, FILENAME, STREAM_NAME, STREAM_DESCRIPTION, TITLE, DEFAULT;

    val isName: Boolean get() = this == FILENAME || this == STREAM_NAME || this == STREAM_DESCRIPTION || this == TITLE
}

/**
 * - HIGH: user override, container/codec metadata or an unambiguous name token (`HSBS`, `VR180`, ...).
 * - MEDIUM: an ambiguous token (`SBS`, `TB`, `LR`, `360`, `3D`, ...) confirmed by another token or the frame aspect.
 * - LOW: default 2D, but an unconfirmed hint exists (see [DetectedFormat.hints]); the HMD menu (P3.3) may offer it.
 * - NONE: default 2D, nothing found.
 */
enum class DetectionConfidence { NONE, LOW, MEDIUM, HIGH }

/** Signals from the codec/bitstream that mean MV-HEVC or MVC (ARCHITECTURE.md §6 step 1). */
enum class CodecMarker(val layout: StereoLayout) {
    /** Media3 `Format.sampleMimeType == "video/mv-hevc"` (MP4 `lhvC` in the sample entry). */
    MV_HEVC_MIME(StereoLayout.MV_HEVC),
    MV_HEVC_LHVC(StereoLayout.MV_HEVC),
    MV_HEVC_VEXU(StereoLayout.MV_HEVC),

    /** HEVC NAL units with nuh_layer_id 1 (Annex B / TS input, from a bitstream probe). */
    MV_HEVC_LAYER1_NAL(StereoLayout.MV_HEVC),

    /** H.264 NAL unit type 20 (coded slice extension). */
    MVC_NAL20(StereoLayout.MVC),

    /** H.264 NAL unit type 15 (subset SPS). */
    MVC_SUBSET_SPS(StereoLayout.MVC),

    /** `mvcC` box (MP4) or Matroska BlockAddIDType `mvcC`. */
    MVC_MVCC(StereoLayout.MVC),

    /** Blu-ray M2TS dependent-view PID 0x1012. */
    MVC_PID_1012(StereoLayout.MVC),

    /** Blu-ray stereoscopic interleaved file (`.ssif`). */
    MVC_SSIF(StereoLayout.MVC),
}

/** Result tuple `(layout, projection, confidence, source)` plus details for the HMD menu and diagnostics. */
data class DetectedFormat(
    val layout: StereoLayout,
    val projection: Projection,
    val confidence: DetectionConfidence,
    val source: DetectionSource,
    val eyeOrder: EyeOrder = EyeOrder.LEFT_FIRST,
    /** Source of [layout] and of [projection] separately (D73: attributes are decided independently). */
    val layoutSource: DetectionSource = source,
    val projectionSource: DetectionSource = source,
    /** Unconfirmed hints (e.g. "3D" on a 16:9 frame), for the HMD menu to suggest. */
    val hints: List<String> = emptyList(),
    /** Disagreements resolved by D15 order (e.g. metadata TB vs filename SBS); logged for P3.4 / D15 "Revisit". */
    val conflicts: List<String> = emptyList(),
) {
    companion object {
        val DEFAULT_2D = DetectedFormat(StereoLayout.MONO, Projection.FLAT, DetectionConfidence.NONE, DetectionSource.DEFAULT)

        /** A user choice from the HMD menu (P3.3), remembered per title; wins over everything. */
        fun override(layout: StereoLayout, projection: Projection, eyeOrder: EyeOrder = EyeOrder.LEFT_FIRST) =
            DetectedFormat(layout, projection, DetectionConfidence.HIGH, DetectionSource.OVERRIDE, eyeOrder)
    }
}

/** Container/stream metadata of the selected video track (ARCHITECTURE.md §6 step 1). */
data class StreamMetadata(
    /** Stored (coded) frame size; null when unknown. */
    val width: Int? = null,
    val height: Int? = null,
    /** Stereo signalling from the container; null = not signalled. */
    val stereoMode: MetaStereoMode? = null,
    /**
     * Media3 `Format.projectionData`: the whole MP4 `proj` box (from `sv3d`), or the raw Matroska `ProjectionPrivate`
     * payload (20 bytes for equirect, 12 for cubemap, an `mshp` body for mesh).
     */
    val projectionData: ByteArray? = null,
    /** Matroska `ProjectionType` when an extractor exposes it (the forked extractor keeps it internal today). */
    val projectionType: MetaProjectionType? = null,
    val codecMarkers: Set<CodecMarker> = emptySet(),
) {
    override fun equals(other: Any?): Boolean = other is StreamMetadata && width == other.width && height == other.height &&
        stereoMode == other.stereoMode && projectionType == other.projectionType && codecMarkers == other.codecMarkers &&
        (projectionData?.contentEquals(other.projectionData) ?: (other.projectionData == null))

    override fun hashCode(): Int =
        listOf(width, height, stereoMode, projectionType, codecMarkers, projectionData?.contentHashCode()).hashCode()
}

/** Media3 `C.STEREO_MODE_*` plus the right-eye-first Matroska modes a future extractor may pass through. */
enum class MetaStereoMode {
    MONO, LEFT_RIGHT, RIGHT_LEFT, TOP_BOTTOM, BOTTOM_TOP, STEREO_MESH,

    /** Media3 `STEREO_MODE_INTERLEAVED_LEFT_PRIMARY` / `RIGHT_PRIMARY` (MP4 `vexu`/`eyes`, MV-HEVC). */
    MULTIVIEW_LEFT_PRIMARY, MULTIVIEW_RIGHT_PRIMARY,
}

/** Matroska `ProjectionType` / MP4 `proj` child. */
enum class MetaProjectionType { RECTANGULAR, EQUIRECTANGULAR, CUBEMAP, MESH }

/** One name to scan for tokens, in priority order (filename, stream name, stream description, title). */
data class NameHint(val text: String, val source: DetectionSource)

/**
 * Everything the engine looks at. [override] is the P3.3 seam: the per-title choice remembered by the HMD menu
 * (looked up by P3.3's store, keyed per title / content type); when set it is returned as is.
 */
data class DetectionInput(
    val metadata: StreamMetadata? = null,
    val names: List<NameHint> = emptyList(),
    val override: DetectedFormat? = null,
) {
    companion object {
        fun of(
            metadata: StreamMetadata?,
            filename: String? = null,
            streamName: String? = null,
            streamDescription: String? = null,
            title: String? = null,
            override: DetectedFormat? = null,
        ) = DetectionInput(
            metadata = metadata,
            names = listOfNotNull(
                filename?.let { NameHint(it, DetectionSource.FILENAME) },
                streamName?.let { NameHint(it, DetectionSource.STREAM_NAME) },
                streamDescription?.let { NameHint(it, DetectionSource.STREAM_DESCRIPTION) },
                title?.let { NameHint(it, DetectionSource.TITLE) },
            ).filter { it.text.isNotBlank() },
            override = override,
        )
    }
}

package com.nuvio.tv.xr.detect

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes

/**
 * Maps the selected video track's Media3 [Format] to the engine's [StreamMetadata] (P3.2). The only Media3-aware part
 * of detection; runtime inputs and where to take them from: ARCHITECTURE.md §6 "Runtime inputs (P3.2b)".
 *
 * Fields used: `width`/`height` (stored frame), `stereoMode` (MP4 `st3d`, Matroska `StereoMode` via the forked
 * `core/player/dvmkv/MatroskaExtractor`, MP4 `vexu` for MV-HEVC), `projectionData` (MP4 `sv3d`'s `proj` box,
 * Matroska `ProjectionPrivate`), `sampleMimeType` (`video/mv-hevc` from MP4 `lhvC`).
 * MVC and other bitstream markers have no Media3 field: pass them in [extraMarkers] (P4.3 extractors / probes).
 */
object Media3DetectionAdapter {

    fun metadataFrom(format: Format, extraMarkers: Set<CodecMarker> = emptySet()): StreamMetadata {
        val markers = buildSet {
            addAll(extraMarkers)
            if (format.sampleMimeType == MimeTypes.VIDEO_MV_HEVC) add(CodecMarker.MV_HEVC_MIME)
        }
        return StreamMetadata(
            width = format.width.takeIf { it != Format.NO_VALUE && it > 0 },
            height = format.height.takeIf { it != Format.NO_VALUE && it > 0 },
            stereoMode = stereoMode(format.stereoMode),
            projectionData = format.projectionData,
            codecMarkers = markers,
        )
    }

    fun stereoMode(mode: Int): MetaStereoMode? = when (mode) {
        C.STEREO_MODE_MONO -> MetaStereoMode.MONO
        C.STEREO_MODE_LEFT_RIGHT -> MetaStereoMode.LEFT_RIGHT
        C.STEREO_MODE_TOP_BOTTOM -> MetaStereoMode.TOP_BOTTOM
        C.STEREO_MODE_STEREO_MESH -> MetaStereoMode.STEREO_MESH
        C.STEREO_MODE_INTERLEAVED_LEFT_PRIMARY -> MetaStereoMode.MULTIVIEW_LEFT_PRIMARY
        C.STEREO_MODE_INTERLEAVED_RIGHT_PRIMARY -> MetaStereoMode.MULTIVIEW_RIGHT_PRIMARY
        else -> null
    }
}

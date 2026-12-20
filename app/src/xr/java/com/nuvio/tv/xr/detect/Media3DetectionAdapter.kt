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
            // P4.3: a track the xr extractor rewrote (BL13: Media3 has no MVC / rewritten MV-HEVC field).
            when (com.nuvio.tv.xr.mvstereo.MvStereoInfo.from(format)?.codec) {
                com.nuvio.tv.xr.mvstereo.MvCodec.MV_HEVC -> add(CodecMarker.MV_HEVC_LAYER1_NAL)
                com.nuvio.tv.xr.mvstereo.MvCodec.MVC -> add(CodecMarker.MVC_NAL20)
                null -> Unit
            }
        }
        return StreamMetadata(
            width = format.width.takeIf { it != Format.NO_VALUE && it > 0 },
            height = format.height.takeIf { it != Format.NO_VALUE && it > 0 },
            stereoMode = stereoMode(format.stereoMode),
            projectionData = format.projectionData,
            codecMarkers = markers,
        )
    }

    /**
     * P3.2b: the engine input for the playing stream. [format] is the video track's Media3 `Format` (null for mpv, which
     * has none: pass [fallbackWidth] / [fallbackHeight], ARCHITECTURE.md §6 "Runtime inputs"). Null when neither a
     * format nor a size is known yet (detection waits for the first video format instead of reporting a premature 2D).
     */
    fun inputFrom(
        format: Format?,
        fallbackWidth: Int? = null,
        fallbackHeight: Int? = null,
        filename: String? = null,
        streamName: String? = null,
        streamDescription: String? = null,
        title: String? = null,
    ): DetectionInput? {
        val metadata = when {
            format != null -> metadataFrom(format)
            fallbackWidth != null && fallbackHeight != null && fallbackWidth > 0 && fallbackHeight > 0 ->
                StreamMetadata(width = fallbackWidth, height = fallbackHeight)
            else -> return null
        }
        return DetectionInput.of(metadata, filename = filename, streamName = streamName, streamDescription = streamDescription, title = title)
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

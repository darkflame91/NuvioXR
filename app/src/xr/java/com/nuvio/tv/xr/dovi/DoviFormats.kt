package com.nuvio.tv.xr.dovi

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.core.player.DolbyVisionConversionStats
import com.nuvio.tv.xr.video.TrackColour
import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.hevc.HevcNalUnit
import com.nuvio.xr.runtime.XrLog

/** What a track says about its Dolby Vision (HF10); null fields are unknown. */
data class DoviTrack(
    val profile: Int?,
    val level: Int?,
    /** dv_bl_signal_compatibility_id: 0 none (IPT), 1 HDR10, 2 SDR, 4 HLG, 6 Blu-ray HDR10. */
    val compatibility: Int?,
    /** VUI matrix_coeffs of the base SPS; 15 = IPT-PQ-c2. */
    val matrixCoeffs: Int?,
    val transfer: Int?,
    val fullRange: Boolean?,
    /** A parameter set of a second layer is present (MV-HEVC). */
    val secondLayer: Boolean,
) {
    val isDolbyVision: Boolean get() = profile != null || matrixCoeffs == 15
}

/**
 * HF10: Dolby Vision HEVC tracks as the xr build plays them. No headset has a Dolby Vision decoder, so a track still
 * labelled `video/dolby-vision` here (profiles 5 and 20, whose RPU hook H30 keeps) becomes plain HEVC, or MV-HEVC when it
 * holds a second layer; [DoviVideoStage] corrects the colours from the RPU. Upstream turns the other profiles into plain HEVC
 * already, also a 3D one (D126). Then [TrackColour] fills in colours the container left out, for every HEVC track. Every track
 * with Dolby Vision signs is logged once per format.
 */
@UnstableApi
object DoviFormats {
    private const val COMPONENT = "dovi"
    private const val HEVC_MAIN10 = "hvc1.2.4.L153.B0"
    private val DV_HEVC = Regex("(?i)(dvhe|dvh1)\\.(\\d+)\\.(\\d+).*")

    fun normalise(format: Format): Format {
        val track = inspect(format)
        val out = TrackColour.fill(relabel(format, track), track.compatibility ?: matroskaCompatibility(format))
        if (track.isDolbyVision || out !== format) {
            XrLog.i(COMPONENT, if (track.isDolbyVision) "Dolby Vision track" else "track colours filled",
                "profile" to track.profile, "level" to track.level, "compatibility" to track.compatibility,
                "matrixCoeffs" to track.matrixCoeffs, "transfer" to track.transfer, "fullRange" to track.fullRange, "secondLayer" to track.secondLayer, "mime" to format.sampleMimeType,
                "codecs" to format.codecs, "size" to "${format.width}x${format.height}", "fps" to format.frameRate,
                "color" to format.colorInfo, "playedColor" to out.colorInfo, "playedAs" to "${out.sampleMimeType} ${out.codecs}")
        }
        return out
    }

    private fun relabel(format: Format, track: DoviTrack): Format {
        val dolbyVision = format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION && format.codecs?.trim()?.matches(DV_HEVC) == true
        // Media3's Dolby Vision label replaced its MV-HEVC one, and upstream made plain HEVC of it (profile 8 in 3D). A second
        // layer of profile 7 would be its enhancement layer, not an eye.
        val lostStereo = format.sampleMimeType == MimeTypes.VIDEO_H265 && track.secondLayer && track.profile != null && track.profile != 7
        if (!dolbyVision && !lostStereo) return format
        val annexB = format.initializationData.filter { it.size > 4 && NalFraming.splitAnnexB(it).isNotEmpty() }
        return format.buildUpon()
            .setSampleMimeType(if (track.secondLayer) MimeTypes.VIDEO_MV_HEVC else MimeTypes.VIDEO_H265)
            .setCodecs(HEVC_MAIN10)
            .setInitializationData(annexB)
            .build()
    }

    /** The vendored MKV extractor keeps the Dolby Vision configuration to itself; it notes the ID just before the format. */
    private fun matroskaCompatibility(format: Format): Int? =
        if (format.containerMimeType == MimeTypes.VIDEO_MATROSKA) DolbyVisionConversionStats.getLastBlSignalCompatibilityId() else null

    fun inspect(format: Format): DoviTrack {
        var profile: Int? = null
        var level: Int? = null
        var compatibility: Int? = null
        format.codecs?.trim()?.let(DV_HEVC::matchEntire)?.let {
            profile = it.groupValues[2].toIntOrNull()
            level = it.groupValues[3].toIntOrNull()
        }
        if (!isHevc(format)) return DoviTrack(profile, level, null, null, null, null, false)
        val nals = format.initializationData.flatMap { NalFraming.splitAnnexB(it) }.filter { it.size > 2 }
        // Media3 adds the payload of dvcC / dvvC as an extra array, also for profiles it does not know (20).
        format.initializationData.firstOrNull { it.size in 5..64 && it[0].toInt() == 1 && NalFraming.splitAnnexB(it).isEmpty() }?.let { c ->
            fun b(i: Int) = c[i].toInt() and 0xFF
            profile = b(2) shr 1
            level = ((b(2) and 1) shl 5) or (b(3) shr 3)
            compatibility = b(4) shr 4
        }
        val vui = TrackColour.baseSps(format.initializationData)?.vui
        val secondLayer = nals.any { nal -> runCatching { HevcNalUnit.parse(nal).header.layerId != 0 }.getOrDefault(false) }
        val colour = vui?.takeIf { it.colourDescriptionPresent }
        return DoviTrack(profile, level, compatibility, colour?.matrixCoeffs, colour?.transferCharacteristics,
            vui?.takeIf { it.videoSignalTypePresent }?.videoFullRange, secondLayer)
    }

    private fun isHevc(format: Format): Boolean = when (format.sampleMimeType) {
        MimeTypes.VIDEO_H265, MimeTypes.VIDEO_MV_HEVC -> true
        MimeTypes.VIDEO_DOLBY_VISION -> format.codecs?.trim()?.matches(DV_HEVC) == true
        else -> false
    }
}

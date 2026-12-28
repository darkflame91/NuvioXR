package com.nuvio.tv.xr.video

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.hevc.HevcNalType
import com.nuvio.xr.bitstream.hevc.HevcNalUnit
import com.nuvio.xr.bitstream.hevc.HevcSps

/**
 * D126: the colour of an HEVC track whose container says nothing or only half of it (many MKVs: mkvmerge writes no colour
 * element for a raw stream). Media3 reads the SPS only for MP4 and TS. Filled field by field, a stated value always stays:
 * first from the SPS, then from the Dolby Vision base layer compatibility ID.
 */
@UnstableApi
object TrackColour {
    /**
     * [format] with its unset transfer, primaries and range filled; [format] itself when nothing is known. While no source
     * names the transfer nothing is filled: a colour info without one would count as SDR and hide the decoder's dataspace.
     */
    fun fill(format: Format, compatibility: Int?): Format {
        if (format.sampleMimeType != MimeTypes.VIDEO_H265 && format.sampleMimeType != MimeTypes.VIDEO_MV_HEVC) return format
        val stated = format.colorInfo
        val sps = baseSps(format.initializationData)
        val signal = sps?.vui?.takeIf { it.videoSignalTypePresent }
        val description = signal?.takeIf { it.colourDescriptionPresent }
        val base = when (compatibility) {
            1, 6 -> C.COLOR_TRANSFER_ST2084  // HDR10, Blu-ray HDR10
            4 -> C.COLOR_TRANSFER_HLG
            else -> Format.NO_VALUE  // not 2 (SDR): mkvmerge also writes it when the stream names no colours
        }
        val transfer = firstSet(stated?.colorTransfer,
            description?.let { ColorInfo.isoTransferCharacteristicsToColorTransfer(it.transferCharacteristics) }, base)
        if (transfer == Format.NO_VALUE) return format
        val isBase = transfer == base  // the ID says nothing about a stream with another transfer
        val space = firstSet(stated?.colorSpace, description?.let { ColorInfo.isoColorPrimariesToColorSpace(it.colourPrimaries) },
            C.COLOR_SPACE_BT2020.takeIf { isBase })
        val range = firstSet(stated?.colorRange,
            signal?.let { if (it.videoFullRange) C.COLOR_RANGE_FULL else C.COLOR_RANGE_LIMITED }, C.COLOR_RANGE_LIMITED.takeIf { isBase })
        if (stated != null && stated.colorTransfer == transfer && stated.colorSpace == space && stated.colorRange == range) return format
        val filled = (stated?.buildUpon() ?: ColorInfo.Builder())
            .setColorTransfer(transfer).setColorSpace(space).setColorRange(range)
            .setLumaBitdepth(firstSet(stated?.lumaBitdepth, sps?.let { it.bitDepthLumaMinus8 + 8 }))
            .setChromaBitdepth(firstSet(stated?.chromaBitdepth, sps?.let { it.bitDepthChromaMinus8 + 8 }))
            .build()
        return format.buildUpon().setColorInfo(filled).build()
    }

    /** The first readable SPS of the base layer (nuh_layer_id 0), preferably one with a VUI, or null. */
    fun baseSps(initializationData: List<ByteArray>): HevcSps? {
        val all = initializationData.flatMap { NalFraming.splitAnnexB(it) }.filter { it.size > 2 }.mapNotNull { nal ->
            val unit = runCatching { HevcNalUnit.parse(nal) }.getOrNull()
            if (unit == null || unit.header.layerId != 0 || unit.header.type != HevcNalType.SPS) null
            else (HevcSps.parse(unit.rbsp, 0) as? ParseResult.Ok)?.value
        }
        return all.firstOrNull { it.vui != null } ?: all.firstOrNull()
    }

    private fun firstSet(vararg values: Int?): Int = values.firstOrNull { it != null && it != Format.NO_VALUE } ?: Format.NO_VALUE
}

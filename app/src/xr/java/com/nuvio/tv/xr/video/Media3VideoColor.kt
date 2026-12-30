package com.nuvio.tv.xr.video

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import com.nuvio.xr.runtime.color.XrVideoColor

/**
 * Media3 → xr-runtime colour description, from the format of a rendered frame (`VideoFrameMetadataListener`), for
 * `XrExternalTexture.videoColor`. Unset fields keep the SDR defaults (BT.709 limited), matching Media3's own assumption
 * for streams without colour info; HDR transfers default to BT.2020.
 */
object Media3VideoColor {
    /** Frames the player side already converted to SDR BT.709 (Dolby Vision profiles 5 and 20). */
    val CONVERTED_SDR = XrVideoColor(source = XrVideoColor.Source.PLAYER)

    /**
     * The colour of a frame that goes to the theater; null = the decoder's dataspace decides, never the film before.
     * [converted]: the Dolby Vision stage draws it, whatever [format] says. [rgbBuffers]: from our own software decoder.
     */
    fun ofFrame(format: Format, converted: Boolean, rgbBuffers: Boolean = false): XrVideoColor? = when {
        converted -> CONVERTED_SDR
        rgbBuffers -> (from(format) ?: XrVideoColor.SDR_DEFAULT).copy(rgbBuffers = true)
        else -> from(format)
    }

    fun from(format: Format?): XrVideoColor? = format?.colorInfo?.let(::from)

    fun from(info: ColorInfo): XrVideoColor {
        val transfer = when (info.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> XrVideoColor.Transfer.PQ
            C.COLOR_TRANSFER_HLG -> XrVideoColor.Transfer.HLG
            else -> XrVideoColor.Transfer.SDR
        }
        val primaries = when (info.colorSpace) {
            C.COLOR_SPACE_BT709 -> XrVideoColor.Primaries.BT709
            C.COLOR_SPACE_BT601 -> XrVideoColor.Primaries.BT601
            C.COLOR_SPACE_BT2020 -> XrVideoColor.Primaries.BT2020
            else -> if (transfer == XrVideoColor.Transfer.SDR) XrVideoColor.Primaries.BT709 else XrVideoColor.Primaries.BT2020
        }
        val range = if (info.colorRange == C.COLOR_RANGE_FULL) XrVideoColor.Range.FULL else XrVideoColor.Range.LIMITED
        val bitDepth = info.lumaBitdepth.takeIf { it != Format.NO_VALUE && it > 0 }
            ?: if (transfer == XrVideoColor.Transfer.SDR) 8 else 10
        return XrVideoColor(transfer, primaries, range, bitDepth, source = XrVideoColor.Source.PLAYER)
            .withHdrStaticInfo(info.hdrStaticInfo)
    }
}

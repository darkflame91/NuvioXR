package com.nuvio.xr.runtime.color

/**
 * Colour description of the frames in an external texture: transfer, primaries (which also select the Y'CbCr matrix),
 * range, bit depth and the HDR10 static metadata. xr-runtime stays player-agnostic: the player glue maps its own format
 * into this (Media3: `app/src/xr/.../video/Media3VideoColor`, from `Format.colorInfo`) and sets
 * [com.nuvio.xr.runtime.XrExternalTexture.videoColor]. Without it, the buffer's Android dataspace is used where the
 * platform exposes it (API 33+, [fromDataSpace]); without both, SDR BT.709 limited.
 */
data class XrVideoColor(
    val transfer: Transfer = Transfer.SDR,
    val primaries: Primaries = Primaries.BT709,
    val range: Range = Range.LIMITED,
    /** Luma bit depth (8 for SDR, 10 for HDR10/HLG); only scales the GL_EXT_YUV_target conversion. */
    val bitDepth: Int = 8,
    /** HDR10 static metadata (CTA-861.3); 0 = unknown. */
    val maxCllNits: Int = 0,
    val maxFallNits: Int = 0,
    val masteringMaxNits: Int = 0,
    val source: Source = Source.DEFAULT,
    /** The buffers are R'G'B' in this transfer and these primaries already, not Y'CbCr. */
    val rgbBuffers: Boolean = false,
) {
    enum class Transfer { SDR, PQ, HLG }

    /** Colour primaries; [BT601]/[BT709]/[BT2020] also pick the Y'CbCr matrix (BT.2020 non-constant luminance). */
    enum class Primaries { BT601, BT709, BT2020, UNKNOWN }

    enum class Range { LIMITED, FULL }

    /** Where the description came from (for logs). */
    enum class Source { DEFAULT, PLAYER, DATASPACE }

    val isHdr: Boolean get() = transfer != Transfer.SDR

    /** Short form for logs and reports, e.g. `PQ BT2020 LIMITED 10-bit maxCLL 1000`. */
    fun describe(): String = buildString {
        append("$transfer $primaries $range $bitDepth-bit")
        if (maxCllNits > 0) append(" maxCLL $maxCllNits")
        if (maxFallNits > 0) append(" maxFALL $maxFallNits")
        if (masteringMaxNits > 0) append(" mastering $masteringMaxNits")
        append(" ($source)")
    }

    /** Copy with the HDR10 static metadata of a CTA-861.3 blob added (see [parseHdrStaticInfo]). */
    fun withHdrStaticInfo(blob: ByteArray?): XrVideoColor {
        val info = parseHdrStaticInfo(blob) ?: return this
        return copy(maxCllNits = info.maxCll, maxFallNits = info.maxFall, masteringMaxNits = info.masteringMax)
    }

    data class HdrStaticInfo(val masteringMax: Int, val masteringMinTenThousandths: Int, val maxCll: Int, val maxFall: Int)

    companion object {
        val SDR_DEFAULT = XrVideoColor()

        // android.hardware.DataSpace bit fields (API 33 constants; the values exist since API 24 in the HAL).
        private const val STANDARD_SHIFT = 16
        private const val STANDARD_MASK = 63 shl STANDARD_SHIFT
        private const val TRANSFER_SHIFT = 22
        private const val TRANSFER_MASK = 31 shl TRANSFER_SHIFT
        private const val RANGE_SHIFT = 27
        private const val RANGE_MASK = 7 shl RANGE_SHIFT

        /**
         * Maps an Android dataspace (`SurfaceTexture.getDataSpace()`, set by MediaCodec from the stream's colour
         * aspects) to a description, or null when it says nothing useful (0 / legacy values without fields).
         * Standards: BT709 1, BT601_* 2..5, BT2020(_CONSTANT_LUMINANCE) 6..7; transfers: ST2084 7, HLG 8; ranges: FULL 1,
         * LIMITED 2.
         */
        fun fromDataSpace(dataSpace: Int): XrVideoColor? {
            val standard = (dataSpace and STANDARD_MASK) ushr STANDARD_SHIFT
            val transfer = (dataSpace and TRANSFER_MASK) ushr TRANSFER_SHIFT
            val range = (dataSpace and RANGE_MASK) ushr RANGE_SHIFT
            if (standard == 0 && transfer == 0 && range == 0) return null
            val t = when (transfer) {
                7 -> Transfer.PQ
                8 -> Transfer.HLG
                else -> Transfer.SDR
            }
            val p = when (standard) {
                1 -> Primaries.BT709
                in 2..5 -> Primaries.BT601
                6, 7 -> Primaries.BT2020
                0 -> if (t == Transfer.SDR) Primaries.BT709 else Primaries.BT2020
                else -> Primaries.UNKNOWN
            }
            val r = if (range == 1) Range.FULL else Range.LIMITED
            return XrVideoColor(t, p, r, bitDepth = if (t == Transfer.SDR) 8 else 10, source = Source.DATASPACE)
        }

        /**
         * CTA-861.3 static metadata as Media3 stores it in `ColorInfo.hdrStaticInfo`: 25 bytes, little endian: type
         * (0), display primaries R/G/B and white point x, y (8 x uint16), max mastering luminance (cd/m²), min mastering
         * luminance (0.0001 cd/m²), MaxCLL, MaxFALL. Null if absent or too short.
         */
        fun parseHdrStaticInfo(blob: ByteArray?): HdrStaticInfo? {
            if (blob == null || blob.size < 25) return null
            fun u16(offset: Int) = (blob[offset].toInt() and 0xff) or ((blob[offset + 1].toInt() and 0xff) shl 8)
            return HdrStaticInfo(masteringMax = u16(17), masteringMinTenThousandths = u16(19), maxCll = u16(21), maxFall = u16(23))
        }
    }
}

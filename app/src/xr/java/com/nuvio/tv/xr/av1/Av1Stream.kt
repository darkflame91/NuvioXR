package com.nuvio.tv.xr.av1

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import com.nuvio.xr.runtime.av1.Av1Native

/** What the AV1 decoder needs to know about a stream. Pure. */
@UnstableApi
internal object Av1Stream {
    /** H.273 codes of a decoded frame; 2 = unspecified. */
    data class Codes(val primaries: Int, val transfer: Int, val matrix: Int, val fullRange: Boolean)

    /** [color] describes the film, [matrix] (H.273) turns its samples into R'G'B', [dataSpace] and [tone] are for the result. */
    data class Colour(val color: ColorInfo, val matrix: Int, val dataSpace: Int, val tone: Int)

    private const val BT709 = 1
    private const val BT601 = 6
    private const val BT2020 = 9
    private val KNOWN_MATRICES = setOf(1, 5, 6, 7, 9, 10)

    // android.hardware.DataSpace (its constants are newer than the oldest supported Android).
    private const val STANDARD_BT709 = 1 shl 16
    private const val STANDARD_BT601 = 4 shl 16
    private const val STANDARD_BT2020 = 6 shl 16
    private const val TRANSFER_SRGB = 2 shl 22
    private const val TRANSFER_SMPTE_170M = 3 shl 22
    private const val TRANSFER_PQ = 7 shl 22
    private const val TRANSFER_HLG = 8 shl 22
    private const val RANGE_FULL = 1 shl 27

    /**
     * What the container states ([stated]) wins, as with the platform's decoders; the stream fills the rest.
     * [convertHdr]: for the window, where the Quest cuts off R'G'B' buffers with HDR at 200 nits (it shows only a
     * decoder's YUV buffers in full); the theater converts HDR itself.
     */
    fun colour(stated: ColorInfo?, codes: Codes, bits: Int, height: Int, convertHdr: Boolean = false): Colour {
        val transfer = firstSet(stated?.colorTransfer, ColorInfo.isoTransferCharacteristicsToColorTransfer(codes.transfer),
            C.COLOR_TRANSFER_SDR)
        val hdr = transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG
        val space = firstSet(stated?.colorSpace, ColorInfo.isoColorPrimariesToColorSpace(codes.primaries),
            when {
                hdr || codes.matrix == BT2020 || codes.matrix == BT2020 + 1 -> C.COLOR_SPACE_BT2020
                codes.matrix == 5 || codes.matrix == BT601 || (codes.matrix != BT709 && height < 720) -> C.COLOR_SPACE_BT601
                else -> C.COLOR_SPACE_BT709
            })
        val matrix = codes.matrix.takeIf { it in KNOWN_MATRICES } ?: when (space) {
            C.COLOR_SPACE_BT2020 -> BT2020
            C.COLOR_SPACE_BT601 -> BT601
            else -> BT709
        }
        val color = (stated?.buildUpon() ?: ColorInfo.Builder())
            .setColorTransfer(transfer).setColorSpace(space)
            .setColorRange(if (codes.fullRange) C.COLOR_RANGE_FULL else C.COLOR_RANGE_LIMITED)
            .setLumaBitdepth(bits).setChromaBitdepth(bits)
            .build()
        val dataSpace = RANGE_FULL or when (space) {
            C.COLOR_SPACE_BT2020 -> STANDARD_BT2020
            C.COLOR_SPACE_BT601 -> STANDARD_BT601
            else -> STANDARD_BT709
        } or when (transfer) {
            C.COLOR_TRANSFER_ST2084 -> if (convertHdr) TRANSFER_SRGB else TRANSFER_PQ
            C.COLOR_TRANSFER_HLG -> if (convertHdr) TRANSFER_SRGB else TRANSFER_HLG
            else -> TRANSFER_SMPTE_170M
        }
        val tone = if (!convertHdr) Av1Native.TONE_KEEP else when (transfer) {
            C.COLOR_TRANSFER_ST2084 -> Av1Native.TONE_PQ
            C.COLOR_TRANSFER_HLG -> Av1Native.TONE_HLG
            else -> Av1Native.TONE_KEEP
        }
        return Colour(color, matrix, dataSpace, tone)
    }

    private fun firstSet(vararg values: Int?): Int = values.first { it != null && it != Format.NO_VALUE }!!

    /**
     * The sequence header the container keeps apart from the frames (`av1C`, after its 4 bytes of fields), or null.
     * Files may leave it out of the frames, so the decoder gets it at the start and after every seek.
     */
    fun sequenceHeader(initializationData: List<ByteArray>): ByteArray? {
        val data = initializationData.firstOrNull() ?: return null
        val isConfig = data.size >= 4 && data[0] == 0x81.toByte() // marker and version 1; never the start of an OBU
        val obus = if (isConfig) data.copyOfRange(4, data.size) else data
        return obus.takeIf { it.isNotEmpty() }
    }

    /** How many decoded frames may exist at once: half a second in advance, but no more than 200 MB. */
    fun framesAhead(width: Int, height: Int, bits: Int): Int {
        val bytes = width.toLong() * height * 3 / 2 * (if (bits > 8) 2 else 1)
        return (200_000_000L / bytes.coerceAtLeast(1)).coerceIn(4, 12).toInt()
    }
}

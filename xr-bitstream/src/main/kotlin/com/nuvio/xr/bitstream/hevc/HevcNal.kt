package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.Rbsp
import com.nuvio.xr.bitstream.malformed

/** nal_unit_type values (H.265 Table 7-1). */
object HevcNalType {
    const val TRAIL_N = 0
    const val TRAIL_R = 1
    const val TSA_N = 2
    const val TSA_R = 3
    const val STSA_N = 4
    const val STSA_R = 5
    const val RADL_N = 6
    const val RADL_R = 7
    const val RASL_N = 8
    const val RASL_R = 9
    const val BLA_W_LP = 16
    const val BLA_W_RADL = 17
    const val BLA_N_LP = 18
    const val IDR_W_RADL = 19
    const val IDR_N_LP = 20
    const val CRA_NUT = 21
    const val RSV_IRAP_VCL23 = 23
    const val VPS = 32
    const val SPS = 33
    const val PPS = 34
    const val AUD = 35
    const val EOS = 36
    const val EOB = 37
    const val FD = 38
    const val SEI_PREFIX = 39
    const val SEI_SUFFIX = 40
    /** UNSPEC62: a Dolby Vision RPU. */
    const val DOVI_RPU = 62

    fun isVcl(type: Int) = type in 0..31
    /** Slice segment NAL units this library parses (0..9 and 16..21; the reserved VCL types are rejected). */
    fun isSlice(type: Int) = type in 0..9 || type in 16..21
    fun isIrap(type: Int) = type in BLA_W_LP..RSV_IRAP_VCL23
    fun isIdr(type: Int) = type == IDR_W_RADL || type == IDR_N_LP
    /** Sub-layer non-reference picture (Table 7-1: TRAIL_N, TSA_N, STSA_N, RADL_N, RASL_N, RSV_VCL_N10/12/14). */
    fun isSubLayerNonReference(type: Int) = type <= 14 && type % 2 == 0
}

/** nal_unit_header() (H.265 §7.3.1.2): two bytes. */
data class HevcNalHeader(val type: Int, val layerId: Int, val temporalIdPlus1: Int) {
    init {
        require(type in 0..63 && layerId in 0..63 && temporalIdPlus1 in 0..7) { "bad NAL header $this" }
    }

    val temporalId: Int get() = temporalIdPlus1 - 1

    fun toBytes(): ByteArray = byteArrayOf(
        ((type shl 1) or (layerId ushr 5)).toByte(),
        (((layerId and 0x1F) shl 3) or temporalIdPlus1).toByte(),
    )

    companion object {
        const val SIZE = 2

        fun parse(nal: ByteArray, offset: Int = 0): HevcNalHeader {
            if (nal.size - offset < 2) malformed("NAL unit shorter than its 2-byte header")
            val b0 = nal[offset].toInt() and 0xFF
            val b1 = nal[offset + 1].toInt() and 0xFF
            if (b0 and 0x80 != 0) malformed("forbidden_zero_bit is 1")
            val tid = b1 and 0x07
            if (tid == 0) malformed("nuh_temporal_id_plus1 is 0")
            return HevcNalHeader(type = (b0 ushr 1) and 0x3F, layerId = ((b0 and 1) shl 5) or (b1 ushr 3), temporalIdPlus1 = tid)
        }
    }
}

/** One NAL unit split into its header and RBSP (emulation prevention removed). */
class HevcNalUnit(val header: HevcNalHeader, val rbsp: ByteArray) {
    /** The NAL unit bytes (header + payload with emulation prevention), without start code or length prefix. */
    fun toBytes(): ByteArray = header.toBytes() + Rbsp.escape(rbsp)

    companion object {
        fun parse(nal: ByteArray): HevcNalUnit =
            HevcNalUnit(HevcNalHeader.parse(nal), Rbsp.unescape(nal, HevcNalHeader.SIZE, nal.size))

        /** Builds the NAL unit bytes from a header and an RBSP. */
        fun toBytes(header: HevcNalHeader, rbsp: ByteArray): ByteArray = header.toBytes() + Rbsp.escape(rbsp)
    }
}

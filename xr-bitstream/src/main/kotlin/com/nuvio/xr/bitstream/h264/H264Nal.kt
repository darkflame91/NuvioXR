package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.Rbsp
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported

/** nal_unit_type values (H.264 Table 7-1). */
object H264NalType {
    const val SLICE = 1
    const val DPA = 2
    const val DPC = 4
    const val IDR = 5
    const val SEI = 6
    const val SPS = 7
    const val PPS = 8
    const val AUD = 9
    const val END_OF_SEQ = 10
    const val END_OF_STREAM = 11
    const val FILLER = 12
    const val SPS_EXT = 13
    const val PREFIX = 14
    const val SUBSET_SPS = 15
    const val SLICE_EXT = 20
    const val SLICE_EXT_3D = 21
    /** Not in H.264: Blu-ray dependent-view streams start each access unit with this type (a delimiter). */
    const val BD_DEPENDENT_DELIMITER = 24

    fun isVcl(type: Int) = type in 1..5 || type == SLICE_EXT || type == SLICE_EXT_3D
    fun hasMvcHeader(type: Int) = type == PREFIX || type == SLICE_EXT || type == SLICE_EXT_3D
}

/** nal_unit_header_mvc_extension() (H.264 G.7.3.1.1), three bytes after svc_extension_flag = 0. */
data class MvcNalExtension(
    val nonIdrFlag: Boolean,
    val priorityId: Int,
    val viewId: Int,
    val temporalId: Int,
    val anchorPicFlag: Boolean,
    val interViewFlag: Boolean,
    val reservedOneBit: Int = 1,
)

/** nal_unit() header (H.264 §7.3.1): one byte, plus the MVC extension for types 14 and 20. */
data class H264NalHeader(val nalRefIdc: Int, val type: Int, val mvc: MvcNalExtension? = null) {
    init {
        require(nalRefIdc in 0..3 && type in 0..31) { "bad NAL header $this" }
        require((mvc != null) == H264NalType.hasMvcHeader(type)) { "MVC extension presence does not match type $type" }
    }

    val size: Int get() = if (mvc != null) 4 else 1

    fun toBytes(): ByteArray {
        val b0 = ((nalRefIdc shl 5) or type).toByte()
        val m = mvc ?: return byteArrayOf(b0)
        // svc_extension_flag (0), non_idr_flag, priority_id(6), view_id(10), temporal_id(3), anchor, inter_view, reserved
        val v = (0L shl 23) or ((if (m.nonIdrFlag) 1L else 0L) shl 22) or (m.priorityId.toLong() shl 16) or
            (m.viewId.toLong() shl 6) or (m.temporalId.toLong() shl 3) or ((if (m.anchorPicFlag) 1L else 0L) shl 2) or
            ((if (m.interViewFlag) 1L else 0L) shl 1) or m.reservedOneBit.toLong()
        return byteArrayOf(b0, (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    }

    companion object {
        fun parse(nal: ByteArray): H264NalHeader {
            if (nal.isEmpty()) malformed("empty NAL unit")
            val b0 = nal[0].toInt() and 0xFF
            if (b0 and 0x80 != 0) malformed("forbidden_zero_bit is 1")
            val type = b0 and 0x1F
            val refIdc = b0 ushr 5
            if (!H264NalType.hasMvcHeader(type)) return H264NalHeader(refIdc, type)
            if (nal.size < 4) malformed("NAL unit type $type shorter than its 4-byte header")
            val v = ((nal[1].toInt() and 0xFF) shl 16) or ((nal[2].toInt() and 0xFF) shl 8) or (nal[3].toInt() and 0xFF)
            if (type == H264NalType.SLICE_EXT_3D) unsupported("3D-AVC NAL unit (type 21)")
            if (v ushr 23 != 0) unsupported("SVC NAL unit header extension (type $type, svc_extension_flag 1)")
            val ext = MvcNalExtension(
                nonIdrFlag = (v ushr 22) and 1 == 1,
                priorityId = (v ushr 16) and 0x3F,
                viewId = (v ushr 6) and 0x3FF,
                temporalId = (v ushr 3) and 7,
                anchorPicFlag = (v ushr 2) and 1 == 1,
                interViewFlag = (v ushr 1) and 1 == 1,
                reservedOneBit = v and 1,
            )
            return H264NalHeader(refIdc, type, ext)
        }
    }
}

/** One NAL unit split into its header and RBSP (emulation prevention removed). */
class H264NalUnit(val header: H264NalHeader, val rbsp: ByteArray) {
    val type: Int get() = header.type

    /** The NAL unit bytes (header + payload with emulation prevention), without start code or length prefix. */
    fun toBytes(): ByteArray = toBytes(header, rbsp)

    companion object {
        fun parse(nal: ByteArray): H264NalUnit {
            val h = H264NalHeader.parse(nal)
            return H264NalUnit(h, Rbsp.unescape(nal, h.size, nal.size))
        }

        fun toBytes(header: H264NalHeader, rbsp: ByteArray): ByteArray = header.toBytes() + Rbsp.escape(rbsp)
    }
}

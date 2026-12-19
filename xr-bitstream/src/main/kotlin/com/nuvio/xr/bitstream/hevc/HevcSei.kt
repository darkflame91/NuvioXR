package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.malformed
import java.io.ByteArrayOutputStream

/** One sei_message() (H.265 §7.3.5): payload type, and the message bytes from the type bytes to the end of the payload. */
class HevcSeiMessage(val payloadType: Int, val payloadOffset: Int, val payloadSize: Int, val messageBytes: ByteArray) {
    fun payload(): ByteArray = messageBytes.copyOfRange(payloadOffset, payloadOffset + payloadSize)
}

/** SEI RBSP splitting and joining (sei_rbsp(), §7.3.2.4), and the few SEI payloads the MV-HEVC rewrite reads. */
object HevcSei {
    const val BUFFERING_PERIOD = 0
    const val PIC_TIMING = 1
    const val ACTIVE_PARAMETER_SETS = 129
    const val DECODING_UNIT_INFO = 130
    const val SCALABLE_NESTING = 133
    const val THREE_DIMENSIONAL_REFERENCE_DISPLAYS_INFO = 176

    /** Splits an SEI RBSP into its messages (Malformed when the messages overrun or the trailing bits are wrong). */
    fun split(rbsp: ByteArray): List<HevcSeiMessage> {
        if (rbsp.isEmpty() || rbsp.last().toInt() and 0xFF != 0x80) malformed("SEI RBSP does not end in rbsp_trailing_bits")
        val out = ArrayList<HevcSeiMessage>()
        var p = 0
        val end = rbsp.size - 1
        while (p < end) {
            val start = p
            var type = 0
            while (p < end && rbsp[p].toInt() and 0xFF == 0xFF) { type += 255; p++ }
            if (p >= end) malformed("SEI payload type past the end")
            type += rbsp[p++].toInt() and 0xFF
            var size = 0
            while (p < end && rbsp[p].toInt() and 0xFF == 0xFF) { size += 255; p++ }
            if (p >= end) malformed("SEI payload size past the end")
            size += rbsp[p++].toInt() and 0xFF
            if (size > end - p) malformed("SEI payload of $size bytes past the end")
            val headerLen = p - start
            p += size
            out += HevcSeiMessage(type, headerLen, size, rbsp.copyOfRange(start, p))
        }
        return out
    }

    /** The SEI RBSP of [messages] (each as split), with rbsp_trailing_bits. */
    fun join(messages: List<HevcSeiMessage>): ByteArray {
        val out = ByteArrayOutputStream()
        for (m in messages) out.write(m.messageBytes)
        out.write(0x80)
        return out.toByteArray()
    }

    /**
     * left_view_id[0] and right_view_id[0] of a three_dimensional_reference_displays_info() payload (H.265 §G.14.2.3 /
     * F.14.2.3: prec_ref_display_width, ref_viewing_distance_flag, [prec_ref_viewing_dist], num_ref_displays_minus1,
     * then per display left_view_id, right_view_id, ...). Only the first reference display is read.
     */
    fun referenceDisplayViewIds(payload: ByteArray): Pair<Int, Int> {
        val r = BitReader(payload)
        r.readUe() // prec_ref_display_width
        if (r.readFlag()) r.readUe() // ref_viewing_distance_flag, prec_ref_viewing_dist
        r.readUe() // num_ref_displays_minus1
        val left = r.readUe()
        val right = r.readUe()
        return left to right
    }
}

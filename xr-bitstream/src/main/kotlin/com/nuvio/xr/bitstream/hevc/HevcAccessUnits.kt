package com.nuvio.xr.bitstream.hevc

/**
 * Groups the NAL units of an Annex B stream into access units (H.265 §7.4.2.4.4 with the multi-layer rule of
 * §F.7.4.2.4.4, simplified): after a VCL NAL unit of the current access unit, a new one starts at the first base-layer
 * AUD, VPS, SPS, PPS, prefix SEI, NAL unit of type 41..44 or 48..55, or base-layer slice segment with
 * first_slice_segment_in_pic_flag = 1. NAL units of layers > 0 (parameter sets, SEI, slices) never start one.
 */
object HevcAccessUnits {
    fun split(nals: List<ByteArray>): List<List<ByteArray>> {
        val out = ArrayList<List<ByteArray>>()
        var cur = ArrayList<ByteArray>()
        var seenVcl = false
        for (n in nals) {
            val h = HevcNalHeader.parse(n)
            val vcl = HevcNalType.isVcl(h.type)
            val starts = h.layerId == 0 && when {
                vcl -> n.size > 2 && (n[2].toInt() and 0x80) != 0
                else -> h.type in 32..35 || h.type == HevcNalType.SEI_PREFIX || h.type in 41..44 || h.type in 48..55
            }
            if (starts && seenVcl) {
                out += cur
                cur = ArrayList()
                seenVcl = false
            }
            cur += n
            if (vcl) seenVcl = true
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }
}

package com.nuvio.tv.xr.dovi

import com.nuvio.xr.bitstream.hevc.HevcNalType

/** HF10: finds the RPU NAL unit (type 62) at the end of an Annex B access unit without reading the picture data. */
object DoviRpuFinder {
    /** How much of an access unit's end is searched: RPUs are a few hundred bytes and come last (before an EOS at most). */
    const val TAIL_BYTES = 8 * 1024

    /** The last RPU NAL unit in [tail] (its first [length] bytes), header included, or null. */
    fun find(tail: ByteArray, length: Int = tail.size): ByteArray? {
        var end = length
        var i = length - 3
        while (i >= 0) {
            if (tail[i].toInt() != 0 || tail[i + 1].toInt() != 0 || tail[i + 2].toInt() != 1) {
                i--
                continue
            }
            val start = i + 3
            if (end - start > 2 && (tail[start].toInt() shr 1) and 0x3F == HevcNalType.DOVI_RPU) {
                while (end > start && tail[end - 1].toInt() == 0) end--  // trailing zeros and the next start code's zero_byte
                return tail.copyOfRange(start, end)
            }
            end = i
            i -= 3
        }
        return null
    }
}

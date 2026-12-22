package com.nuvio.xr.bitstream.dovi

import com.nuvio.xr.bitstream.BitWriter
import com.nuvio.xr.bitstream.Rbsp

/**
 * Writes a Dolby Vision RPU NAL unit (one mapping, polynomial pieces) for tests and for the synthetic IPT clip
 * (xr-scripts/make_dv_ipt.py uses the same layout). Coefficients are real numbers.
 */
object TestRpu {
    val IPT_YCC = intArrayOf(8192, 799, 1681, 8192, -933, 1091, 8192, 267, -5545)
    val IPT_LMS = intArrayOf(17081, -349, -349, -349, 17081, -349, -349, -349, 17081)
    val YCC_2020 = intArrayOf(9574, 0, 13802, 9574, -1540, -5348, 9574, 17610, 0)
    val LMS_2020 = intArrayOf(7222, 8771, 390, 2654, 12430, 1300, 0, 422, 15962)
    private const val DENOM = 23

    fun nal(
        profile: Int, fullRange: Boolean, ycc: IntArray, lms: IntArray, space: Int, maxPq: Int = 3079, layerId: Int = 0,
        /** Per component: the pivots, and per piece c0, c1, c2. */
        pivots: List<List<Int>> = List(3) { listOf(0, 1023) },
        poly: List<List<List<Double>>> = List(3) { listOf(listOf(0.0, 1.0, 0.0)) },
    ): ByteArray {
        val w = BitWriter()
        w.writeBits(0x19, 8)
        w.writeBits(2, 6); w.writeBits(18, 11); w.writeBits(profile, 4); w.writeBits(0, 4)
        w.writeBits(1, 1); w.writeBits(0, 1); w.writeBits(0, 2); w.writeUe(DENOM); w.writeBits(1, 2); w.writeBits(if (fullRange) 1 else 0, 1)
        w.writeUe(2); w.writeUe(2); w.writeUe(4); w.writeBits(0, 1); w.writeBits(0, 3); w.writeBits(0, 1); w.writeBits(1, 1)
        w.writeBits(1, 1); w.writeBits(0, 1); w.writeUe(0); w.writeUe(0); w.writeUe(0)
        for (p in pivots) {
            w.writeUe(p.size - 2)
            var last = 0
            for (v in p) { w.writeBits(v - last, 10); last = v }
        }
        w.writeUe(0); w.writeUe(0)
        for (c in poly) for (piece in c) {
            w.writeUe(0); w.writeUe(1)
            for (v in piece) {
                val fixed = Math.round(v * (1L shl DENOM))
                w.writeSe((fixed shr DENOM).toInt()); w.writeBits((fixed and ((1L shl DENOM) - 1)).toInt(), DENOM)
            }
        }
        w.writeUe(0); w.writeUe(0); w.writeUe(1)
        for (v in ycc) w.writeBits(v and 0xFFFF, 16)
        for (v in if (space == 2) intArrayOf(0, 1 shl 27, 1 shl 27) else intArrayOf(1 shl 24, 1 shl 27, 1 shl 27)) { w.writeBits(v ushr 16, 16); w.writeBits(v and 0xFFFF, 16) }
        for (v in lms) w.writeBits(v and 0xFFFF, 16)
        w.writeBits(65535, 16); w.writeBits(0, 16); w.writeBits(0, 16); w.writeBits(0, 16); w.writeBits(0, 16)
        w.writeBits(12, 5); w.writeBits(space, 2); w.writeBits(0, 2); w.writeBits(1, 2)
        w.writeBits(7, 12); w.writeBits(maxPq, 12); w.writeBits(42, 10)
        w.writeUe(0) // no extension blocks
        while (!w.byteAligned) w.writeBits(0, 1)
        val body = w.toByteArray()
        val crc = DoviRpu.crc32(body, 1, body.size)
        val rbsp = body + ByteArray(4) { (crc shr (24 - 8 * it)).toByte() } + 0x80.toByte()
        return byteArrayOf(0x7C, ((layerId shl 3) or 1).toByte()) + Rbsp.escape(rbsp)
    }
}

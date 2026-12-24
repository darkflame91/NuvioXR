package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.Rbsp

/**
 * The subtitle depth values of a 3D Blu-ray ("offset metadata", P4.5h): one per picture and offset sequence, for the
 * pictures of a group in display order. In the second view, in the SEI of a group's first access unit: an MVC scalable
 * nesting SEI with a user_data_unregistered SEI whose data starts with "OFMD".
 *
 * Layout after "OFMD", checked against real streams (ARCHITECTURE-bitstream-mvc.md M7): marker and frame rate code (1);
 * display time of the group's first picture (5); number of sequences (6 bits of 1); number of pictures (7 bits of 1);
 * reserved (2); then for each sequence one byte per picture: bit 7 = behind the screen, bits 0..6 = pixels, 0x80 = none.
 */
class OffsetMetadata private constructor(
    /** Clock of the clip, 90 kHz. */
    val pts: Long,
    val frameRateCode: Int,
    val sequences: Int,
    val frames: Int,
    private val values: ByteArray,
) {
    /** Duration of a picture; null for a code that a 3D disc doesn't use. */
    val frameUs: Double? get() = FRAME_US.getOrNull(frameRateCode)?.takeIf { it > 0 }

    /** Pixels of the 1920 (or 1280) wide picture that each eye's subtitle moves; + = in front of the screen. Null: not defined. */
    fun offset(sequence: Int, frame: Int): Int? {
        if (sequence !in 0 until sequences || frame !in 0 until frames) return null
        val value = values[sequence * frames + frame].toInt() and 0xFF
        return if (value == UNDEFINED) null else if (value and 0x80 != 0) -(value and 0x7F) else value
    }

    fun isDefined(sequence: Int): Boolean = (0 until frames).any { offset(sequence, it) != null }

    fun sameValues(a: Int, b: Int): Boolean = (0 until frames).all { offset(a, it) == offset(b, it) }

    companion object {
        private const val UNDEFINED = 0x80
        private const val SEI = 6
        private const val PAYLOAD_USER_DATA = 5
        private const val PAYLOAD_MVC_NESTING = 37
        private const val HEADER = 14
        private val NAME = "OFMD".toByteArray(Charsets.US_ASCII)
        private val UUID = intArrayOf(0x17, 0xEE, 0x8C, 0x60, 0xF8, 0x4D, 0x11, 0xD9, 0x8C, 0xD6, 0x08, 0x00, 0x20, 0x0C, 0x9A, 0x66)
            .map(Int::toByte).toByteArray()

        /** 23.976, 24, 25, 29.97, 50 and 59.94 pictures a second, by code. */
        private val FRAME_US = doubleArrayOf(0.0, 1_001_000 / 24.0, 1_000_000 / 24.0, 40_000.0, 1_001_000 / 30.0, 0.0, 20_000.0, 1_001_000 / 60.0)

        /** From a NAL unit without start code. Null when it holds none, or a damaged one. Never throws. */
        fun parse(nal: ByteArray): OffsetMetadata? {
            // The name has no zeros, so it reads the same before the emulation prevention bytes are taken out.
            if (nal.size < HEADER + UUID.size || nal[0].toInt() and 0x1F != SEI || indexOf(nal, NAME) < 0) return null
            val data = Rbsp.unescape(nal, 1, nal.size)
            return messages(data, 0, data.size, nested = false)
        }

        private fun messages(b: ByteArray, from: Int, to: Int, nested: Boolean): OffsetMetadata? {
            var at = from
            while (at + 2 <= to) {
                var type = 0
                while (at < to && b[at] == 0xFF.toByte()) { type += 255; at++ }
                if (at >= to) return null
                type += b[at++].toInt() and 0xFF
                var size = 0
                while (at < to && b[at] == 0xFF.toByte()) { size += 255; at++ }
                if (at >= to) return null
                size += b[at++].toInt() and 0xFF
                val end = at + size
                if (end > to) return null
                val found = when {
                    type == PAYLOAD_USER_DATA -> body(b, at, end)
                    type == PAYLOAD_MVC_NESTING && !nested -> nestedAt(b, at, end)?.let { messages(b, it, end, nested = true) }
                    else -> null
                }
                if (found != null) return found
                at = end
            }
            return null
        }

        /** Where the nested messages start: after mvc_scalable_nesting's list of views (H.264 G.13.1.1). */
        private fun nestedAt(b: ByteArray, from: Int, to: Int): Int? {
            var bit = from * 8
            val end = to * 8
            fun next(): Int = if (bit < end) (b[bit shr 3].toInt() shr (7 - (bit++ and 7))) and 1 else -1
            fun ue(): Int {
                var zeros = 0
                while (true) when (next()) {
                    0 -> if (++zeros > 10) return -1
                    1 -> break
                    else -> return -1
                }
                var v = 1
                repeat(zeros) { v = v * 2 + maxOf(0, next()) }
                return v - 1
            }
            if (next() == 1) {  // operation_point_flag
                val views = ue()
                if (views < 0) return null
                bit += 10 * (views + 1) + 3
            } else if (next() == 0) {  // not all view components of the access unit
                val views = ue()
                if (views < 0) return null
                bit += 10 * (views + 1)
            }
            return ((bit + 7) shr 3).takeIf { it < to }
        }

        private fun body(b: ByteArray, from: Int, to: Int): OffsetMetadata? {
            val at = from + UUID.size
            if (at + HEADER > to || !matches(b, from, UUID) || !matches(b, at, NAME)) return null
            fun u8(i: Int) = b[at + i].toInt() and 0xFF
            val sequences = u8(10) and 0x3F
            val frames = u8(11) and 0x7F
            if (at + HEADER + sequences * frames > to) return null
            val pts = ((u8(5) and 7).toLong() shl 30) or ((u8(6) and 0x7F).toLong() shl 23) or (u8(7).toLong() shl 15) or
                ((u8(8) and 0x7F).toLong() shl 8) or u8(9).toLong()
            return OffsetMetadata(pts, u8(4) and 0x0F, sequences, frames, b.copyOfRange(at + HEADER, at + HEADER + sequences * frames))
        }

        private fun matches(b: ByteArray, at: Int, wanted: ByteArray) = wanted.indices.all { b[at + it] == wanted[it] }

        private fun indexOf(b: ByteArray, wanted: ByteArray): Int = (0..b.size - wanted.size).firstOrNull { matches(b, it, wanted) } ?: -1
    }
}

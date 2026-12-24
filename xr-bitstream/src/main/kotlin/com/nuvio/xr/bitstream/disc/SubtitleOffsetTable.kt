package com.nuvio.xr.bitstream.disc

import com.nuvio.xr.bitstream.h264.OffsetTimeline.PgOffset

/*
 * Which depth values of the second view belong to which PGS stream (P4.5h): the playlist's STN_table_SS, extension data
 * block 2.1. Field layout from libbluray's mpls_parse.c (play items, STN_table) and tsMuxer's tsPacket.cpp (STN_table_SS;
 * Apache-2.0), read as references; see notes:OPEN_SOURCE.
 */
object SubtitleOffsetTable {
    /** By play item, then by PID. Empty without a table; an item whose part is damaged is left out. Never throws. */
    fun parse(data: ByteArray): Map<Int, Map<Int, PgOffset>> {
        val out = LinkedHashMap<Int, Map<Int, PgOffset>>()
        try {
            val f = Fields(data, 0, data.size)
            if (data.size < 20 || String(data, 0, 4, Charsets.ISO_8859_1) != "MPLS") return out
            var table = stereoTable(f) ?: return out
            val list = f.u32(8)
            var item = list + 10
            repeat(f.u16(list + 6)) { index ->
                val itemEnd = item + 2 + f.u16(item)
                val tableEnd = table + 2 + f.u16(table)
                try {
                    val streams = streams(Fields(data, item + 2, itemEnd))
                    out[index] = offsets(Fields(data, table + 2, tableEnd), streams)
                } catch (_: IndexOutOfBoundsException) {
                }
                item = itemEnd
                table = tableEnd
            }
        } catch (_: IndexOutOfBoundsException) {
        }
        return out
    }

    private fun stereoTable(f: Fields): Int? {
        val start = f.u32(16)
        if (start == 0 || f.u32(start) == 0) return null
        for (i in 0 until f.u8(start + 11)) {
            val entry = start + 12 + i * 12
            if (f.u16(entry) == 2 && f.u16(entry + 2) == 1) return start + f.u32(entry + 4)
        }
        return null
    }

    private class Streams(val videos: Int, val pgPids: List<Int?>)

    /** The play item's own STN_table: [f] starts behind its length. */
    private fun streams(f: Fields): Streams {
        val at = f.from
        val multiAngle = f.u8(at + 10) and 0x10 != 0
        // Clip name, flags, STC id, times, UO mask, random access flag, still mode and time.
        var stn = at + 32
        if (multiAngle) stn += 2 + 10 * maxOf(0, f.u8(stn) - 1)
        val videos = f.u8(stn + 4)
        val audios = f.u8(stn + 5)
        val pgs = f.u8(stn + 6)
        var entry = stn + 16
        fun skip() { entry += 1 + f.u8(entry); entry += 1 + f.u8(entry) }
        repeat(videos + audios) { skip() }
        return Streams(videos, List(pgs) { pid(f, entry).also { skip() } })
    }

    private fun pid(f: Fields, entry: Int): Int? = when (f.u8(entry + 1)) {
        1 -> f.u16(entry + 2)
        2 -> f.u16(entry + 4)
        3, 4 -> f.u16(entry + 3)
        else -> null
    }

    private fun offsets(f: Fields, streams: Streams): Map<Int, PgOffset> {
        val out = LinkedHashMap<Int, PgOffset>()
        var at = f.from + 2  // Fixed_offset_during_PopUp_flag
        fun skip() { at += 1 + f.u8(at) }
        repeat(streams.videos) { skip(); skip(); at += 2 }  // number_of_offset_sequences
        for (pid in streams.pgPids) {
            val sequence = f.u8(at)
            val flags = f.u8(at + 1)
            at += 2
            val stereoPair = flags and 4 != 0
            if (stereoPair) { skip(); skip(); at += 2 }
            if (flags and 2 != 0) { skip(); at += 2 }  // for screens of 2.35:1, subtitles at the top
            if (flags and 1 != 0) { skip(); at += 2 }  // or at the bottom
            if (at > f.to) throw IndexOutOfBoundsException()
            if (pid != null) out.putIfAbsent(pid, PgOffset(sequence, stereoPair))
        }
        return out
    }

    private class Fields(private val b: ByteArray, val from: Int, val to: Int) {
        init { if (to > b.size || from > to) throw IndexOutOfBoundsException() }
        fun u8(at: Int): Int = if (at in from until to) b[at].toInt() and 0xFF else throw IndexOutOfBoundsException()
        fun u16(at: Int) = (u8(at) shl 8) or u8(at + 1)
        fun u32(at: Int): Int = ((u16(at) shl 16) or u16(at + 2)).also { if (it < 0 || it > b.size) throw IndexOutOfBoundsException() }
    }
}

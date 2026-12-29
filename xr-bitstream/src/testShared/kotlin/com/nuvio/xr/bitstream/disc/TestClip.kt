package com.nuvio.xr.bitstream.disc

import java.io.ByteArrayOutputStream

/** Builds Blu-ray clips and playlists for tests. */
object TestClip {
    class Unit(val pts: Long, val data: ByteArray)

    /** The checksum at the end of a table (CRC-32/MPEG-2). */
    private fun crc(table: ByteArray): ByteArray {
        var crc = -1
        for (byte in table) {
            crc = crc xor (byte.toInt() shl 24)
            repeat(8) { crc = (crc shl 1) xor (if (crc < 0) 0x04C11DB7 else 0) }
        }
        return ByteArray(4) { (crc shr (24 - 8 * it)).toByte() }
    }

    /**
     * A clip with one stream: PAT and PMT every hundred packets, one PES packet per unit. [sized]: the packets say their
     * length, as a disc's sound does.
     */
    fun m2ts(pid: Int, streamType: Int, units: List<Unit>, pmtTypes: List<Pair<Int, Int>> = listOf(streamType to pid), sized: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        var packets = 0
        val counters = HashMap<Int, Int>()
        fun packet(id: Int, start: Boolean, payload: ByteArray, from: Int): Int {
            val room = 184
            val count = minOf(room, payload.size - from)
            val stuffing = room - count
            val counter = counters.merge(id, 1, Int::plus)!! - 1
            out.write(byteArrayOf(0, 0, 0, 0, 0x47, ((id shr 8) or (if (start) 0x40 else 0)).toByte(), id.toByte(), ((if (stuffing > 0) 0x30 else 0x10) or (counter and 15)).toByte()))
            if (stuffing > 0) {
                out.write(stuffing - 1)
                if (stuffing > 1) out.write(0)
                repeat(stuffing - 2) { out.write(0xFF) }
            }
            out.write(payload, from, count)
            packets++
            return from + count
        }
        fun section(id: Int, table: ByteArray) = packet(id, true, (byteArrayOf(0) + table + crc(table)).let { it + ByteArray(184 - it.size) { -1 } }, 0)
        fun tables() {
            section(0, byteArrayOf(0, 0xB0.toByte(), 13, 0, 1, 0xC1.toByte(), 0, 0, 0, 1, 0xE1.toByte(), 0))
            val streams = pmtTypes.fold(ByteArray(0)) { all, (type, streamPid) -> all + byteArrayOf(type.toByte(), (0xE0 or (streamPid shr 8)).toByte(), streamPid.toByte(), 0xF0.toByte(), 0) }
            section(0x100, byteArrayOf(2, 0xB0.toByte(), (13 + streams.size).toByte(), 0, 1, 0xC1.toByte(), 0, 0, 0xF0.toByte(), 1, 0xF0.toByte(), 0) + streams)
        }
        tables()
        for (unit in units) {
            val p = unit.pts
            val time = byteArrayOf((0x21 or ((p shr 29).toInt() and 14)).toByte(), (p shr 22).toByte(), ((p shr 14).toInt() or 1).toByte(), (p shr 7).toByte(), ((p shl 1).toInt() or 1).toByte())
            val length = if (sized) u16(3 + time.size + unit.data.size) else u16(0)
            val pes = byteArrayOf(0, 0, 1, 0xE0.toByte()) + length + byteArrayOf(0x80.toByte(), 0x80.toByte(), 5) + time + unit.data
            var at = packet(pid, true, pes, 0)
            while (at < pes.size) {
                if (packets % 100 == 0) tables()
                at = packet(pid, false, pes, at)
            }
        }
        return out.toByteArray()
    }

    /**
     * A playlist of [items] (clip, ticks of 1/45000 s). [dependents]: the second view's clips by item, in the 3D
     * extension block after one of another kind.
     */
    fun mpls(
        items: List<Pair<String, Long>>, dependents: Map<Int, String> = emptyMap(), baseIsRight: Boolean = false,
        /** For every item, its PGS streams and what the 3D table says about them (left out when empty). */
        subtitles: List<Subtitle> = emptyList(), angles: Int = 1
    ): ByteArray {
        val streams = if (subtitles.isEmpty()) ByteArray(0) else streamTable(subtitles)
        val playItems = items.fold(ByteArray(0)) { all, (clip, ticks) ->
            val fields = "${clip}M2TS".toByteArray() + byteArrayOf(0, if (angles > 1) 0x11 else 1, 0) + u32(0) + u32(ticks) +
                if (streams.isEmpty()) ByteArray(0)
                else ByteArray(12) + (if (angles > 1) byteArrayOf(angles.toByte(), 0) + ByteArray(10 * (angles - 1)) else ByteArray(0)) + streams
            all + u16(fields.size) + fields
        }
        val list = u32(6L + playItems.size) + u16(0) + u16(items.size) + u16(0) + playItems
        val app = u32(14) + byteArrayOf(0, 1, 0, 0) + ByteArray(8) + byteArrayOf(if (baseIsRight) 0x10 else 0, 0)
        val listAt = 40 + app.size
        val extensionAt = listAt + list.size
        val subItems = dependents.entries.fold(ByteArray(0)) { all, (item, clip) ->
            val fields = "${clip}M2TS".toByteArray() + ByteArray(3) + byteArrayOf(2, 0) + u32(0) + u32(items[item].second) + u16(item) + u32(0)
            all + u16(fields.size) + fields
        }
        val subPath = byteArrayOf(0, 8, 0, 0, 0, dependents.size.toByte()) + subItems
        val block = u32(2L + 4 + subPath.size) + u16(1) + u32(subPath.size.toLong()) + subPath
        val other = if (subtitles.isEmpty()) ByteArray(8) else items.fold(ByteArray(0)) { all, _ -> all + stereoStreamTable(subtitles) }
        val extension = u32(8L + 24 + other.size + block.size) + u32(36) + byteArrayOf(0, 0, 0, 2) +
            u16(2) + u16(1) + u32(36) + u32(other.size.toLong()) + u16(2) + u16(2) + u32(36L + other.size) + u32(block.size.toLong()) + other + block
        val header = "MPLS0200".toByteArray() + u32(listAt.toLong()) + u32(0) + u32(if (dependents.isEmpty()) 0 else extensionAt.toLong()) + ByteArray(20)
        return header + app + list + if (dependents.isEmpty()) ByteArray(0) else extension
    }

    /** A PGS stream: [flags] as in STN_table_SS: 4 = left / right streams follow, 2 / 1 = one for the top / bottom. */
    class Subtitle(val pid: Int, val sequence: Int, val flags: Int = 0)

    private fun stream(pid: Int, codec: Int) = byteArrayOf(9, 1) + u16(pid) + ByteArray(6) + byteArrayOf(5, codec.toByte(), 0, 0, 0, 0)

    private fun streamTable(subtitles: List<Subtitle>): ByteArray {
        val streams = stream(0x1011, 0x1B) + stream(0x1100, 0x81) + stream(0x1101, 0x81) + subtitles.fold(ByteArray(0)) { all, s -> all + stream(s.pid, 0x90) }
        val fields = byteArrayOf(0, 0, 1, 2, subtitles.size.toByte()) + ByteArray(9) + streams
        return u16(fields.size) + fields
    }

    private fun stereoStreamTable(subtitles: List<Subtitle>): ByteArray {
        val entry = byteArrayOf(9, 2) + ByteArray(8)
        val streams = subtitles.fold(ByteArray(0)) { all, s ->
            all + byteArrayOf(s.sequence.toByte(), s.flags.toByte()) + (if (s.flags and 4 != 0) entry + entry + byteArrayOf(0, 7) else ByteArray(0)) +
                (if (s.flags and 2 != 0) entry + byteArrayOf(0, 8) else ByteArray(0)) + (if (s.flags and 1 != 0) entry + byteArrayOf(0, 9) else ByteArray(0))
        }
        val fields = byteArrayOf(0, 0) + stream(0x1012, 0x20) + byteArrayOf(0, 32) + streams
        return u16(fields.size) + fields
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Long) = ByteArray(4) { (v shr (24 - 8 * it)).toByte() }
}

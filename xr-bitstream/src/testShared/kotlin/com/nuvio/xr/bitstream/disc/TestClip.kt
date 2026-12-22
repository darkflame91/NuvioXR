package com.nuvio.xr.bitstream.disc

import java.io.ByteArrayOutputStream

/** Builds Blu-ray clips and playlists for tests. */
object TestClip {
    class Unit(val pts: Long, val data: ByteArray)

    /** A clip with one video stream: PAT and PMT every hundred packets, one PES packet per unit. */
    fun m2ts(pid: Int, streamType: Int, units: List<Unit>, pmtTypes: List<Pair<Int, Int>> = listOf(streamType to pid)): ByteArray {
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
        fun section(id: Int, table: ByteArray) = packet(id, true, (byteArrayOf(0) + table).let { it + ByteArray(184 - it.size) { -1 } }, 0)
        fun tables() {
            section(0, byteArrayOf(0, 0xB0.toByte(), 13, 0, 1, 0xC1.toByte(), 0, 0, 0, 1, 0xE1.toByte(), 0, 0, 0, 0, 0))
            val streams = pmtTypes.fold(ByteArray(0)) { all, (type, streamPid) -> all + byteArrayOf(type.toByte(), (0xE0 or (streamPid shr 8)).toByte(), streamPid.toByte(), 0xF0.toByte(), 0) }
            section(0x100, byteArrayOf(2, 0xB0.toByte(), (13 + streams.size).toByte(), 0, 1, 0xC1.toByte(), 0, 0, 0xF0.toByte(), 1, 0xF0.toByte(), 0) + streams + ByteArray(4))
        }
        tables()
        for (unit in units) {
            val p = unit.pts
            val time = byteArrayOf((0x21 or ((p shr 29).toInt() and 14)).toByte(), (p shr 22).toByte(), ((p shr 14).toInt() or 1).toByte(), (p shr 7).toByte(), ((p shl 1).toInt() or 1).toByte())
            val pes = byteArrayOf(0, 0, 1, 0xE0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5) + time + unit.data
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
    fun mpls(items: List<Pair<String, Long>>, dependents: Map<Int, String> = emptyMap(), baseIsRight: Boolean = false): ByteArray {
        val playItems = items.fold(ByteArray(0)) { all, (clip, ticks) -> all + u16(20) + "${clip}M2TS".toByteArray() + byteArrayOf(0, 1, 0) + u32(0) + u32(ticks) }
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
        val other = ByteArray(8)
        val extension = u32(8L + 24 + other.size + block.size) + u32(36) + byteArrayOf(0, 0, 0, 2) +
            u16(2) + u16(1) + u32(36) + u32(8) + u16(2) + u16(2) + u32(44) + u32(block.size.toLong()) + other + block
        val header = "MPLS0200".toByteArray() + u32(listAt.toLong()) + u32(0) + u32(if (dependents.isEmpty()) 0 else extensionAt.toLong()) + ByteArray(20)
        return header + app + list + if (dependents.isEmpty()) ByteArray(0) else extension
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Long) = ByteArray(4) { (v shr (24 - 8 * it)).toByte() }
}

package com.nuvio.xr.bitstream.cli

import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Minimal MPEG-2 transport stream reader for the CLI harness (ISO/IEC 13818-1: 188-byte packets, or 192-byte Blu-ray /
 * AVCHD M2TS packets with a 4-byte timestamp prefix): PAT / PMT, and the PES packets of the H.264 base video stream
 * (stream_type 0x1B) and of the MVC dependent view stream (stream_type 0x20, Blu-ray PID 0x1012). Not for the app
 * (P4.3 uses the existing Blu-ray readers).
 */
internal object MpegTs {
    class Pes(val pts: Long?, val dts: Long?, val payload: ByteArray) {
        val time: Long? get() = dts ?: pts
    }

    class Streams(val base: List<Pes>, val dependent: List<Pes>?, val basePid: Int, val dependentPid: Int?)

    fun read(file: File): Streams {
        val data = file.readBytes()
        val size = when {
            sync(data, 0, 188) -> 188
            sync(data, 4, 192) -> 192
            else -> throw java.io.IOException("not an MPEG-2 transport stream: $file")
        }
        val off = if (size == 192) 4 else 0
        var pmtPid = -1
        var basePid = -1
        var depPid = -1
        val pes = HashMap<Int, ArrayList<Pes>>()
        val cur = HashMap<Int, ByteArrayOutputStream>()
        fun flush(pid: Int) {
            val b = cur.remove(pid)?.toByteArray() ?: return
            parsePes(b)?.let { pes.getOrPut(pid) { ArrayList() } += it }
        }
        var p = 0
        while (p + size <= data.size) {
            val q = p + off
            p += size
            if (data[q].toInt() != 0x47) continue
            val pid = ((data[q + 1].toInt() and 0x1F) shl 8) or (data[q + 2].toInt() and 0xFF)
            val pusi = data[q + 1].toInt() and 0x40 != 0
            val afc = (data[q + 3].toInt() ushr 4) and 3
            var s = q + 4
            if (afc and 2 != 0) s += 1 + (data[s].toInt() and 0xFF)
            if (afc and 1 == 0 || s >= q + 188) continue
            val e = q + 188
            when {
                pid == 0 && pusi && pmtPid < 0 -> {
                    val t = s + 1 + (data[s].toInt() and 0xFF) // pointer_field
                    val len = ((data[t + 1].toInt() and 0x0F) shl 8) or (data[t + 2].toInt() and 0xFF)
                    var i = t + 8
                    while (i + 4 <= t + 3 + len - 4) {
                        val prog = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
                        if (prog != 0) { pmtPid = ((data[i + 2].toInt() and 0x1F) shl 8) or (data[i + 3].toInt() and 0xFF); break }
                        i += 4
                    }
                }
                pid == pmtPid && pusi && basePid < 0 -> {
                    val t = s + 1 + (data[s].toInt() and 0xFF)
                    val len = ((data[t + 1].toInt() and 0x0F) shl 8) or (data[t + 2].toInt() and 0xFF)
                    val end = t + 3 + len - 4
                    var i = t + 12 + (((data[t + 10].toInt() and 0x0F) shl 8) or (data[t + 11].toInt() and 0xFF))
                    while (i + 5 <= end) {
                        val type = data[i].toInt() and 0xFF
                        val esPid = ((data[i + 1].toInt() and 0x1F) shl 8) or (data[i + 2].toInt() and 0xFF)
                        if (type == 0x1B && basePid < 0) basePid = esPid
                        if (type == 0x20 && depPid < 0) depPid = esPid
                        i += 5 + (((data[i + 3].toInt() and 0x0F) shl 8) or (data[i + 4].toInt() and 0xFF))
                    }
                }
                pid != 0 && pid != pmtPid -> {
                    if (pusi) flush(pid)
                    if (pusi || cur.containsKey(pid)) cur.getOrPut(pid) { ByteArrayOutputStream() }.write(data, s, e - s)
                }
            }
        }
        for (pid in cur.keys.toList()) flush(pid)
        if (basePid < 0) throw java.io.IOException("no H.264 video stream (stream_type 0x1B) in $file")
        return Streams(pes[basePid] ?: emptyList(), if (depPid >= 0) pes[depPid] ?: emptyList() else null, basePid, depPid.takeIf { it >= 0 })
    }

    private fun sync(d: ByteArray, o: Int, size: Int) = d.size >= o + 2 * size + 1 && d[o].toInt() == 0x47 && d[o + size].toInt() == 0x47 && d[o + 2 * size].toInt() == 0x47

    private fun timestamp(b: ByteArray, i: Int): Long =
        (((b[i].toLong() ushr 1) and 7) shl 30) or ((b[i + 1].toLong() and 0xFF) shl 22) or (((b[i + 2].toLong() and 0xFF) ushr 1) shl 15) or
            ((b[i + 3].toLong() and 0xFF) shl 7) or ((b[i + 4].toLong() and 0xFF) ushr 1)

    private fun parsePes(b: ByteArray): Pes? {
        if (b.size < 9 || b[0].toInt() != 0 || b[1].toInt() != 0 || b[2].toInt() != 1) return null
        val flags = (b[7].toInt() ushr 6) and 3
        val hdr = 9 + (b[8].toInt() and 0xFF)
        if (hdr > b.size) return null
        val pts = if (flags and 2 != 0) timestamp(b, 9) else null
        val dts = if (flags == 3) timestamp(b, 14) else null
        return Pes(pts, dts, b.copyOfRange(hdr, b.size))
    }
}

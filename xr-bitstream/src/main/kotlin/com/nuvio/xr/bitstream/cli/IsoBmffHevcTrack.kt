package com.nuvio.xr.bitstream.cli

import java.io.File
import java.nio.ByteBuffer

/**
 * Minimal ISO BMFF (MP4 / MOV) reader for the CLI harness and the tests: the first hvc1 / hev1 track's hvcC, lhvC,
 * samples in decode order and average frame rate. Whole file in memory; no fragments, no edit lists.
 */
class IsoBmffHevcTrack(val hvcC: ByteArray, val lhvC: ByteArray?, val samples: List<ByteArray>, val frameRate: Double?) {
    companion object {
        fun read(file: File): IsoBmffHevcTrack {
            val data = file.readBytes()
            val moov = boxes(data, 0, data.size).firstOrNull { it.type == "moov" } ?: error("no moov box in $file")
            for (trak in boxes(data, moov.payload, moov.end).filter { it.type == "trak" }) {
                val stbl = find(data, trak, listOf("mdia", "minf", "stbl")) ?: continue
                val children = boxes(data, stbl.payload, stbl.end)
                val stsd = children.firstOrNull { it.type == "stsd" } ?: continue
                val entry = boxes(data, stsd.payload + 8, stsd.end).firstOrNull() ?: continue
                if (entry.type != "hvc1" && entry.type != "hev1") continue
                // VisualSampleEntry: 8 bytes SampleEntry + 70 bytes of visual fields before the child boxes.
                val sub = boxes(data, entry.payload + 78, entry.end)
                val hvcC = sub.first { it.type == "hvcC" }.let { data.copyOfRange(it.payload, it.end) }
                val lhvC = sub.firstOrNull { it.type == "lhvC" }?.let { data.copyOfRange(it.payload, it.end) }
                val bb = { t: String -> children.firstOrNull { it.type == t }?.let { ByteBuffer.wrap(data, it.payload, it.end - it.payload) } }
                val stsz = bb("stsz")!!.also { it.getInt() }
                val fixed = stsz.getInt()
                val count = stsz.getInt()
                val sizes = IntArray(count) { if (fixed != 0) fixed else stsz.getInt() }
                val stsc = bb("stsc")!!.also { it.getInt() }
                val stscEntries = List(stsc.getInt()) { Triple(stsc.getInt(), stsc.getInt(), stsc.getInt()) }
                val chunkOffsets: LongArray = bb("stco")?.let { b -> b.getInt(); LongArray(b.getInt()) { b.getInt().toLong() and 0xFFFFFFFFL } }
                    ?: bb("co64")!!.let { b -> b.getInt(); LongArray(b.getInt()) { b.getLong() } }
                val samples = ArrayList<ByteArray>()
                var s = 0
                for (chunk in chunkOffsets.indices) {
                    val perChunk = stscEntries.last { it.first <= chunk + 1 }.second
                    var off = chunkOffsets[chunk].toInt()
                    repeat(perChunk) {
                        if (s < count) {
                            samples += data.copyOfRange(off, off + sizes[s])
                            off += sizes[s]
                            s++
                        }
                    }
                }
                return IsoBmffHevcTrack(hvcC, lhvC, samples, frameRate(data, trak, bb("stts")))
            }
            error("no hvc1/hev1 track in $file")
        }

        /** Samples per second from mdhd timescale and the stts durations. */
        private fun frameRate(data: ByteArray, trak: Box, stts: ByteBuffer?): Double? {
            val mdhd = find(data, trak, listOf("mdia", "mdhd")) ?: return null
            val b = ByteBuffer.wrap(data, mdhd.payload, mdhd.end - mdhd.payload)
            val version = b.get().toInt()
            b.position(b.position() + 3 + if (version == 1) 16 else 8)
            val timescale = b.getInt().toLong() and 0xFFFFFFFFL
            stts ?: return null
            stts.getInt()
            var samples = 0L
            var duration = 0L
            repeat(stts.getInt()) {
                val n = stts.getInt().toLong() and 0xFFFFFFFFL
                val d = stts.getInt().toLong() and 0xFFFFFFFFL
                samples += n
                duration += n * d
            }
            return if (duration > 0 && timescale > 0) samples * timescale.toDouble() / duration else null
        }

        private class Box(val type: String, val payload: Int, val end: Int)

        private fun boxes(d: ByteArray, from: Int, to: Int): List<Box> {
            val out = ArrayList<Box>()
            var p = from
            while (p + 8 <= to) {
                val b = ByteBuffer.wrap(d, p, to - p)
                var size = b.getInt().toLong() and 0xFFFFFFFFL
                val type = String(d, p + 4, 4, Charsets.ISO_8859_1)
                var header = 8
                if (size == 1L) { size = b.getLong(); header = 16 }
                if (size == 0L) size = (to - p).toLong()
                if (size < header || p + size > to) break
                out += Box(type, p + header, (p + size).toInt())
                p += size.toInt()
            }
            return out
        }

        private fun find(d: ByteArray, from: Box, path: List<String>): Box? {
            var cur = from
            for (t in path) cur = boxes(d, cur.payload, cur.end).firstOrNull { it.type == t } ?: return null
            return cur
        }
    }
}

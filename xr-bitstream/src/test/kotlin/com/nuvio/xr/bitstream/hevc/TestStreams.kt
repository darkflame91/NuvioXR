package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.NalFraming
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer

/** Minimal ISO BMFF reader for the tests: the first hvc1/hev1 track's hvcC, lhvC and samples (decode order). */
class Mp4HevcTrack(val hvcC: ByteArray, val lhvC: ByteArray?, val samples: List<ByteArray>) {
    companion object {
        fun read(file: File): Mp4HevcTrack {
            val data = file.readBytes()
            val moov = boxes(data, 0, data.size).first { it.type == "moov" }
            for (trak in boxes(data, moov.payload, moov.end).filter { it.type == "trak" }) {
                val stbl = find(data, trak, listOf("mdia", "minf", "stbl")) ?: continue
                val children = boxes(data, stbl.payload, stbl.end)
                val stsd = children.first { it.type == "stsd" }
                val entry = boxes(data, stsd.payload + 8, stsd.end).first()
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
                return Mp4HevcTrack(hvcC, lhvC, samples)
            }
            error("no hvc1/hev1 track in $file")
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

/**
 * A test stream as parameter-set NAL units (from hvcC / lhvC, or in-band) plus access units of NAL units, in decode
 * order. The fixtures in src/test/resources/hevc are small excerpts of the test media: the config records and the
 * first samples with every VCL NAL unit cut after its slice header (see [FixtureGenerator]).
 */
class TestStream(val name: String, val configNals: List<ByteArray>, val accessUnits: List<List<ByteArray>>, val hvcC: ByteArray?, val lhvC: ByteArray?) {
    val allNals: List<ByteArray> get() = configNals + accessUnits.flatten()

    companion object {
        fun fromMp4(name: String, file: File, maxSamples: Int = Int.MAX_VALUE): TestStream {
            val t = Mp4HevcTrack.read(file)
            val rec = HevcConfigRecord.parse(t.hvcC, false).getOrThrow()
            val lrec = t.lhvC?.let { HevcConfigRecord.parse(it, true).getOrThrow() }
            val aus = t.samples.take(maxSamples).map { NalFraming.splitLengthPrefixed(it, rec.nalLengthSize) }
            return TestStream(name, rec.nalUnits + (lrec?.nalUnits ?: emptyList()), aus, t.hvcC, t.lhvC)
        }

        /** Annex B: all NAL units as one list (the tests walk NAL units in decode order; AU boundaries are not needed). */
        fun fromAnnexB(name: String, bytes: ByteArray): TestStream {
            val nals = NalFraming.splitAnnexB(bytes)
            return TestStream(name, emptyList(), listOf(nals), null, null)
        }

        /** Fixture format: "XRBS" magic, then records of (u8 kind: 0 hvcC, 1 lhvC, 2 sample, 3 annexB), u32 length, bytes. */
        fun fromFixture(name: String, bytes: ByteArray): TestStream {
            val inp = DataInputStream(bytes.inputStream())
            check(String(ByteArray(4).also { inp.readFully(it) }, Charsets.US_ASCII) == "XRBS")
            var hvcC: ByteArray? = null; var lhvC: ByteArray? = null; var annexB: ByteArray? = null
            val samples = ArrayList<ByteArray>()
            while (inp.available() > 0) {
                val kind = inp.readUnsignedByte()
                val b = ByteArray(inp.readInt()).also { inp.readFully(it) }
                when (kind) { 0 -> hvcC = b; 1 -> lhvC = b; 2 -> samples += b; 3 -> annexB = b }
            }
            annexB?.let { return fromAnnexB(name, it) }
            val rec = HevcConfigRecord.parse(hvcC!!, false).getOrThrow()
            val lrec = lhvC?.let { HevcConfigRecord.parse(it, true).getOrThrow() }
            return TestStream(name, rec.nalUnits + (lrec?.nalUnits ?: emptyList()),
                samples.map { NalFraming.splitLengthPrefixed(it, rec.nalLengthSize) }, hvcC, lhvC)
        }

        fun writeFixture(hvcC: ByteArray?, lhvC: ByteArray?, samples: List<ByteArray>, annexB: ByteArray?): ByteArray {
            val out = ByteArrayOutputStream()
            out.write("XRBS".toByteArray(Charsets.US_ASCII))
            fun rec(kind: Int, b: ByteArray) {
                out.write(kind)
                out.write(ByteBuffer.allocate(4).putInt(b.size).array())
                out.write(b)
            }
            hvcC?.let { rec(0, it) }
            lhvC?.let { rec(1, it) }
            samples.forEach { rec(2, it) }
            annexB?.let { rec(3, it) }
            return out.toByteArray()
        }
    }
}

/** The three MV-HEVC test streams (notes:TESTING-media §5, rows 3d_mvhevc_*). */
object MvHevcMedia {
    val root: File? = System.getProperty("xr.testMedia")?.let(::File)?.takeIf { it.isDirectory }

    data class Item(val id: String, val path: String, val fixture: String)

    val items = listOf(
        Item("3d_mvhevc_1080p", "3d/mvhevc_1080p_labelled.mov", "mvhevc_1080p.xrbs"),
        Item("3d_mvhevc_fate", "ext/fate_hevc_multiview.mov", "fate_multiview.xrbs"),
        Item("3d_mvhevc_fate_annexb", "ext/fate_hevc_frame-packing-multiview.hevc", "fate_framepacking.xrbs"),
    )

    fun fullStream(item: Item): TestStream? {
        val f = root?.resolve(item.path)?.takeIf { it.isFile } ?: return null
        return if (item.path.endsWith(".hevc")) TestStream.fromAnnexB(item.id, f.readBytes()) else TestStream.fromMp4(item.id, f)
    }

    fun fixtureStream(item: Item): TestStream {
        val res = MvHevcMedia::class.java.getResourceAsStream("/hevc/${item.fixture}") ?: error("missing fixture ${item.fixture}")
        return TestStream.fromFixture(item.id, res.readBytes())
    }
}

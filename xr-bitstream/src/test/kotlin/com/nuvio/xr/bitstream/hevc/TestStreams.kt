package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.cli.IsoBmffHevcTrack
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * A test stream as parameter-set NAL units (from hvcC / lhvC, or in-band) plus access units of NAL units, in decode
 * order. The fixtures in src/test/resources/hevc are small excerpts of the test media: the config records and the
 * first samples with every VCL NAL unit cut after its slice header (see [FixtureGenerator]).
 */
class TestStream(val name: String, val configNals: List<ByteArray>, val accessUnits: List<List<ByteArray>>, val hvcC: ByteArray?, val lhvC: ByteArray?) {
    val allNals: List<ByteArray> get() = configNals + accessUnits.flatten()

    companion object {
        fun fromMp4(name: String, file: File, maxSamples: Int = Int.MAX_VALUE): TestStream {
            val t = IsoBmffHevcTrack.read(file)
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

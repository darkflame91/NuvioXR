package com.nuvio.tv.xr.mvstereo

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * HF23: an MP4 of any size without its bytes: sample tables that `Mp4Extractor` reads like a real file's, sample data
 * made up from the position. Track 0 is the video (AVC, one NAL unit per sample), the others are audio or text.
 */
internal class VirtualMp4(tracks: List<Track>, order: (List<Track>) -> List<Chunk>) {
    class Track(val kind: Kind, val sizes: IntArray, val timesMs: IntArray, val durationMs: Int) {
        val offsets = LongArray(sizes.size)
    }

    enum class Kind { VIDEO, AUDIO, TEXT }

    /** Samples [from] until [to] of a track, next to each other in the file. */
    class Chunk(val track: Int, val from: Int, val to: Int)

    val tracks: List<Track> = tracks
    val header: ByteArray
    val length: Long
    /** Start of every video sample, ascending: it starts with a NAL length and an IDR slice header. */
    private val videoStarts: LongArray
    private val videoSizes: IntArray

    init {
        val chunks = order(tracks)
        val head = box("ftyp") { writeBytes("isom"); writeInt(0); writeBytes("isom") }
        val base = head.size + moov().size + 16L
        var at = base
        for (c in chunks) for (i in c.from until c.to) {
            tracks[c.track].offsets[i] = at
            at += tracks[c.track].sizes[i]
        }
        length = at
        header = head + moov() + ByteArrayOutputStream().also { DataOutputStream(it).apply { writeInt(1); writeBytes("mdat"); writeLong(16 + length - base) } }.toByteArray()
        check(header.size.toLong() == base)
        val v = tracks[0]
        val sorted = v.sizes.indices.sortedBy { v.offsets[it] }
        videoStarts = LongArray(sorted.size) { v.offsets[sorted[it]] }
        videoSizes = IntArray(sorted.size) { v.sizes[sorted[it]] }
    }

    fun byteAt(p: Long): Byte = ByteArray(1).also { read(p, it, 0, 1) }[0]

    fun read(position: Long, buffer: ByteArray, offset: Int, n: Int) {
        var p = position
        for (i in offset until offset + n) {
            buffer[i] = (p xor (p ushr 11) xor (p ushr 23) or 0x40).toByte()  // no zeros: no start codes
            p++
        }
        val end = position + n
        for (q in position until minOf(end, header.size.toLong())) buffer[offset + (q - position).toInt()] = header[q.toInt()]
        var v = videoStarts.binarySearch(position - 4).let { if (it < 0) -it - 1 else it }
        while (v < videoStarts.size && videoStarts[v] < end) {
            for (k in 0 until 5) {
                val q = videoStarts[v] + k
                if (q in position until end) buffer[offset + (q - position).toInt()] = if (k == 4) 0x65 else ((videoSizes[v] - 4) ushr (24 - 8 * k)).toByte()
            }
            v++
        }
    }

    private fun moov() = box("moov") {
        write(box("mvhd") { writeInt(0); writeInt(0); writeInt(0); writeInt(1000); writeInt(tracks[0].durationMs); write(ByteArray(80)) })
        tracks.forEachIndexed { i, t -> write(trak(i + 1, t)) }
    }

    private fun trak(id: Int, t: Track) = box("trak") {
        write(box("tkhd") { writeInt(1); writeInt(0); writeInt(0); writeInt(id); writeInt(0); writeInt(t.durationMs); write(ByteArray(60)) })
        write(box("mdia") {
            write(box("mdhd") { writeInt(0); writeInt(0); writeInt(0); writeInt(1000); writeInt(t.durationMs); writeInt(0x55c40000) })
            write(box("hdlr") { writeInt(0); writeInt(0); writeBytes(when (t.kind) { Kind.VIDEO -> "vide"; Kind.AUDIO -> "soun"; Kind.TEXT -> "sbtl" }); write(ByteArray(13)) })
            write(box("minf") { write(box("stbl") { tables(t) }) })
        })
    }

    private fun DataOutputStream.tables(t: Track) {
        write(box("stsd") { writeInt(0); writeInt(1); write(entry(t.kind)) })
        write(box("stts") {
            writeInt(0); writeInt(t.sizes.size)
            for (i in t.sizes.indices) { writeInt(1); writeInt((t.timesMs.getOrNull(i + 1) ?: t.durationMs) - t.timesMs[i]) }
        })
        if (t.kind == Kind.VIDEO) write(box("stss") { writeInt(0); val keys = t.sizes.indices step 24; writeInt(keys.count()); keys.forEach { writeInt(it + 1) } })
        write(box("stsc") { writeInt(0); writeInt(1); writeInt(1); writeInt(1); writeInt(1) })
        write(box("stsz") { writeInt(0); writeInt(0); writeInt(t.sizes.size); t.sizes.forEach { writeInt(it) } })
        write(box("co64") { writeInt(0); writeInt(t.offsets.size); t.offsets.forEach { writeLong(it) } })
    }

    private fun entry(kind: Kind) = when (kind) {
        Kind.VIDEO -> box("avc1") {
            write(ByteArray(6)); writeShort(1); write(ByteArray(16)); writeShort(1920); writeShort(1080); write(ByteArray(50))
            write(box("avcC") { write(byteArrayOf(1, 100, 0, 40, -1, -32, 0)) })
        }
        Kind.AUDIO -> box(".mp3") { write(ByteArray(6)); writeShort(1); write(ByteArray(8)); writeShort(2); writeShort(16); writeInt(0); writeInt(48000 shl 16) }
        Kind.TEXT -> box("tx3g") { write(ByteArray(6)); writeShort(1); write(ByteArray(30)) }
    }

    private fun box(type: String, body: DataOutputStream.() -> Unit): ByteArray {
        val inner = ByteArrayOutputStream().also { DataOutputStream(it).body() }.toByteArray()
        return ByteArrayOutputStream().also { DataOutputStream(it).apply { writeInt(8 + inner.size); writeBytes(type); write(inner) } }.toByteArray()
    }

    companion object {
        /** A constant rate; [everyMs] per sample; key frames (video) are four times as large. */
        fun track(kind: Kind, durationMs: Int, everyMs: Int, kbps: Int, seed: Int = 1): Track {
            val n = durationMs / everyMs
            val mean = kbps.toLong() * everyMs / 8
            val sizes = IntArray(n) { i ->
                when (kind) {
                    Kind.VIDEO -> (if (i % 24 == 0) mean * 4 else mean * 20 / 23).toInt()
                    // A line, then an empty sample until the next one, like tx3g.
                    Kind.TEXT -> if ((i + seed) % 2 == 0) 90 else 2
                    Kind.AUDIO -> mean.toInt()
                }
            }
            return Track(kind, sizes, IntArray(n) { it * everyMs }, durationMs)
        }

        /** Chunks of [chunkMs], sorted by [place] (track, start of the chunk in ms). */
        fun order(tracks: List<Track>, chunkMs: Int, place: (Int, Int) -> Double): List<Chunk> = tracks.flatMapIndexed { t, track ->
            val out = ArrayList<Pair<Double, Chunk>>()
            var from = 0
            while (from < track.sizes.size) {
                val k = track.timesMs[from] / chunkMs
                var to = from
                while (to < track.sizes.size && track.timesMs[to] / chunkMs == k) to++
                out += place(t, k * chunkMs) to Chunk(t, from, to)
                from = to
            }
            out
        }.sortedBy { it.first }.map { it.second }
    }
}

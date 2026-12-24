package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import com.nuvio.tv.xr.mvstereo.VirtualMp4.Kind
import org.junit.After
import org.junit.Before
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HF23: what a film with dozens of tracks far apart costs, with the real `Mp4Extractor` and a made-up file, server and
 * clock: how much is downloaded against what the film needs, and whether the buffer stays full.
 */
class ScatteredMp4Test {
    private companion object {
        const val LOST_BYTES = 2L shl 20
    }

    /** [ratio]: bytes received per byte of samples; buffer in seconds of film, [lowestS] from 20 s after the start on. */
    private class Result(val ratio: Double, val stalls: Int, val startS: Double, val lowestS: Double, val endS: Double, val requests: Int, val stats: LoaderStats) {
        override fun toString() = "ratio=%.2f stalls=%d start=%.1fs lowest=%.1fs end=%.1fs requests=%d reopens=%d ranges=%dMB read=%dMB again=%dMB".format(
            ratio, stalls, startS, lowestS, endS, requests, stats.reopens, stats.rangeBytes shr 20, stats.rangeBytesRead shr 20, stats.rangeBytesAgain shr 20)
    }

    /** One playback: [mbps] shared by all requests, [latencyS] before each answer. Time is computed, not waited for. */
    private inner class Playback(val file: VirtualMp4, val mbps: Double, val latencyS: Double) {
        var clock = 0.0
        var received = 0L
        var requests = 0
        val out = Output(file)
        val extractor = MvStereoExtractor(Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED)) { position, length ->
            requests++
            val n = minOf(length.toLong(), file.length - position).toInt()
            clock += latencyS + n * 8 / (mbps * 1e6)
            received += n
            ByteArray(n).also { file.read(position, it, 0, n) }
        }.also { it.init(out) }
        val stats by lazy { LoaderStats.current!! }  // of this playback: made when its tracks are found

        fun input(from: Long): DefaultExtractorInput {
            clock += latencyS
            var at = from
            return DefaultExtractorInput(DataReader { buffer, offset, length ->
                if (at >= file.length) return@DataReader -1
                val n = minOf(length.toLong(), file.length - at, 64 * 1024L).toInt()
                file.read(at, buffer, offset, n)
                at += n
                clock += n * 8 / (mbps * 1e6)
                received += n
                n
            }, from, file.length)
        }

        private val holder = PositionHolder()
        private var main: DefaultExtractorInput? = null

        /** What the player does on a seek, also for a track that was switched on and has no samples yet. */
        fun seek(toS: Double) {
            val at = out.map!!.getSeekPoints((toS * 1e6).toLong()).first
            extractor.seek(at.position, at.timeUs)
            out.onSeek(at.timeUs)
            main = input(at.position)
        }

        /** Loads and plays until [untilS] of the film is loaded. */
        fun run(untilS: Double): Result {
            val from = out.loadedS()
            val received0 = received
            val samples0 = out.sampleBytes
            val begun = clock
            var playing = -1.0  // when film time [from] was shown, moved on by every stop
            var stalls = 0
            var started = 0.0
            var lowest = Double.NaN
            var ahead = 0.0
            while (out.loadedS() < untilS) {
                val input = main ?: input(0).also { main = it }
                when (extractor.read(input, holder)) {
                    Extractor.RESULT_SEEK -> {
                        // What the old connection had received already is lost.
                        received += LOST_BYTES
                        clock += LOST_BYTES * 8 / (mbps * 1e6)
                        main = input(holder.position)
                    }
                    Extractor.RESULT_END_OF_INPUT -> break
                }
                val loaded = out.loadedS() - from
                if (playing < 0) {
                    if (loaded < 5) continue
                    playing = clock
                    started = clock - begun
                }
                ahead = loaded - (clock - playing)
                if (ahead <= 0) {
                    stalls++
                    playing += 2 - ahead
                }
                if (clock - playing > 20) lowest = if (lowest < ahead) lowest else ahead
                if (ahead > 50) clock += 2  // the load control's pause
            }
            val header = if (samples0 == 0L) file.header.size else 0
            return Result((received - received0 - header).toDouble() / (out.sampleBytes - samples0), stalls, started, lowest, ahead, requests, stats)
        }
    }

    /** Checks that every track gets all its samples in order, with the file's bytes: a track can be switched on at any time. */
    private class Output(val file: VirtualMp4) : ExtractorOutput {
        val tracks = HashMap<Int, Track>()
        var sampleBytes = 0L
        override fun track(id: Int, type: Int) = tracks.getOrPut(id) { Track(tracks.size) }
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) { map = seekMap }
        var map: SeekMap? = null

        /** Of the video and the first audio track. */
        fun loadedS() = (0 until minOf(2, tracks.size)).minOfOrNull { i -> tracks.values.first { it.index == i }.lastUs / 1e6 } ?: 0.0
        fun onSeek(toUs: Long) = tracks.values.forEach { it.onSeek(toUs) }

        inner class Track(val index: Int) : TrackOutput {
            var lastUs = 0L
            private var next = 0
            private var bytes = java.io.ByteArrayOutputStream()
            fun onSeek(toUs: Long) {
                lastUs = toUs
                next = -1
                bytes.reset()
            }
            override fun format(format: Format) = Unit
            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, part: Int): Int {
                val b = ByteArray(length)
                val n = input.read(b, 0, length)
                if (n > 0) add(b, n)
                return n
            }
            override fun sampleData(data: ParsableByteArray, length: Int, part: Int) {
                val b = ByteArray(length)
                data.readBytes(b, 0, length)
                add(b, length)
            }
            private fun add(b: ByteArray, n: Int) {
                bytes.write(b, 0, n)
                sampleBytes += n
            }
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                val t = file.tracks[index]
                val i = t.timesMs.binarySearch((timeUs / 1000).toInt())
                assertTrue(i >= 0, "track $index time $timeUs")
                if (next >= 0) assertEquals(next, i, "track $index") else assertTrue(timeUs >= lastUs - 5_000_000, "track $index seek")
                next = i + 1
                val got = bytes.toByteArray()
                bytes = java.io.ByteArrayOutputStream()
                assertEquals(t.sizes[i], got.size, "track $index sample $i")
                // The NAL length became a start code; the rest is the file's.
                if (size > 2) for (k in (if (index == 0) 4 else 0) until got.size step 97) {  // the extractor makes up empty text samples
                    if (got[k] != file.byteAt(t.offsets[i] + k)) throw AssertionError("track $index sample $i byte $k")
                }
                lastUs = timeUs
            }
        }
    }

    /** A 4K film with many languages: video 17 Mbit/s, audio 640 + n x 128 kbit/s, subtitles. */
    private fun film(seconds: Int, audio: Int = 28, text: Int = 24, order: (List<VirtualMp4.Track>) -> List<VirtualMp4.Chunk>): VirtualMp4 {
        val ms = seconds * 1000
        val tracks = listOf(VirtualMp4.track(Kind.VIDEO, ms, 42, 17_000)) +
            List(audio) { VirtualMp4.track(Kind.AUDIO, ms, 32, if (it == 0) 640 else 128) } +
            List(text) { VirtualMp4.track(Kind.TEXT, ms, 2000 + 137 * (it % 11), 0, it) }
        return VirtualMp4(tracks, order)
    }

    private fun mbps(f: VirtualMp4) = f.length * 8.0 / 1e6 / (f.tracks[0].durationMs / 1000.0)

    @Before fun in3d() { NativeFrameSequential.active = true }
    @After fun out() { NativeFrameSequential.active = false }

    /** Video in its place, the chunks of the other tracks [byMs] later in the file. */
    private fun shifted(chunkMs: Int, byMs: Int) = { t: List<VirtualMp4.Track> ->
        VirtualMp4.order(t, chunkMs) { track, at -> if (track == 0) at.toDouble() else at + byMs + track / 100.0 }
    }

    /** Every track in one piece. */
    private val apart = { t: List<VirtualMp4.Track> -> VirtualMp4.order(t, 1 shl 30) { track, _ -> track.toDouble() } }

    /** At 1.5 times the file's rate: not much more than the film is downloaded, and the buffer fills up and stays so. */
    private fun check(name: String, file: VirtualMp4, latencyS: Double = 0.05, most: Double = 1.3) {
        val r = Playback(file, mbps(file) * 1.5, latencyS).run(170.0)
        println("HF23 $name: $r")
        assertTrue(r.ratio <= most, "$name $r")
        assertEquals(0, r.stalls, "$name $r")
        assertTrue(r.lowestS > 3 && r.endS > r.lowestS + 4, "$name $r")
    }

    @Test fun everyTrackInOnePiece() = check("52 tracks apart", film(180, order = apart))
    /** More tracks than pieces fit in the memory: each piece was thrown away before its track came round again (4.7 times the film). */
    @Test fun moreTracksThanPiecesInMemory() = check("42 audio apart", film(180, 42, 0, apart))
    /** Each short stretch of the other tracks has video around it, which was fetched with it (11.7 times the film). */
    @Test fun otherTracksBetweenTheVideoButLate() = check("20 s late", film(180, order = shifted(1000, 20_000)))
    @Test fun otherTracksALittleLate() = check("42 audio 3 s late", film(180, 42, 0, shifted(1000, 3000)))
    @Test fun otherTracksEarly() = check("20 s early", film(180, order = shifted(1000, -20_000)))
    @Test fun longStretches() = check("10 s blocks", film(180, order = shifted(10_000, 0)))
    /** The worst case: every second or two the main request has to get past bytes that a range fetched already. */
    @Test fun anyPlace() {
        val rnd = Random(5)
        val file = film(180) { t ->
            VirtualMp4.order(t, 2000) { track, at -> if (track == 0) at.toDouble() else at + rnd.nextInt(-10_000, 10_000).toDouble() }
        }
        check("anywhere within 10 s", file, most = 1.45)
    }
    @Test fun slowServer() = check("20 s late, 100 ms", film(180, order = shifted(5000, 20_000)), 0.1)

    @Test
    fun aNormalFileIsReadAsBefore() {
        val file = film(120, order = shifted(500, 0))
        val r = Playback(file, 100.0, 0.05).run(110.0)
        assertEquals(0, r.requests + r.stats.reopens, "$r")
        assertEquals(1.0, r.ratio, 0.01)
    }

    @Test
    fun seeksInBothDirections() {
        for (order in listOf(apart, shifted(1000, 20_000), shifted(10_000, 0))) {
            val file = film(180, order = order)
            val p = Playback(file, mbps(file) * 2, 0.05)
            p.run(20.0)
            for (to in listOf(120.0, 30.0, 10.0, 90.0)) {
                p.seek(to)
                val r = p.run(to + 25)
                println("HF23 seek to $to: $r")
                assertTrue(p.out.loadedS() >= to + 24 && r.stalls <= 1, "$to $r")
                assertTrue(r.ratio < 1.6, "$to $r")  // every track starts again with a piece of its own
            }
        }
    }
}

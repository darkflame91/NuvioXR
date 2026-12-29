package com.nuvio.tv.xr.disc

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Log
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import com.nuvio.xr.bitstream.disc.TestClip
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The Blu-ray streams upstream has no reader for, from a clip's bytes to the samples of its tracks. */
class ClipTracksTest {
    class Track(val id: Int, val type: Int) : TrackOutput {
        val formats = mutableListOf<Format>()
        val samples = mutableListOf<Pair<Long, ByteArray>>()
        private val pending = ByteArrayOutputStream()
        val format get() = formats.single()
        val bytes get() = samples.fold(ByteArrayOutputStream()) { all, sample -> all.apply { write(sample.second) } }.toByteArray()

        override fun format(format: Format) { formats += format }
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
            ByteArray(length).let { data -> input.read(data, 0, length).also { if (it > 0) pending.write(data, 0, it) } }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) =
            pending.write(ByteArray(length).also { data.readBytes(it, 0, length) })
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val all = pending.toByteArray()
            samples += timeUs to all.copyOfRange(all.size - offset - size, all.size - offset)
            pending.reset()
            pending.write(all, all.size - offset, offset)
        }
    }

    companion object {
        /** Android's log is a stub here, and media3's own logger falls over what it answers. */
        private object NoLog : Log.Logger {
            override fun d(tag: String, message: String, throwable: Throwable?) = Unit
            override fun i(tag: String, message: String, throwable: Throwable?) = Unit
            override fun w(tag: String, message: String, throwable: Throwable?) = Unit
            override fun e(tag: String, message: String, throwable: Throwable?) = Unit
        }

        /** The tracks of a clip, read as the player does. */
        fun read(m2ts: ByteArray): List<Track> {
            Log.setLogger(NoLog)
            val ts = ByteArrayOutputStream().apply { for (at in 0..m2ts.size - 192 step 192) write(m2ts, at + 4, 188) }.toByteArray()
            val tracks = mutableListOf<Track>()
            val extractor = TsExtractor(
                TsExtractor.MODE_SINGLE_PMT, 0, SubtitleParser.Factory.UNSUPPORTED, TimestampAdjuster(0),
                ClipStereo(null).payloadReaders(DefaultTsPayloadReaderFactory(0)), TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES
            )
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int) = tracks.firstOrNull { it.id == id } ?: Track(id, type).also { tracks += it }
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            })
            val stream = ByteArrayInputStream(ts)
            val input = DefaultExtractorInput({ buffer, offset, length -> stream.read(buffer, offset, length) }, 0, C.LENGTH_UNSET.toLong())
            while (extractor.read(input, PositionHolder()) != Extractor.RESULT_END_OF_INPUT) Unit
            return tracks
        }

        fun clip(type: Int, packets: List<ByteArray>, ticks: Long = 450, pid: Int = 0x1100) =
            TestClip.m2ts(pid, type, packets.mapIndexed { i, data -> TestClip.Unit(90_000 + i * ticks, data) })

        /** An LPCM packet; [value] gives the sample of a stored channel and frame. */
        fun lpcm(assignment: Int, stored: Int, rate: Int, bits: Int, frames: Int, value: (Int, Int) -> Int): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0, 0, ((assignment shl 4) or rate).toByte(), (bits shl 6).toByte()))
            for (frame in 0 until frames) for (channel in 0 until stored + (stored and 1)) {
                val sample = if (channel < stored) value(channel, frame) else 0
                for (shift in (if (bits == 1) 8 else 16) downTo 0 step 8) out.write(sample shr shift)
            }
            return out.toByteArray()
        }

        private class Bits {
            private val bits = mutableListOf<Int>()
            fun put(value: Int, count: Int) = apply { for (i in count - 1 downTo 0) bits += (value shr i) and 1 }
            fun bytes(size: Int) = ByteArray(size).also { for ((i, bit) in bits.withIndex()) it[i / 8] = (it[i / 8].toInt() or (bit shl (7 - i % 8))).toByte() }
        }

        /** AC-3, 48 kHz, 5.1, 640 kbit/s: 2560 bytes. */
        fun core() = Bits().put(0x0B77, 16).put(0, 16).put(0, 2).put(36, 6).put(8, 5).put(0, 3).put(7, 3).put(0, 4).put(1, 1).bytes(2560)

        /** E-AC-3, 48 kHz, six blocks, 5.1 or, with a channel map, 4.0. */
        fun plus(size: Int, type: Int = 0, substream: Int = 0, map: Int? = null): ByteArray {
            val bits = Bits().put(0x0B77, 16).put(type, 2).put(substream, 3).put(size / 2 - 1, 11).put(0, 2).put(3, 2)
            bits.put(if (map == null) 7 else 6, 3).put(if (map == null) 1 else 0, 1).put(16, 5).put(0, 5).put(0, 1)
            if (map != null) bits.put(1, 1).put(map, 16)
            return bits.bytes(size)
        }

        /** Ls, Rs and the pair Lrs/Rrs. */
        const val REAR = 0x1A00
    }

    /** By channel assignment: channels in the stream, and which of them each channel of Android's layout gets (-1: silence). */
    private val layouts = mapOf(
        1 to (1 to listOf(0)), 3 to (2 to listOf(0, 1)), 4 to (3 to listOf(0, 1, 2)), 5 to (3 to listOf(0, 1, 2, 2)),
        6 to (4 to listOf(0, 1, 2, 3, 3)), 7 to (4 to listOf(0, 1, 2, 3)), 8 to (5 to listOf(0, 1, 2, 3, 4)),
        9 to (6 to listOf(0, 1, 2, 5, 3, 4)), 10 to (7 to listOf(0, 1, 2, -1, 4, 5, 3, 6)), 11 to (8 to listOf(0, 1, 2, 7, 4, 5, 3, 6)),
    )

    @Test
    fun `LPCM in every layout and sample size`() {
        val rates = listOf(1 to 48_000, 4 to 96_000, 5 to 192_000)
        for ((assignment, layout) in layouts) for (bits in 1..3) {
            val (stored, order) = layout
            val (rate, hz) = rates[(assignment + bits) % 3]
            val value = { channel: Int, frame: Int -> (if (channel % 2 == 0) 1 else -1) * ((channel + 1) * 4096 + frame) * (if (bits == 1) 1 else 199) }
            val packets = List(3) { lpcm(assignment, stored, rate, bits, 240) { channel, frame -> value(channel, it * 240 + frame) } }
            val track = read(clip(0x80, packets)).single()
            val name = "assignment $assignment, size $bits"
            assertEquals(listOf(order.size, hz, if (bits == 1) C.ENCODING_PCM_16BIT else C.ENCODING_PCM_24BIT), track.format.run { listOf(channelCount, sampleRate, pcmEncoding) }, name)
            assertEquals(MimeTypes.AUDIO_RAW, track.format.sampleMimeType)
            assertEquals(listOf(0L, 5_000L, 10_000L), track.samples.map { it.first - track.samples[0].first }, name)
            val expected = ByteArrayOutputStream()
            for (frame in 0 until 720) for (channel in order) {
                var sample = if (channel < 0) 0 else value(channel, frame)
                if (order.count { it == channel } == 2) sample = (sample * sqrt(0.5)).roundToInt()
                for (byte in 0 until if (bits == 1) 2 else 3) expected.write(sample shr (8 * byte))
            }
            assertContentEquals(expected.toByteArray(), track.bytes, name)
        }
    }

    @Test
    fun `LPCM packets with an impossible header are left out`() {
        val good = lpcm(3, 2, 1, 1, 240) { _, frame -> frame }
        for (bad in listOf(byteArrayOf(0, 0, 0x21, 0x40), byteArrayOf(0, 0, 0x32, 0x40), byteArrayOf(0, 0, 0x31, 0))) {
            val track = read(clip(0x80, listOf(good, bad + good.drop(4), byteArrayOf(0, 0, 0x31), good))).single()
            assertEquals(listOf(0L, 15_000L), track.samples.map { it.first - track.samples[0].first })
            assertEquals(1, track.formats.size)
        }
    }

    @Test
    fun `Dolby Digital Plus on an AC-3 core plays the core`() {
        val track = read(clip(0x84, List(3) { core() + plus(1000, type = 1, map = REAR) }, ticks = 2880)).single()
        assertEquals(listOf(MimeTypes.AUDIO_AC3, 6, 48_000), track.format.run { listOf(sampleMimeType, channelCount, sampleRate) })
        assertEquals(listOf(0L, 32_000L, 64_000L), track.samples.map { it.first - track.samples[0].first })
        for ((_, data) in track.samples) assertContentEquals(core(), data)
    }

    @Test
    fun `the last AC-3 unit of a clip is not lost when packets say their length`() {
        // As on a disc: the core and its dependent frame in packets of their own, with the same time.
        val units = List(3) { i -> listOf(core(), plus(1000, type = 1, map = REAR)).map { TestClip.Unit(90_000 + i * 2880L, it) } }.flatten()
        val track = read(TestClip.m2ts(0x1100, 0x84, units, sized = true)).single()
        assertEquals(listOf(0L, 32_000L, 64_000L), track.samples.map { it.first - track.samples[0].first })
        for ((_, data) in track.samples) assertContentEquals(core(), data)
    }

    @Test
    fun `Dolby Digital Plus frames that belong together are one sample`() {
        val unit = plus(1200) + plus(800, type = 1, map = REAR)
        val stream = List(4) { unit + plus(300, substream = 1) }.reduce(ByteArray::plus)
        // Packets that end inside frames; the time of one goes to the first unit that starts in it.
        val track = read(clip(0x84, listOf(stream.copyOfRange(0, 3000), stream.copyOfRange(3000, stream.size)), ticks = 5760)).single()
        assertEquals(listOf(MimeTypes.AUDIO_E_AC3, 8, 48_000), track.format.run { listOf(sampleMimeType, channelCount, sampleRate) })
        assertEquals(listOf(0L, 32_000L, 64_000L, 96_000L), track.samples.map { it.first - track.samples[0].first })
        for ((_, data) in track.samples) assertContentEquals(unit, data)
        assertEquals(6, read(clip(0x84, List(2) { plus(1200) }, ticks = 2880)).single().format.channelCount)
    }

    @Test
    fun `VC-1 is a video track, secondary audio none`() {
        val track = read(clip(0xEA, List(2) { byteArrayOf(0, 0, 1, 0x0F, 1, 2, 3) }, pid = 0x1011)).single()
        assertEquals(C.TRACK_TYPE_VIDEO to MimeTypes.VIDEO_VC1, track.type to track.format.sampleMimeType)
        assertEquals(2, track.samples.size)
        val none = ClipStereo(null).payloadReaders(DefaultTsPayloadReaderFactory(0))
        val info = androidx.media3.extractor.ts.TsPayloadReader.EsInfo(0, null, 0, null, ByteArray(0))
        for (type in listOf(0xA1, 0xA2)) assertNull(none.createPayloadReader(type, info))
    }

    /** `XR_LPCM_DIR`: clips by FFmpeg (`<name>.m2ts`) and what FFmpeg decodes from them, in Android's order (`<name>.pcm`). */
    @Test
    fun `LPCM as FFmpeg decodes it`() {
        val clips = System.getenv("XR_LPCM_DIR")?.let(::File)?.listFiles { file -> file.extension == "m2ts" }.orEmpty().sorted()
        assumeTrue(clips.isNotEmpty())
        for (clip in clips) {
            val track = read(clip.readBytes()).single { it.type == C.TRACK_TYPE_AUDIO }
            assertContentEquals(File(clip.path.removeSuffix("m2ts") + "pcm").readBytes(), track.bytes, clip.name)
            println("${clip.name}: ${track.format.channelCount} channels, ${track.format.sampleRate} Hz, encoding ${track.format.pcmEncoding}, ${track.bytes.size} bytes equal")
        }
    }
}

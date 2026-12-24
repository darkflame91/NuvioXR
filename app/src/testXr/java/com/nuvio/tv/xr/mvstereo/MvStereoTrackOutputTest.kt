package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.h264.H264AccessUnits
import com.nuvio.xr.bitstream.h264.MvcRewriter
import com.nuvio.xr.bitstream.hevc.MvHevcRewriter
import org.junit.Assume.assumeTrue
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P4.3 extractor stage (ARCHITECTURE-render-mvstereo.md MV2, MV3, MV7): real Media3 extractors over the local test
 * media (`$XR_TEST_MEDIA_DIR`, default `~/NuvioXR-test-media/media`; skipped when a file is missing).
 */
class MvStereoTrackOutputTest {

    private class Sample(val bytes: ByteArray, val timeUs: Long, val flags: Int)

    private class CapturingTrack : TrackOutput {
        val formats = ArrayList<Format>()
        val samples = ArrayList<Sample>()
        private val pending = java.io.ByteArrayOutputStream()

        override fun format(format: Format) {
            formats += format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val tmp = ByteArray(length)
            val read = input.read(tmp, 0, length)
            if (read == C.RESULT_END_OF_INPUT) return read
            pending.write(tmp, 0, read)
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val tmp = ByteArray(length)
            data.readBytes(tmp, 0, length)
            pending.write(tmp)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val all = pending.toByteArray()
            samples += Sample(all.copyOfRange(all.size - offset - size, all.size - offset), timeUs, flags)
            pending.reset()
            pending.write(all, all.size - offset, offset)
        }
    }

    private class CapturingOutput : ExtractorOutput {
        val tracks = LinkedHashMap<Int, Pair<Int, CapturingTrack>>()
        override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { type to CapturingTrack() }.second
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) = Unit
        fun video(): CapturingTrack = tracks.values.first { it.first == C.TRACK_TYPE_VIDEO }.second
    }

    private class FileReader(private val file: RandomAccessFile) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val n = file.read(buffer, offset, length)
            return if (n < 0) C.RESULT_END_OF_INPUT else n
        }
    }

    /** Runs [extractor] over [file] until the video track has [maxVideoSamples] samples or the input ends. */
    private fun extract(extractor: Extractor, file: File, maxVideoSamples: Int = Int.MAX_VALUE): CapturingOutput {
        val output = CapturingOutput()
        extractor.init(output)
        RandomAccessFile(file, "r").use { raf ->
            var position = 0L
            val holder = PositionHolder()
            while (true) {
                raf.seek(position)
                val input = DefaultExtractorInput(FileReader(raf), position, raf.length())
                var result: Int
                do {
                    result = extractor.read(input, holder)
                    val video = output.tracks.values.firstOrNull { it.first == C.TRACK_TYPE_VIDEO }?.second
                    if (video != null && video.samples.size >= maxVideoSamples) return output
                } while (result == Extractor.RESULT_CONTINUE)
                if (result == Extractor.RESULT_END_OF_INPUT) return output
                position = holder.position
            }
        }
    }

    private fun media(path: String): File {
        val root = System.getenv("XR_TEST_MEDIA_DIR") ?: "${System.getProperty("user.home")}/NuvioXR-test-media/media"
        val file = File(root, path)
        assumeTrue("test media missing: $file", file.isFile)
        return file
    }

    private val parsers = SubtitleParser.Factory.UNSUPPORTED

    @Test
    fun mvHevcMovIsRewrittenExactlyWithEyeTimes() {
        val file = media("ext/fate_hevc_multiview.mov")
        val raw = extract(Mp4Extractor(parsers), file).video()
        val wrapped = extract(MvStereoExtractor(Mp4Extractor(parsers)), file).video()
        assertEquals(MimeTypes.VIDEO_MV_HEVC, raw.formats.last().sampleMimeType)

        // Reference: the same access units through MvHevcRewriter directly.
        val rewriter = MvHevcRewriter(MvHevcRewriter.Options(frameRate = raw.formats.last().frameRate.toDouble()))
        assertTrue(rewriter.acceptParameterSets(MvStereoTrackOutput.initNals(raw.formats.last())) is ParseResult.Ok)
        val expected = raw.samples.flatMap { s ->
            val r = rewriter.rewrite(NalFraming.splitAnnexB(s.bytes))
            assertTrue(r is ParseResult.Ok, "$r")
            r.value.map { NalFraming.joinAnnexB(it) }
        }
        assertEquals(raw.samples.size * 3, expected.size)
        assertEquals(expected.size, wrapped.samples.size)
        expected.indices.forEach { assertContentEquals(expected[it], wrapped.samples[it].bytes, "sample $it") }

        val format = wrapped.formats.single()
        assertEquals(MimeTypes.VIDEO_H265, format.sampleMimeType)
        assertNull(format.codecs)
        val info = assertNotNull(MvStereoInfo.from(format))
        assertEquals(MvCodec.MV_HEVC, info.codec)
        assertEquals(false, info.baseIsLeft, "FATE multiview: the base view is the right eye (SEI 176)")
        assertEquals(raw.formats.last().frameRate * 2f, format.frameRate, 1e-3f)
        assertContentEquals(NalFraming.joinAnnexB(rewriter.outputSets!!.nalUnits), format.initializationData.single())

        // Times: base (right eye) odd and >= t, copy = base, second view (left) even, before the next frame.
        raw.samples.forEachIndexed { i, s ->
            val base = wrapped.samples[3 * i]
            val copy = wrapped.samples[3 * i + 1]
            val second = wrapped.samples[3 * i + 2]
            assertEquals(MvStereoTiming.RIGHT, MvStereoTiming.eyeOf(base.timeUs))
            assertTrue(base.timeUs - s.timeUs in 0..1)
            assertEquals(base.timeUs, copy.timeUs)
            assertEquals(MvStereoTiming.LEFT, MvStereoTiming.eyeOf(second.timeUs))
            assertTrue(second.timeUs - base.timeUs in 16_000..17_000, "${second.timeUs - base.timeUs}")
            val lastSample = C.BUFFER_FLAG_LAST_SAMPLE
            assertEquals(s.flags and lastSample.inv(), base.flags)
            assertEquals(0, copy.flags and (C.BUFFER_FLAG_KEY_FRAME or lastSample))
            assertEquals(s.flags and lastSample, second.flags and lastSample, "LAST_SAMPLE moves to the second view")
            assertEquals(0, second.flags and C.BUFFER_FLAG_KEY_FRAME)
        }
    }

    @Test
    fun labelledMovBaseIsLeft() {
        val file = media("3d/mvhevc_1080p_labelled.mov")
        val wrapped = extract(MvStereoExtractor(Mp4Extractor(parsers)), file, maxVideoSamples = 90).video()
        val info = assertNotNull(MvStereoInfo.from(wrapped.formats.single()))
        assertTrue(info.baseIsLeft)
        assertEquals(MvStereoTiming.LEFT, MvStereoTiming.eyeOf(wrapped.samples[0].timeUs))
        assertEquals(MvStereoTiming.RIGHT, MvStereoTiming.eyeOf(wrapped.samples[2].timeUs))
        assertTrue(wrapped.samples[0].flags and C.BUFFER_FLAG_KEY_FRAME != 0)
    }

    /**
     * BL28: a file that says `eye_views_reversed` in its `stri` box is still parsed, and its base view is the right eye.
     * The test file also names the left eye in SEI 176, which wins, so that message is renamed to get the unsignalled case.
     */
    @Test
    fun reversedStriBoxMakesTheBaseViewTheRightEye() {
        val bytes = media("3d/mvhevc_1080p_labelled.mov").readBytes()
        fun find(pattern: ByteArray) =
            (0..bytes.size - pattern.size).filter { i -> pattern.indices.all { bytes[i + it] == pattern[it] } }
        // Prefix SEI NAL header, payload type 176 (three_dimensional_reference_displays_info).
        val sei = find(byteArrayOf(0x4E, 0x01, 0xB0.toByte()))
        assertTrue(sei.isNotEmpty())
        sei.forEach { bytes[it + 2] = 0xB1.toByte() }
        val stri = find(byteArrayOf(0, 0, 0, 13) + "stri".toByteArray()).single()

        fun run(flags: Int): Pair<MvStereoInfo, CapturingTrack> {
            bytes[stri + 12] = flags.toByte()
            val file = File.createTempFile("mvhevc_stri", ".mov").apply { deleteOnExit(); writeBytes(bytes) }
            val wrapped = extract(MvStereoExtractor(Mp4Extractor(parsers)), file, maxVideoSamples = 3).video()
            file.delete()
            return assertNotNull(MvStereoInfo.from(wrapped.formats.single())) to wrapped
        }
        assertTrue(run(0x03).first.baseIsLeft)
        val (info, track) = run(0x0B)
        assertEquals(false, info.baseIsLeft)
        assertEquals(MvStereoTiming.RIGHT, MvStereoTiming.eyeOf(track.samples[0].timeUs))
        assertEquals(MvStereoTiming.LEFT, MvStereoTiming.eyeOf(track.samples[2].timeUs))
    }

    /**
     * The test MKV was muxed by mkvmerge, which ends each block's frame at the SEI in front of the second view: block k
     * holds the second view of picture k-1 and the base view of picture k. The track must re-frame the access units
     * like the byte-stream splitter does (the CLI path, `H264AccessUnits.split`).
     */
    @Test
    fun mkvMvcIsDetectedFromTheFirstSampleAndRewrittenExactly() {
        val file = media("3d/mvc_trailer_40s.mkv")
        val aus = 48
        val raw = extract(MatroskaExtractor(parsers), file, maxVideoSamples = aus + 1).video()
        val wrapped = extract(MvStereoExtractor(MatroskaExtractor(parsers)), file, maxVideoSamples = aus * 2).video()
        val input = raw.formats.last()
        assertEquals(MimeTypes.VIDEO_H264, input.sampleMimeType)
        assertTrue(!MvStereoTrackOutput.hasSecondViewAfterBase(NalFraming.splitAnnexB(raw.samples[0].bytes)), "mkvmerge layout")

        val units = H264AccessUnits.split(raw.samples.flatMap { NalFraming.splitAnnexB(it.bytes) })
        val rewriter = MvcRewriter(MvcRewriter.Options(frameRate = input.frameRate.toDouble()))
        assertTrue(rewriter.acceptParameterSets(MvStereoTrackOutput.initNals(input)) is ParseResult.Ok)
        val expected = units.take(aus).flatMap { au ->
            val r = rewriter.rewrite(au)
            assertTrue(r is ParseResult.Ok, "$r")
            r.value.map { NalFraming.joinAnnexB(it) }
        }
        assertEquals(aus * 2, expected.size)
        assertEquals(aus * 2, wrapped.samples.size)
        expected.indices.forEach { assertContentEquals(expected[it], wrapped.samples[it].bytes, "sample $it") }

        val format = wrapped.formats.single()  // in-band PPS updates do not make new formats
        assertEquals(MimeTypes.VIDEO_H264, format.sampleMimeType)
        val info = assertNotNull(MvStereoInfo.from(format))
        assertEquals(MvCodec.MVC, info.codec)
        assertTrue(info.baseIsLeft)
        assertEquals(2, format.initializationData.size)  // SPS, PPS
        // P4.5h: the disc's subtitle depth values survive in an MKV; this trailer has 32 sequences, all without values.
        val offsets = assertNotNull(MvSubtitleOffsets.from(format))
        assertTrue(offsets.groupCount >= 2 && offsets.sequences == 32, "${offsets.groupCount} groups, ${offsets.sequences} sequences")
        assertEquals(null, offsets.sequenceFor(null))
        // MKV formats carry no frame rate: it comes from the stream's VUI timing (1080p23.976).
        assertEquals(23.976f, info.inputFrameRate, 0.01f)
        assertEquals(info.inputFrameRate * 2f, format.frameRate, 1e-3f)
        raw.samples.take(aus).forEachIndexed { i, s ->
            val base = wrapped.samples[2 * i]
            val second = wrapped.samples[2 * i + 1]
            assertTrue(second.timeUs - base.timeUs in 20_854..20_855, "${second.timeUs - base.timeUs}")
            assertEquals(MvStereoTiming.LEFT, MvStereoTiming.eyeOf(base.timeUs))
            assertEquals(MvStereoTiming.RIGHT, MvStereoTiming.eyeOf(second.timeUs))
            assertTrue(base.timeUs - s.timeUs in 0..1, "AU $i: ${base.timeUs} vs block ${s.timeUs}")
            assertEquals(s.flags and C.BUFFER_FLAG_KEY_FRAME, base.flags and C.BUFFER_FLAG_KEY_FRAME)
            assertEquals(0, second.flags and C.BUFFER_FLAG_KEY_FRAME)
        }
    }

    @Test
    fun plainAvcPassesThroughUnchanged() {
        val file = media("2d/ref_1080p_h264_sdr_30fps.mkv")
        val raw = extract(MatroskaExtractor(parsers), file, maxVideoSamples = 30).video()
        val wrapped = extract(MvStereoExtractor(MatroskaExtractor(parsers)), file, maxVideoSamples = 30).video()
        assertEquals(raw.formats, wrapped.formats)
        assertNull(MvStereoInfo.from(wrapped.formats.single()))
        assertEquals(30, wrapped.samples.size)
        for (i in 0 until 30) {
            assertContentEquals(raw.samples[i].bytes, wrapped.samples[i].bytes)
            assertEquals(raw.samples[i].timeUs, wrapped.samples[i].timeUs)
            assertEquals(raw.samples[i].flags, wrapped.samples[i].flags)
        }
    }

    @Test
    fun malformedAccessUnitFallsBackToTheOriginalStream() {
        val file = media("ext/fate_hevc_multiview.mov")
        val raw = extract(Mp4Extractor(parsers), file).video()
        val input = raw.formats.last()
        val sink = CapturingTrack()
        val track = MvStereoTrackOutput(sink, 1)
        track.format(input)
        assertTrue(track.rewriting)
        // A garbage access unit (a truncated slice) makes the rewriter fail; the track must switch to the input.
        val garbage = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0xAF.toByte())
        track.sampleData(ParsableByteArray(garbage), garbage.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        track.sampleMetadata(1234, C.BUFFER_FLAG_KEY_FRAME, garbage.size, 0, null)
        assertTrue(!track.rewriting)
        assertEquals(MvFallback.mark(input, MvFallback.reason(sink.formats.last())), sink.formats.last())
        assertNotNull(MvFallback.reason(sink.formats.last()))
        assertContentEquals(garbage, sink.samples.single().bytes)
        assertEquals(1234L, sink.samples.single().timeUs)
        // Later samples pass through untouched.
        val next = raw.samples[1]
        track.sampleData(ParsableByteArray(next.bytes), next.bytes.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        track.sampleMetadata(next.timeUs, next.flags, next.bytes.size, 0, null)
        assertContentEquals(next.bytes, sink.samples.last().bytes)
    }

    /** P4.4: Quest 2's AVC decoder fails on second-view NAL units, so a stream that is not rewritten loses them. */
    @Test
    fun mvcThatCannotBeRewrittenPlaysItsBaseViewOnly() {
        fun nal(type: Int) = byteArrayOf(0, 0, 0, 1, (0x60 or type).toByte(), 0x11, 0x22)
        fun write(track: MvStereoTrackOutput, timeUs: Long, vararg types: Int) {
            val bytes = types.map(::nal).reduce(ByteArray::plus)
            track.sampleData(ParsableByteArray(bytes), bytes.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
            track.sampleMetadata(timeUs, 0, bytes.size, 0, null)
        }
        val sink = CapturingTrack()
        val track = MvStereoTrackOutput(sink, 1)
        track.format(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264)
            .setInitializationData(listOf(nal(7) + nal(15), nal(8))).build())
        write(track, 0, 6, 5, 14, 20)
        write(track, 40_000, 20, 1)
        write(track, 80_000, 20)
        assertTrue(!track.rewriting)
        val sets = sink.formats.last().initializationData
        assertEquals(2, sets.size)
        assertContentEquals(nal(7), sets[0])
        assertContentEquals(nal(8), sets[1])
        assertEquals(listOf(0L, 40_000L), sink.samples.map { it.timeUs })
        assertContentEquals(nal(6) + nal(5), sink.samples[0].bytes)
        assertContentEquals(nal(1), sink.samples[1].bytes)
    }

    @Test
    fun unparseableParameterSetsNeverStartTheRewrite() {
        val sink = CapturingTrack()
        val track = MvStereoTrackOutput(sink, 1)
        val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_MV_HEVC)
            .setInitializationData(listOf(byteArrayOf(0, 0, 0, 1, 0x42, 0x01, 0x01))).build()
        track.format(format)
        assertTrue(!track.rewriting)
        val reason = assertNotNull(MvFallback.reason(sink.formats.single()))
        assertEquals(MvFallback.mark(format, reason), sink.formats.single())
    }

    /** RV8: the reason belongs to the film's format, so a later film (no rewrite stage, or its own track) has none. */
    @Test
    fun fallbackReasonStaysWithItsOwnTrack() {
        val bad = CapturingTrack()
        val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_MV_HEVC)
            .setInitializationData(listOf(byteArrayOf(0, 0, 0, 1, 0x42, 0x01, 0x01))).build()
        val track = MvStereoTrackOutput(bad, 1)
        track.format(format)
        track.format(format)
        assertEquals(2, bad.formats.count { MvFallback.reason(it) != null })

        val next = CapturingTrack()
        val plain = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build()
        MvStereoTrackOutput(next, 1).format(plain)
        assertNull(MvFallback.reason(next.formats.single()))
        assertNull(MvFallback.reason(plain))
    }

    @Test
    fun baseEyeFollowsStreamThenContainerThenLeft() {
        assertEquals(false, MvStereoInfo.resolveBaseIsLeft(false, C.STEREO_MODE_MONO))
        assertEquals(true, MvStereoInfo.resolveBaseIsLeft(true, C.STEREO_MODE_INTERLEAVED_RIGHT_PRIMARY), "the stream wins")
        assertEquals(false, MvStereoInfo.resolveBaseIsLeft(null, C.STEREO_MODE_INTERLEAVED_RIGHT_PRIMARY))
        assertEquals(true, MvStereoInfo.resolveBaseIsLeft(null, C.STEREO_MODE_INTERLEAVED_LEFT_PRIMARY))
        assertEquals(true, MvStereoInfo.resolveBaseIsLeft(null, Format.NO_VALUE))
    }

    @Test
    fun secondViewOffsetIsHalfAFramePeriod() {
        assertEquals(20_833L, MvStereoTiming.secondViewOffsetUs(24f))
        assertEquals(8_000L, MvStereoTiming.secondViewOffsetUs(0f))
        assertEquals(25_000L, MvStereoTiming.secondViewOffsetUs(5f))
    }

    @Test
    fun timingKeepsParityAndOrder() {
        assertEquals(16_667L, MvStereoTiming.secondViewOffsetUs(30f))
        assertEquals(20_854L, MvStereoTiming.secondViewOffsetUs(23.976f))
        assertEquals(8_000L, MvStereoTiming.secondViewOffsetUs(Format.NO_VALUE.toFloat()))
        for (t in listOf(0L, 1L, 41_708L, 41_709L, 1_000_001L)) {
            for (baseIsLeft in listOf(true, false)) {
                val (b, s) = MvStereoTiming.times(t, baseIsLeft, 16_667)
                assertTrue(b - t in 0..1)
                assertEquals(if (baseIsLeft) 0 else 1, MvStereoTiming.eyeOf(b))
                assertEquals(if (baseIsLeft) 1 else 0, MvStereoTiming.eyeOf(s))
                assertTrue(s - b in 16_667..16_668)
            }
        }
    }
}

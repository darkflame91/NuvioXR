package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.TrackOutput
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P4.3 track stage (ARCHITECTURE-render-mvstereo.md MV2, MV3): fallbacks, eyes and times on made-up samples. The tests
 * with real extractors over real files need media that only the developer's machine has; they are not in the repository.
 */
class MvStereoTrackOutputTest {

    internal class Sample(val bytes: ByteArray, val timeUs: Long, val flags: Int)

    internal class CapturingTrack : TrackOutput {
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

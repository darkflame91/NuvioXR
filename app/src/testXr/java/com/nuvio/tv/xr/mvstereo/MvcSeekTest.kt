package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.TrackOutput
import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.h264.TestMvcFilm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** BL18: an MVC film stays in 3D over seeks and damage ([TestMvcFilm]). */
class MvcSeekTest {
    private class Block(val index: Int, val key: Boolean, val nals: List<ByteArray>)

    private val units = TestMvcFilm.units(12)

    /** A block per access unit (MakeMKV, transport streams). */
    private val whole = units.map { Block(it.index, it.key, it.nals) }

    /** mkvmerge: a picture's second view comes in the next block, behind the parameter sets of a key picture there. */
    private val merged = units.mapIndexed { i, unit ->
        Block(unit.index, unit.key, unit.sets + listOfNotNull(units.getOrNull(i - 1)?.second) + unit.base)
    }

    private val sink = MvStereoTrackOutputTest.CapturingTrack()
    private val track = MvStereoTrackOutput(sink, 1).apply { format(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build()) }

    private fun write(blocks: List<Block>, flagKeys: Boolean = true) = blocks.forEach { block ->
        val bytes = NalFraming.joinAnnexB(block.nals)
        track.sampleData(ParsableByteArray(bytes), bytes.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
        track.sampleMetadata(block.index * FRAME_US, if (block.key && flagKeys) C.BUFFER_FLAG_KEY_FRAME else 0, bytes.size, 0, null)
    }

    private fun seek() {
        sink.samples.clear()
        track.onSeek()
    }

    private fun reason() = MvFallback.reason(sink.formats.last())

    /** The pictures written, by their place in the film (both views). */
    private fun pictures() = sink.samples.map { ((it.timeUs + 10) / FRAME_US).toInt() }

    private fun parameters(sample: MvStereoTrackOutputTest.Sample, type: Int) =
        NalFraming.splitAnnexB(sample.bytes).filter { (it[0].toInt() and 0x1F).let { t -> if (type == 1) t == 1 || t == 5 else t == type } }.map { it.toList() }

    @Test
    fun setsInFrontOfTheSecondViewAreTheKeyPictures() {
        write(whole)
        val expected = sink.samples.toList()
        assertEquals(units.size * 2, expected.size)
        val other = MvcSeekTest()
        other.write(other.merged)
        val got = other.sink.samples
        assertNull(other.reason())
        assertEquals(expected.size - 2, got.size, "the last picture has no second view")
        for (i in got.indices) for (type in listOf(1, 7, 8)) {
            assertEquals(parameters(expected[i], type), parameters(got[i], type), "sample $i, NAL type $type")
        }
    }

    @Test
    fun seeksStayIn3d() {
        for (film in listOf(whole, merged)) {
            write(film.take(6))
            for (group in listOf(5, 2, 3, 9, 1, 0, 11, 4)) {
                seek()
                val from = group * TestMvcFilm.GROUP
                write(film.subList(from, film.size))
                assertNull(reason(), "group $group")
                assertTrue(sink.samples[0].flags and C.BUFFER_FLAG_KEY_FRAME != 0)
                assertEquals(units[from].index, pictures()[0])
                assertTrue(pictures().none { it < units[from].index }, "leading pictures in group $group")
            }
        }
    }

    /** A sample queue starts at a key frame; an extractor may not mark a non-IDR picture as one. */
    @Test
    fun theFirstPictureAfterASeekIsAKeyFrame() {
        write(whole.take(6), flagKeys = false)
        seek()
        write(whole.drop(8), flagKeys = false)
        assertEquals(listOf(0), sink.samples.indices.filter { sink.samples[it].flags and C.BUFFER_FLAG_KEY_FRAME != 0 })
    }

    private fun damaged(block: Block) = Block(block.index, block.key, block.nals.map { if (it[0].toInt() and 0x1F == 20) it.copyOf(5) else it })

    @Test
    fun damageCostsOneGroup() {
        write(whole.mapIndexed { i, block -> if (i == 6) damaged(block) else block })
        assertNull(reason())
        assertEquals(1, sink.formats.size)
        // Group 1 is cut at the damaged picture; the next group starts anew, without its leading picture (8).
        assertEquals(listOf(0, 1, 2, 3, 5, 4, 9, 10, 11, 13, 12), pictures().filterIndexed { i, _ -> i % 2 == 0 }.take(11))
    }

    @Test
    fun lastingDamagePlaysIn2dUntilASeek() {
        write(whole.mapIndexed { i, block -> if (i in 5..30) damaged(block) else block })
        assertNotNull(reason())
        assertTrue(!track.rewriting)
        seek()
        write(whole.drop(36))
        assertNull(reason())
        assertNotNull(MvStereoInfo.from(sink.formats.last()))
        assertEquals(units[36].index, pictures()[0])
    }

    private companion object {
        const val FRAME_US = 41_708L
    }
}

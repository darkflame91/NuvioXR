package com.nuvio.tv.xr.disc

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.TrackOutput
import com.nuvio.tv.xr.detect.MetaProjectionType
import com.nuvio.tv.xr.detect.ProjectionDataParser
import com.nuvio.tv.xr.mvstereo.MvHevcStriPatch
import com.nuvio.tv.xr.mvstereo.MvStereoTrackOutput
import com.nuvio.tv.xr.mvstereo.MvStereoTrackOutputTest
import com.nuvio.xr.bitstream.Damage
import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.TestClip
import com.nuvio.xr.bitstream.disc.TestUdfImage
import com.nuvio.xr.bitstream.disc.UdfImage
import com.nuvio.xr.bitstream.h264.TestMvcFilm
import com.nuvio.xr.bitstream.h264.TestOffsets
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/** Damaged discs and 3D streams end in a refusal or in 2D, never in another exception, a crash or a loop. */
class DamagedDiscTest {
    private val minute = 45_000L * 60

    @Test
    fun `disc structure and playlists`() {
        val clip = TestClip.m2ts(0x1011, 0x1B, List(8) { TestClip.Unit(it * 3753L, ByteArray(3000)) })
        val second = TestClip.m2ts(0x1012, 0x20, List(8) { TestClip.Unit(it * 3753L, ByteArray(2000)) })
        val subtitles = listOf(TestClip.Subtitle(0x1200, 1, 4))
        val playlists = listOf(
            TestClip.mpls(listOf("00001" to 90 * minute, "00003" to 9 * minute), mapOf(0 to "00002"), subtitles = subtitles),
            TestClip.mpls(listOf("00003" to 100 * minute)),
        )
        val index = "INDX0200".toByteArray() + byteArrayOf(0, 0, 0, 78) + ByteArray(66) + byteArrayOf(0, 0, 0, 38, 0x40) + ByteArray(40) { if (it == 24) 1 else 0 }
        var cases = 0
        var played = 0
        Damage.check("disc structure and playlists", 1500, { it is IOException }) { random ->
            cases++
            val test = TestUdfImage(metadataPartition = random.nextBoolean())
            playlists.forEachIndexed { i, data -> test.file("BDMV/PLAYLIST/0000$i.mpls", if (random.nextInt(3) == 0) data else Damage.of(data, random)) }
            for ((id, data) in listOf("00001" to clip, "00002" to second, "00003" to clip)) test.file("BDMV/STREAM/$id.m2ts", data)
            test.file("BDMV/CLIPINF/00001.clpi", ByteArray(500)).file("BDMV/index.bdmv", Damage.of(index, random)).build()
            if (random.nextBoolean()) {
                val at = test.metadataImageBlock(test.entryBlocks.values.random(random))
                test.patch(at) { block -> Damage.of(block, random).copyOf(block.size).copyInto(block) }
            }
            val opener = test.opener()
            val cache = BlockCache(opener)
            cache.readHead(1 shl 20) { true }
            val image = UdfImage.open(cache)
            DiscMenu.describe(image, cache)
            IsoTitleFinder.find(image, cache, opener)
            played++
        }
        assertTrue(played in cases / 10 until cases, "$played of $cases discs played")
    }

    @Test
    fun `a disc of endless lists is read within bounds`() {
        val long = TestClip.mpls(List(5_000) { "00009" to minute })
        val test = TestUdfImage()
        for (i in 0 until 400) test.file("BDMV/PLAYLIST/%05d.mpls".format(i), long)
        test.file("BDMV/PLAYLIST/00900.mpls", TestClip.mpls(listOf("00001" to 90 * minute))).file("BDMV/STREAM/00001.m2ts", ByteArray(100_000))
        val opener = test.build().opener()
        val cache = BlockCache(opener)
        val image = UdfImage.open(cache)
        runCatching { IsoTitleFinder.find(image, cache, opener) }
        assertTrue(opener.bytesRead < 250L * long.size, "${opener.bytesRead} bytes read")
    }

    @Test
    fun `3D tracks`() {
        val units = TestMvcFilm.units(4).map { it.nals + TestOffsets.nal(listOf(listOf(1, 2, 3), listOf(4, 5, 6))) }.map(NalFraming::joinAnnexB)
        Damage.check("3D tracks", 3_000) { random ->
            val sink = MvStereoTrackOutputTest.CapturingTrack()
            val track = MvStereoTrackOutput(sink, 1)
            track.format(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build())
            val damaged = random.nextInt(units.size)
            for ((i, unit) in units.withIndex()) {
                val data = if (i == damaged || random.nextInt(8) == 0) Damage.of(unit, random) else unit
                if (random.nextInt(20) == 0) track.onSeek()
                track.sampleData(ParsableByteArray(data), data.size, TrackOutput.SAMPLE_DATA_PART_MAIN)
                track.sampleMetadata(i * 40_000L, 0, data.size, 0, null)
            }
        }
    }

    @Test
    fun `sound of clips`() {
        val streams = listOf(
            0x80 to ClipTracksTest.lpcm(11, 8, 1, 3, 40) { channel, frame -> channel * frame },
            0x84 to ClipTracksTest.core() + ClipTracksTest.plus(600, type = 1, map = ClipTracksTest.REAR),
            0x84 to ClipTracksTest.plus(600) + ClipTracksTest.plus(600, type = 1, map = ClipTracksTest.REAR),
        )
        var samples = 0
        Damage.check("sound of clips", 3_000) { random ->
            val (type, packet) = streams.random(random)
            val packets = List(4) { if (random.nextBoolean()) packet else Damage.of(packet, random) }
            samples += ClipTracksTest.read(ClipTracksTest.clip(type, packets)).sumOf { it.samples.size }
        }
        assertTrue(samples > 6_000, "$samples samples read")
    }

    @Test
    fun `a sample without an end is passed through`() {
        var written = 0L
        val sink = object : TrackOutput by MvStereoTrackOutputTest.CapturingTrack() {
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                written += length
                data.skipBytes(length)
            }
        }
        val track = MvStereoTrackOutput(sink, 1)
        track.format(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build())
        val piece = ByteArray(8 shl 20)
        repeat(20) { track.sampleData(ParsableByteArray(piece), piece.size, TrackOutput.SAMPLE_DATA_PART_MAIN) }
        assertEquals(20L * piece.size, written)
    }

    @Test
    fun `projection boxes`() {
        fun box(type: String, body: ByteArray) = (body.size + 8).let { byteArrayOf(0, 0, 0, it.toByte()) } + type.toByteArray() + body
        val proj = box("proj", box("prhd", ByteArray(16)) + box("equi", ByteArray(20)))
        Damage.check("projection boxes", 20_000) { random ->
            val data = Damage.of(proj, random)
            ProjectionDataParser.parse(data)
            ProjectionDataParser.parse(data, MetaProjectionType.EQUIRECTANGULAR)
            val stri = Damage.of(box("stri", ByteArray(5)), random)
            MvHevcStriPatch.patch(stri, 0, stri.size)
        }
    }
}

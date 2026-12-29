package com.nuvio.xr.bitstream

import com.nuvio.xr.bitstream.disc.BdavScrambling
import com.nuvio.xr.bitstream.disc.BlockCache
import com.nuvio.xr.bitstream.disc.DependentViewDemuxer
import com.nuvio.xr.bitstream.disc.DependentViewReader
import com.nuvio.xr.bitstream.disc.SkippedData
import com.nuvio.xr.bitstream.disc.StereoPlaylist
import com.nuvio.xr.bitstream.disc.SubtitleOffsetTable
import com.nuvio.xr.bitstream.disc.TestClip
import com.nuvio.xr.bitstream.disc.TestUdfImage
import com.nuvio.xr.bitstream.disc.UdfFileStream
import com.nuvio.xr.bitstream.disc.UdfImage
import com.nuvio.xr.bitstream.dovi.DoviRpu
import com.nuvio.xr.bitstream.dovi.TestRpu
import com.nuvio.xr.bitstream.h264.H264AccessUnits
import com.nuvio.xr.bitstream.h264.H264Pps
import com.nuvio.xr.bitstream.h264.H264Sps
import com.nuvio.xr.bitstream.h264.H264SubsetSps
import com.nuvio.xr.bitstream.h264.MvcRewriter
import com.nuvio.xr.bitstream.h264.OffsetMetadata
import com.nuvio.xr.bitstream.h264.TestMvcFilm
import com.nuvio.xr.bitstream.h264.TestOffsets
import com.nuvio.xr.bitstream.hevc.HevcAccessUnits
import com.nuvio.xr.bitstream.hevc.HevcConfigRecord
import com.nuvio.xr.bitstream.hevc.HevcPps
import com.nuvio.xr.bitstream.hevc.HevcSps
import com.nuvio.xr.bitstream.hevc.HevcVps
import com.nuvio.xr.bitstream.hevc.MvHevcMedia
import com.nuvio.xr.bitstream.hevc.MvHevcRewriter
import com.nuvio.xr.bitstream.hevc.TestStream
import org.junit.Test
import java.io.IOException
import kotlin.random.Random
import kotlin.test.assertTrue

/** Damaged discs and streams end in a refusal, never in another exception, a crash or a loop. */
class DamagedInputTest {
    private fun pick(nals: List<ByteArray>, random: Random, headerBytes: Int): List<ByteArray> {
        val out = nals.toMutableList()
        if (out.isEmpty()) return out
        repeat(1 + random.nextInt(2)) {
            val at = random.nextInt(out.size)
            when (random.nextInt(8)) {
                0 -> out.add(random.nextInt(out.size + 1), out[at])
                1 -> if (out.size > 1) out.removeAt(at)
                2 -> out[at] = Damage.of(out[at], random)
                else -> out[at] = Damage.of(out[at], random, minOf(headerBytes, out[at].size))
            }
        }
        return out
    }

    @Test fun `disc images`() {
        val clip = TestClip.m2ts(0x1012, 0x20, List(12) { TestClip.Unit(it * 3600L, byteArrayOf(0, 0, 0, 1, 0x74) + ByteArray(3000)) })
        val playlist = TestClip.mpls(listOf("00001" to 45_000L), mapOf(0 to "00002"), subtitles = listOf(TestClip.Subtitle(0x1200, 1, 4)))
        val variants = listOf(TestUdfImage(), TestUdfImage(metadataPieceBlocks = 64), TestUdfImage(metadataPartition = false), TestUdfImage(bridge = true)).map { image ->
            image.file("BDMV/PLAYLIST/00001.mpls", playlist).file("BDMV/PLAYLIST/00002.mpls", playlist.copyOf(300), inline = true)
                .file("BDMV/CLIPINF/00001.clpi", ByteArray(5000))
                .file("BDMV/STREAM/00001.m2ts", clip, extentBlocks = 2, gapBlocks = 3)
                .file("BDMV/STREAM/00002.m2ts", clip, extentBlocks = 1, gapBlocks = 1, zeroExtentAt = 3, longDescriptors = true).build()
            val structures = (16L until image.blockCount).filter { index ->
                val block = image.block(index)
                val tag = block[4]
                block.any { it.toInt() != 0 } && (index < 32 || block.copyOf().also(TestUdfImage::retag)[4] == tag)
            }
            Triple(image, structures, image.blockCount)
        }
        var cases = 0
        var opened = 0
        Damage.check("disc images", 1500, { it is IOException }) { random ->
            cases++
            val (image, structures, blocks) = variants[random.nextInt(variants.size)]
            val before = HashMap<Long, ByteArray>()
            try {
                repeat(1 + random.nextInt(3)) {
                    val at = structures[random.nextInt(structures.size)]
                    val old = image.block(at)
                    before.putIfAbsent(at, old)
                    // Another structure in its place makes references that go round in circles.
                    val new = if (random.nextInt(5) == 0) image.block(structures[random.nextInt(structures.size)]) else Damage.of(old, random).copyOf(old.size)
                    image.patch(at, checksum = random.nextInt(8) != 0) { new.copyInto(it) }
                }
                if (random.nextInt(10) == 0) image.cut(random.nextLong(1, blocks))
                val opener = image.opener(knownSize = random.nextBoolean())
                val cache = BlockCache(opener, blockSize = 4096, maxBlocks = 16)
                val disc = UdfImage.open(cache)
                opened++
                for (folder in listOf("BDMV", "BDMV/PLAYLIST", "BDMV/CLIPINF", "BDMV/STREAM", "BDMV/JAR")) for (entry in disc.list(folder).orEmpty()) {
                    if (entry.isDirectory) continue
                    val file = try { disc.file(entry) } catch (_: IOException) { continue }
                    val data = try { disc.readBytes(file, 1 shl 20) } catch (_: IOException) { continue }
                    StereoPlaylist.parse(data)
                    SubtitleOffsetTable.parse(data)
                    BdavScrambling.check(data)
                    try {
                        UdfFileStream(file, cache, opener, random.nextLong(0, file.length + 1), 100_000).use { stream ->
                            val buffer = ByteArray(8192)
                            while (stream.read(buffer, 0, buffer.size) > 0) Unit
                        }
                        val reader = DependentViewReader(file, cache, opener, SkippedData())
                        reader.startAt(random.nextLong(0, 90_000), random.nextLong(0, 40_000).takeIf { random.nextBoolean() }, random.nextDouble(), 45_000)
                        for (step in 0 until 20) if (reader.step(mayWait = false) == DependentViewReader.Step.END) break
                        reader.release()
                    } catch (_: IOException) {
                    }
                }
            } finally {
                for ((at, old) in before) image.patch(at, checksum = false) { old.copyInto(it) }
                image.cut(blocks)
            }
        }
        assertTrue(opened in cases / 10 until cases, "$opened of $cases images opened")
    }

    @Test fun `playlists and transport streams`() {
        val subtitles = listOf(TestClip.Subtitle(0x1200, 1, 4), TestClip.Subtitle(0x1201, 2, 3))
        val playlists = listOf(
            TestClip.mpls(listOf("00001" to 45_000L, "00003" to 90_000L), mapOf(0 to "00002", 1 to "00004"), subtitles = subtitles),
            TestClip.mpls(listOf("00001" to 45_000L), mapOf(0 to "00002"), subtitles = subtitles, angles = 3),
        )
        val clip = TestClip.m2ts(0x1012, 0x20, List(6) { TestClip.Unit(it * 3600L, byteArrayOf(0, 0, 0, 1, 0x74) + ByteArray(700) { i -> i.toByte() }) })
        Damage.check("playlists", 20_000) { random ->
            val data = Damage.of(playlists[random.nextInt(playlists.size)], random)
            StereoPlaylist.parse(data)
            SubtitleOffsetTable.parse(data)
        }
        Damage.check("transport streams", 5_000) { random ->
            val data = Damage.of(clip, random)
            if (random.nextInt(4) == 0 && data.isNotEmpty()) repeat(200) { data[random.nextInt(data.size)] = random.nextInt().toByte() }
            val demuxer = DependentViewDemuxer()
            var at = 0
            while (at < data.size) {
                val count = minOf(data.size - at, 1 + random.nextInt(4000))
                demuxer.push(data, at, count)
                at += count
            }
            demuxer.finish()
            while (demuxer.poll() != null) Unit
            BdavScrambling.check(data)
        }
    }

    @Test fun `H264 streams`() {
        val units = TestMvcFilm.units(4).map { it.nals }
        val sets = units[0]
        val offsets = TestOffsets.nal(listOf(listOf(1, 2, 3), listOf(4, 5, 6)))
        Damage.check("H.264 parameter sets", 30_000) { random ->
            val rbsp = Rbsp.unescape(sets[random.nextInt(4)]).let { Damage.of(it, random) }
            val body = rbsp.copyOfRange(minOf(1, rbsp.size), rbsp.size)
            H264Sps.parse(body)
            H264SubsetSps.parse(body)
            H264Pps.peekSpsId(body)
            H264Pps.parse(body, random.nextInt(4))
            OffsetMetadata.parse(Damage.of(offsets, random))
        }
        Damage.check("MVC rewriter", 6_000) { random ->
            val rewriter = MvcRewriter()
            val damaged = random.nextInt(units.size)
            if (random.nextBoolean()) rewriter.acceptParameterSets(pick(sets.take(4), random, 1))
            for ((i, unit) in units.withIndex()) if (rewriter.rewrite(if (i == damaged) pick(unit, random, 1) else unit) !is ParseResult.Ok) break
            rewriter.outputParameterSetNals()
        }
        val stream = NalFraming.joinAnnexB(units.flatten())
        Damage.check("H.264 access units", 3_000) { random ->
            val nals = NalFraming.splitAnnexB(Damage.of(stream, random)).filter { it.isNotEmpty() }
            H264AccessUnits.split(nals)
            H264AccessUnits.splitDependent(nals)
        }
    }

    @Test fun `HEVC streams`() {
        val streams = MvHevcMedia.items.map(MvHevcMedia::fixtureStream).map {
            if (it.hvcC != null) it else TestStream(it.name, emptyList(), HevcAccessUnits.split(it.allNals), null, null)
        }
        val configs = streams.flatMap { s -> listOfNotNull(s.hvcC?.let { it to false }, s.lhvC?.let { it to true }) }
        val sets = streams.flatMap { it.allNals }.filter { (it[0].toInt() shr 1 and 63) in 32..34 }.map { Rbsp.unescape(it) }
        Damage.check("HEVC parameter sets", 30_000) { random ->
            val body = Damage.of(sets[random.nextInt(sets.size)], random, 2).let { it.copyOfRange(minOf(2, it.size), it.size) }
            val vps = HevcVps.parse(body).getOrNull()
            HevcSps.parse(body, random.nextInt(2)) { vps }
            HevcPps.parse(body, random.nextInt(2))
            val (config, layered) = configs[random.nextInt(configs.size)]
            HevcConfigRecord.parse(Damage.of(config, random), layered)
        }
        Damage.check("MV-HEVC rewriter", 6_000) { random ->
            val stream = streams[random.nextInt(streams.size)]
            val rewriter = MvHevcRewriter()
            val damaged = random.nextInt(-1, stream.accessUnits.size)
            rewriter.acceptParameterSets(if (damaged < 0) pick(stream.configNals, random, 2) else stream.configNals)
            for ((i, unit) in stream.accessUnits.withIndex()) if (rewriter.rewrite(if (i == damaged) pick(unit, random, 2) else unit) !is ParseResult.Ok) break
        }
    }

    @Test fun `Dolby Vision metadata`() {
        val nal = TestRpu.nal(0, true, TestRpu.IPT_YCC, TestRpu.IPT_LMS, 2)
        Damage.check("Dolby Vision metadata", 20_000, { it is DoviRpu.Bad }) { DoviRpu.Parser().parse(Damage.of(nal, it)) }
    }
}

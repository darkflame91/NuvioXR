package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.Rbsp
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The checked-in fixtures (src/test/resources/hevc/<name>.xrbs, a few KB each): hvcC / lhvC records and the first
 * samples of each MV-HEVC test stream, every VCL NAL unit cut a few bytes after its slice segment header. They run in
 * every build; the full media are covered by [HevcMediaTest] when present.
 * Regenerate: XR_BITSTREAM_WRITE_FIXTURES=1 ./gradlew :xr-bitstream:test --tests '*HevcFixtureTest.writeFixtures'
 */
class HevcFixtureTest {
    private fun analyze(i: Int) = StreamAnalyzer(MvHevcMedia.fixtureStream(MvHevcMedia.items[i])).run().also {
        assertEquals(emptyList(), it.failures, "failures")
        assertEquals(emptyList(), it.unsupported, "unsupported")
        MvHevcChecks.checkLayerPairing(it)
        for (s in it.slices) {
            (s.header.listEntryL0 + s.header.listEntryL1).forEach { e -> assertTrue(e < s.header.numPicTotalCurr, "list_entry < NumPicTotalCurr") }
        }
    }

    @Test fun mvhevc1080p() {
        val a = analyze(0)
        val ext = a.vpsList.single().extension!!
        assertEquals(listOf(0, 1), ext.layerIdInNuh)
        assertEquals(listOf(0, 1), ext.layerIdInNuh.map { ext.viewId(it) })
        assertEquals(listOf(1, 1, 6), ext.profileTierLevels.map { it.generalProfileIdc }) // Main, Main, Multiview Main
        assertTrue(ext.vuiPresent)
        val sps1 = a.spsList.single { it.nuhLayerId == 1 }
        assertTrue(sps1.multiLayerExtSps)
        assertEquals(1920, sps1.format(a.vpsList.single(), 1).picWidthInLumaSamples)
        assertEquals(1088, sps1.format(a.vpsList.single(), 1).picHeightInLumaSamples)
        // Base layer: IDR then P/B; layer 1 uses inter-layer prediction everywhere (default_ref_layers_active_flag).
        assertEquals(HevcNalType.IDR_N_LP, a.slicesOfLayer(0).first().nal.type)
        assertTrue(a.slicesOfLayer(1).all { it.header.numActiveRefLayerPics == 1 })
        assertEquals(listOf(0, 4, 2, 1, 3, 8, 6, 5, 7, 12), a.slicesOfLayer(0).take(10).map { it.header.slicePicOrderCntLsb })
    }

    @Test fun fateMultiview() {
        val a = analyze(1)
        val ext = a.vpsList.single().extension!!
        assertEquals(listOf(0, 1), ext.layerIdInNuh)
        assertEquals(1, ext.numDirectRefLayers(1))
        // The first layer-1 picture is a CRA (P slice predicted from the base IDR).
        assertEquals(HevcNalType.CRA_NUT, a.slicesOfLayer(1).first().nal.type)
        assertEquals(HevcSliceType.P, a.slicesOfLayer(1).first().header.sliceType)
    }

    @Test fun fateFramePackingAnnexB() {
        val a = analyze(2)
        val ext = a.vpsList.single().extension!!
        assertEquals(listOf(0, 6), ext.layerIdInNuh)
        assertEquals(listOf(1, 0), ext.layerIdInNuh.map { ext.viewId(it) })
        assertEquals(listOf(128, 128), ext.repFormats.single().let { listOf(it.picWidthInLumaSamples, it.picHeightInLumaSamples) })
        assertEquals(listOf(4, 4), a.vpsList.single().extension!!.outputLayerSets[1].maxVpsDecPicBufferingMinus1[0])
        assertEquals(2, ext.directDependencyType[1][0]) // inter-layer sample and motion prediction
        // SPS RPS 1 is predicted from RPS 0 {-8,-10,-12,-16} with deltaRps +4 (7-61/7-62).
        val sps1 = a.spsList.single { it.nuhLayerId == 6 }
        assertEquals(listOf(-4, -6), sps1.shortTermRefPicSets[1].deltaPocS0)
        assertEquals(listOf(4), sps1.shortTermRefPicSets[1].deltaPocS1)
        assertEquals(2, a.ppsList.single { it.nuhLayerId == 6 }.numExtraSliceHeaderBits)
    }

    @Test fun configRecordsRoundTrip() {
        for (item in MvHevcMedia.items.take(2)) {
            val s = MvHevcMedia.fixtureStream(item)
            val hvcC = HevcConfigRecord.parse(s.hvcC!!, false).getOrThrow()
            assertContentEquals(s.hvcC, hvcC.toBytes())
            assertEquals(listOf(HevcNalType.VPS, HevcNalType.SPS, HevcNalType.PPS), hvcC.arrays.map { it.nalUnitType }.filter { it in 32..34 })
            val lhvC = HevcConfigRecord.parse(s.lhvC!!, true).getOrThrow()
            assertContentEquals(s.lhvC, lhvC.toBytes())
            assertTrue(lhvC.nalUnits.all { HevcNalHeader.parse(it).layerId == 1 }, "lhvC holds the layer-1 parameter sets")
        }
    }

    /** Writes the fixtures from the full media; runs only with XR_BITSTREAM_WRITE_FIXTURES set. */
    @Test fun writeFixtures() {
        val out = System.getProperty("xr.writeFixtures")
        assumeTrue("fixture writing not requested", out != null)
        for (item in MvHevcMedia.items) {
            val full = MvHevcMedia.fullStream(item) ?: error("missing ${item.path}")
            val sets = HevcParameterSets()
            fun cut(nal: ByteArray): ByteArray? {
                val unit = HevcNalUnit.parse(nal)
                if (!HevcNalType.isVcl(unit.header.type)) {
                    sets.accept(unit)
                    return if (unit.header.type in 32..34) nal else null // drop SEI and other non-VCL NAL units
                }
                val seg = HevcSliceSegment.parse(unit, sets).getOrThrow()
                // Smallest prefix whose RBSP holds the header plus 8 data bytes, not ending in 0x00 or 0x000003.
                var p = 2
                while (p < nal.size && Rbsp.unescape(nal, 2, p).size < seg.dataOffset + 8) p++
                while (p < nal.size && (nal[p - 1].toInt() == 0 || (nal[p - 1].toInt() == 3 && nal[p - 2].toInt() == 0 && nal[p - 3].toInt() == 0))) p++
                return nal.copyOf(p)
            }
            val bytes = if (item.path.endsWith(".hevc")) {
                TestStream.writeFixture(null, null, emptyList(), NalFraming.joinAnnexB(full.accessUnits.flatten().mapNotNull(::cut)))
            } else {
                val rec = HevcConfigRecord.parse(full.hvcC!!, false).getOrThrow()
                full.configNals.forEach { sets.accept(HevcNalUnit.parse(it)) }
                val samples = full.accessUnits.take(if (item.id == "3d_mvhevc_1080p") 60 else 1000)
                    .map { au -> NalFraming.joinLengthPrefixed(au.mapNotNull(::cut), rec.nalLengthSize) }
                TestStream.writeFixture(full.hvcC, full.lhvC, samples, null)
            }
            File(out, item.fixture).writeBytes(bytes)
            println("wrote ${item.fixture}: ${bytes.size} bytes")
        }
    }
}

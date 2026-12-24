package com.nuvio.xr.bitstream.hevc

import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The checked-in fixtures (src/test/resources/hevc/<name>.xrbs, a few KB each): hvcC / lhvC records and the first
 * samples of each MV-HEVC test stream, every VCL NAL unit cut a few bytes after its slice segment header. They run in
 * every build. Tests on the full media, and the writer of these fixtures, need files that only the developer's machine
 * has, so they are not in the repository.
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
}

object MvHevcChecks {
    /** In MV-HEVC every access unit has one picture per layer with the same POC (LSBs equal with equal lsb lengths). */
    fun checkLayerPairing(a: StreamAnalyzer) {
        var lastBasePocLsb: Int? = null
        var lastBaseIrap = false
        for (s in a.slices) {
            if (!s.header.firstSliceSegmentInPic) continue
            if (s.nal.layerId == 0) {
                lastBasePocLsb = s.header.slicePicOrderCntLsb
                lastBaseIrap = HevcNalType.isIrap(s.nal.type)
            } else {
                assertTrue(lastBasePocLsb != null, "${a.stream.name}: layer ${s.nal.layerId} picture before any base picture")
                assertEquals(lastBasePocLsb, s.header.slicePicOrderCntLsb, "${a.stream.name} NAL #${s.index}: layer POC LSB")
                if (lastBaseIrap) assertTrue(HevcNalType.isIrap(s.nal.type) || s.nal.type <= 9, "IRAP alignment")
            }
        }
    }
}

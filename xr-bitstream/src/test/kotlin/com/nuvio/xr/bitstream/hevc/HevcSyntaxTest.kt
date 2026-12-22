package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitWriter
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.BitstreamException
import com.nuvio.xr.bitstream.SyntaxReader
import com.nuvio.xr.bitstream.SyntaxWriter
import com.nuvio.xr.bitstream.UnsupportedBitstreamException
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HevcSyntaxTest {
    private val stream = MvHevcMedia.fixtureStream(MvHevcMedia.items[2]) // Annex B, layers 0 and 6
    private val nals = stream.allNals.map { HevcNalUnit.parse(it) }
    private fun first(type: Int, layer: Int = 0) = nals.first { it.header.type == type && it.header.layerId == layer }

    /** Sets bit [index] (counted back from the rbsp_stop_one_bit) of an RBSP. */
    private fun setBitBeforeStop(rbsp: ByteArray, back: Int): ByteArray {
        val stop = BitReader(rbsp).stopBitPosition()
        val i = stop - back
        return rbsp.copyOf().also { it[i / 8] = (it[i / 8].toInt() or (0x80 ushr (i % 8))).toByte() }
    }

    @Test fun nalHeader() {
        val h = HevcNalHeader.parse(byteArrayOf(0x40, 0x01))
        assertEquals(HevcNalHeader(HevcNalType.VPS, 0, 1), h)
        val l6 = HevcNalHeader(HevcNalType.TRAIL_R, 6, 1)
        assertEquals(l6, HevcNalHeader.parse(l6.toBytes()))
        assertEquals(0, l6.temporalId)
    }

    @Test fun stRefPicSetExplicitRoundTrip() {
        val set = StRefPicSet.explicit(listOf(-1, -3, -8), listOf(true, false, true), listOf(2), listOf(true))
        val w = SyntaxWriter()
        StRefPicSet.syntax(w, set, 0, 1, emptyList())
        val back = StRefPicSet.syntax(SyntaxReader(BitReader(w.writer.toByteArray(), bitLength = w.position)), null, 0, 1, emptyList())
        assertEquals(set, back)
        assertEquals(3, back.numUsedByCurr)
    }

    @Test fun unsupportedExtensionsAreReported() {
        // The 8 bits before the stop bit of these SPS / PPS are the extension flags + extension_4bits (all zero but
        // multilayer, which carries 1 more bit: inter_view_mv_vert_constraint_flag / the PPS multilayer extension).
        val sps = HevcSps.parse(first(HevcNalType.SPS).rbsp, 0).getOrThrow()
        val plain = sps.copy(multilayerExtensionFlag = false, interViewMvVertConstraint = false).toRbsp()
        assertIs<ParseResult.Ok<HevcSps>>(HevcSps.parse(plain, 0))
        assertTrue(HevcSps.parse(setBitBeforeStop(plain, 6), 0).let { it is ParseResult.Unsupported && "3d" in it.reason })
        assertTrue(HevcSps.parse(setBitBeforeStop(plain, 5), 0).let { it is ParseResult.Unsupported && "scc" in it.reason })
        val pps = HevcPps.parse(first(HevcNalType.PPS).rbsp, 0).getOrThrow()
        val plainPps = pps.copy(multilayerExtensionFlag = false, multilayerExtension = null).toRbsp()
        assertTrue(HevcPps.parse(setBitBeforeStop(plainPps, 6), 0) is ParseResult.Unsupported)
    }

    @Test fun externalBaseLayerIsUnsupportedForEnhancementSlices() {
        val vpsRbsp = first(HevcNalType.VPS).rbsp.copyOf()
        vpsRbsp[0] = (vpsRbsp[0].toInt() and 0xF7).toByte() // vps_base_layer_internal_flag = 0
        val vps = HevcVps.parse(vpsRbsp).getOrThrow()
        assertNull(vps.extension)
        assertTrue("external base layer" in vps.extensionIssue!!)
        assertContentEquals(vpsRbsp, vps.toRbsp()) // still round-trips verbatim
        val sets = HevcParameterSets()
        sets.put(vps)
        nals.filter { it.header.type == HevcNalType.SPS || it.header.type == HevcNalType.PPS }.forEach { sets.accept(it) }
        val slice6 = first(HevcNalType.IDR_W_RADL, 6)
        assertIs<ParseResult.Unsupported>(HevcSliceSegment.parse(slice6, sets))
        assertFailsWith<UnsupportedBitstreamException> { sets.sliceContext(1, 6) }
        assertIs<ParseResult.Ok<HevcSliceSegment>>(HevcSliceSegment.parse(first(HevcNalType.IDR_W_RADL, 0), sets))
    }

    @Test fun malformedInputIsReported() {
        val sps = first(HevcNalType.SPS).rbsp
        assertIs<ParseResult.Malformed>(HevcSps.parse(sps.copyOf(sps.size - 3), 0))
        // HF10: data after the end is skipped (as decoders do) and noted, not refused.
        assertEquals("1 bytes after rbsp_trailing_bits() (55)", HevcSps.parse(sps + byteArrayOf(0x55), 0).getOrThrow().tailNote)
        assertIs<ParseResult.Malformed>(HevcSliceSegment.parse(first(HevcNalType.TRAIL_R), HevcParameterSets())) // no PPS
    }

    /** What the P4.1a2 rewrite does: change header fields under changed parameter sets and keep the slice data. */
    @Test fun rewriteHeaderUnderModifiedSps() {
        val sets = HevcParameterSets()
        nals.filter { it.header.type in 32..34 }.forEach { sets.accept(it) }
        val unit = first(HevcNalType.TRAIL_R)
        val seg = HevcSliceSegment.parse(unit, sets).getOrThrow()
        val oldSps = sets.sps[0]!!
        val newSets = HevcParameterSets().apply {
            sets.vps.values.forEach { put(it) }
            sets.pps.values.forEach { put(it) }
            put(oldSps.copy(log2MaxPicOrderCntLsbMinus4 = oldSps.log2MaxPicOrderCntLsbMinus4 + 1))
        }
        val newHeader = seg.header.copy(slicePicOrderCntLsb = 2 * seg.header.slicePicOrderCntLsb)
        val nal = seg.toNal({ newSets.sliceContext(it, 0) }, newHeader)
        val back = HevcSliceSegment.parse(HevcNalUnit.parse(nal), newSets).getOrThrow()
        assertEquals(newHeader.slicePicOrderCntLsb, back.header.slicePicOrderCntLsb)
        assertEquals(newHeader, back.header)
        assertContentEquals(seg.rbsp.copyOfRange(seg.dataOffset, seg.rbsp.size), back.rbsp.copyOfRange(back.dataOffset, back.rbsp.size))
        // The SPS change itself round-trips too.
        assertContentEquals(newSets.sps[0]!!.toRbsp(), HevcSps.parse(newSets.sps[0]!!.toRbsp(), 0).getOrThrow().toRbsp())
    }

    private fun allSets(): HevcParameterSets = HevcParameterSets().also { s -> nals.filter { it.header.type in 32..34 }.forEach { s.accept(it) } }

    /** The sets of [base] with the VPS extension replaced by [ext] (and optionally layer-0 SPS ids rewritten via [spsMap]). */
    private fun withExtension(base: HevcParameterSets, ext: VpsExtension?, spsMap: (HevcSps) -> HevcSps = { it }) = HevcParameterSets().also { s ->
        base.vps.values.forEach { s.put(it.copy(extension = ext, extensionIssue = if (ext == null) "test" else null)) }
        base.sps.values.forEach { s.put(spsMap(it)) }
        base.pps.values.forEach { s.put(it) }
    }

    @Test fun refLayerPicsExcludedAtTemporalIdIsUnsupported() {
        val sets = allSets()
        val ext = sets.vps[0]!!.extension!!
        assertEquals(1, ext.numDirectRefLayers(6))
        val seg6 = HevcSliceSegment.parse(first(HevcNalType.IDR_W_RADL, 6), sets).getOrThrow()
        val header = seg6.header.copy(interLayerPredEnabled = true)
        val nal = HevcNalHeader(HevcNalType.IDR_W_RADL, 6, 2) // TemporalId 1
        val n = ext.layerIdInNuh.size
        // default_ref_layers_active_flag = 0, the reference layer usable at TemporalId 1: NumRefLayerPics = 1, parses fine.
        val usable = ext.copy(defaultRefLayersActive = false, subLayersVpsMaxMinus1 = List(n) { 1 }, maxTidIlRefPicsPlus1 = List(n) { List(n) { 7 } })
        val okSets = withExtension(sets, usable)
        assertEquals(1, okSets.sliceContext(header.ppsId, 6).numRefLayerPics(1))
        val w = BitWriter()
        HevcSliceHeader.write(header, nal, w, { okSets.sliceContext(it, 6) })
        val parsed = HevcSliceHeader.parse(w.toByteArray(), nal, okSets).getOrThrow().first
        assertEquals(1, parsed.numActiveRefLayerPics)
        assertTrue(parsed.interLayerPredEnabled)
        // Same bits, but max_tid_il_ref_pics_plus1 = 1 excludes the reference layer at TemporalId 1: NumRefLayerPics = 0.
        val excluded = usable.copy(maxTidIlRefPicsPlus1 = List(n) { List(n) { 1 } })
        val badSets = withExtension(sets, excluded)
        assertEquals(0, badSets.sliceContext(header.ppsId, 6).numRefLayerPics(1))
        val r = HevcSliceHeader.parse(w.toByteArray(), nal, badSets)
        assertTrue(r is ParseResult.Unsupported && "NumRefLayerPics" in r.reason, "$r")
        assertFailsWith<UnsupportedBitstreamException> { HevcSliceHeader.write(header, nal, BitWriter(), { badSets.sliceContext(it, 6) }) }
    }

    @Test fun singleLayerSpsUsedByEnhancementLayerFollowsVpsRepFormat() {
        val sets = allSets()
        val ext = sets.vps[0]!!.extension!!
        val base = sets.sps.values.first { it.nuhLayerId == 0 }
        // Rewrite the layer-6 slice's SPS as a layer-0 single-layer SPS, with a format that agrees with the VPS rep_format.
        val rep = ext.repFormatForLayer(6)
        val agreeing = base.copy(
            picWidthInLumaSamples = rep.picWidthInLumaSamples, picHeightInLumaSamples = rep.picHeightInLumaSamples,
            chromaFormatIdc = rep.chromaFormatIdc, separateColourPlane = rep.separateColourPlane,
            bitDepthLumaMinus8 = rep.bitDepthLumaMinus8, bitDepthChromaMinus8 = rep.bitDepthChromaMinus8,
            conformanceWindow = rep.conformanceWindow, confWinLeftOffset = rep.confWinLeftOffset, confWinRightOffset = rep.confWinRightOffset,
            confWinTopOffset = rep.confWinTopOffset, confWinBottomOffset = rep.confWinBottomOffset,
        )
        assertEquals(0, agreeing.nuhLayerId)
        assertEquals(rep.picWidthInLumaSamples, agreeing.format(sets.vps[0], 6).picWidthInLumaSamples)
        // A layer-0 SPS that disagrees with the VPS format is Unsupported for a layer > 0 slice, but fine for layer 0.
        val differing = agreeing.copy(picWidthInLumaSamples = rep.picWidthInLumaSamples + 16)
        assertEquals(differing.picWidthInLumaSamples, differing.format(sets.vps[0], 0).picWidthInLumaSamples)
        assertFailsWith<UnsupportedBitstreamException> { differing.format(sets.vps[0], 6) }
        assertFailsWith<UnsupportedBitstreamException> { agreeing.format(null, 6) }
    }

    @Test fun layerSetWithIdOutsideLayerIdInNuhIsUnsupported() {
        val vps = allSets().vps[0]!!
        assertNull(vps.extensionIssue)
        // Add to layer set 1 a nuh_layer_id the extension does not declare (same number of layer sets, so the bits the
        // extension parser reads before the layer sets are unchanged); the VPS extension is then not decoded.
        assertTrue(vps.numLayerSetsMinus1 >= 1)
        val stray = (1..vps.maxLayerId).first { id -> !vps.extension!!.layerIdInNuh.contains(id) }
        val bad = vps.copy(layerIdIncludedFlag = vps.layerIdIncludedFlag.mapIndexed { i, f ->
            if (i == 0) f.mapIndexed { id, v -> v || id == stray } else f
        })
        val reparsed = HevcVps.parse(bad.toRbsp()).getOrThrow()
        assertNull(reparsed.extension)
        assertTrue(reparsed.extensionIssue!!.contains("layer_id_in_nuh"), reparsed.extensionIssue)
    }

    @Test fun viewOrderIdxBeyondNumViewsIsMalformed() {
        val ext = allSets().vps[0]!!.extension!!
        assertTrue(ext.viewIdLen > 0, "fixture should signal view ids")
        val layer = ext.layerIdInNuh.last()
        assertEquals(ext.viewIdVal[ext.viewOrderIdx(layer)], ext.viewId(layer))
        val short = ext.copy(viewIdVal = ext.viewIdVal.take(ext.viewOrderIdx(layer)))
        assertFailsWith<BitstreamException> { short.viewId(layer) }
        assertEquals(0, ext.copy(viewIdLen = 0, viewIdVal = emptyList()).viewId(layer))
    }
}

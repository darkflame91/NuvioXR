package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitWriter
import com.nuvio.xr.bitstream.BitString
import com.nuvio.xr.bitstream.ParseResult
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * MV-HEVC -> single-layer rewrite ([MvHevcRewriter]): structural checks on the fixtures (every build) and the full
 * test media (when present). Sample-exactness is checked against FFmpeg by xr-scripts/mvhevc-verify.sh; here every
 * output slice must parse as single-layer HEVC, carry the expected POC, and its reference picture lists must hold the
 * same pictures in the same order as the MV-HEVC lists of the input slice (derived independently below from F.8.3.4).
 */
class MvHevcRewriterTest {
    /** A reference picture: access unit POC delta from the current access unit, and kind (0 base, 1 copy / inter-layer, 2 second view). */
    private data class Ref(val auDelta: Int, val kind: Int)

    private class Rewrite(val rw: MvHevcRewriter, val config: List<ByteArray>, val input: List<List<ByteArray>>, val output: List<List<List<ByteArray>>>)

    private fun accessUnits(s: TestStream): List<List<ByteArray>> = if (s.hvcC == null) HevcAccessUnits.split(s.accessUnits.flatten()) else s.accessUnits

    private fun rewrite(config: List<ByteArray>, aus: List<List<ByteArray>>, options: MvHevcRewriter.Options = MvHevcRewriter.Options()): Rewrite {
        val rw = MvHevcRewriter(options)
        rw.acceptParameterSets(config).getOrThrow()
        return Rewrite(rw, config, aus, aus.map { rw.rewrite(it).getOrThrow() })
    }

    private fun rewrite(s: TestStream, options: MvHevcRewriter.Options = MvHevcRewriter.Options()) = rewrite(s.configNals, accessUnits(s), options)

    private fun fixture(i: Int) = MvHevcMedia.fixtureStream(MvHevcMedia.items[i])

    // ---- Reference list derivation, written from the spec independently of the rewriter ----

    private fun cycle(groups: List<List<Ref>>, n: Int): List<Ref> {
        val out = ArrayList<Ref>()
        while (out.size < n) for (g in groups) for (x in g) if (out.size < n) out += x
        return out
    }

    /** Final lists from the RPS groups: MV-HEVC (F.8.3.4, inter-layer picture in RefPicSetInterLayer0) or single-layer (8.3.4). */
    private fun lists(h: HevcSliceHeader, before: List<Ref>, after: List<Ref>, lt: List<Ref>, il: List<Ref>): Pair<List<Ref>, List<Ref>> {
        val total = before.size + after.size + lt.size + il.size
        assertEquals(h.numPicTotalCurr, total, "NumPicTotalCurr")
        val t0 = cycle(listOf(before, il, after, lt), maxOf(h.numRefIdxL0ActiveMinus1 + 1, total))
        val l0 = (0..h.numRefIdxL0ActiveMinus1).map { t0[if (h.refPicListModificationFlagL0) h.listEntryL0[it] else it] }
        if (!h.isB) return l0 to emptyList()
        val t1 = cycle(listOf(after, before, lt, il), maxOf(h.numRefIdxL1ActiveMinus1 + 1, total))
        return l0 to (0..h.numRefIdxL1ActiveMinus1).map { t1[if (h.refPicListModificationFlagL1) h.listEntryL1[it] else it] }
    }

    private fun inputLists(s: HevcSliceSegment, sps: HevcSps, copies: Boolean): Pair<List<Ref>, List<Ref>> {
        val kind = if (s.nal.layerId == 0) 0 else 2
        val rps = s.header.activeShortTermRps(s.nal, sps)
        val before = rps?.let { r -> r.deltaPocS0.indices.filter { r.usedByCurrPicS0[it] }.map { Ref(r.deltaPocS0[it], kind) } } ?: emptyList()
        val after = rps?.let { r -> r.deltaPocS1.indices.filter { r.usedByCurrPicS1[it] }.map { Ref(r.deltaPocS1[it], kind) } } ?: emptyList()
        val il = if (s.header.numActiveRefLayerPics > 0) listOf(Ref(0, if (copies) 1 else 0)) else emptyList()
        return lists(s.header, before, after, emptyList(), il)
    }

    /** [offset]: the current picture's output POC offset within its access unit; [scale]: 4 with copies, 2 without. */
    private fun outputLists(s: HevcSliceSegment, sps: HevcSps, scale: Int, offset: Int): Pair<List<Ref>, List<Ref>> {
        fun ref(delta: Int): Ref {
            val o = offset + delta
            val pos = Math.floorMod(o, scale)
            val kind = if (scale == 4) pos else 2 * pos
            assertTrue(kind <= 2, "reference at an unused POC offset")
            return Ref(Math.floorDiv(o, scale), kind)
        }
        val h = s.header
        val rps = h.activeShortTermRps(s.nal, sps)!!
        val before = rps.deltaPocS0.indices.filter { rps.usedByCurrPicS0[it] }.map { ref(rps.deltaPocS0[it]) }
        val after = rps.deltaPocS1.indices.filter { rps.usedByCurrPicS1[it] }.map { ref(rps.deltaPocS1[it]) }
        val max = 1 shl sps.log2MaxPicOrderCntLsb
        val lt = (0 until h.numLongTermPics).filter { h.usedByCurrPicLtFlag[it] }.map {
            var d = Math.floorMod(h.pocLsbLt[it] - h.slicePicOrderCntLsb, max)
            if (d >= max / 2) d -= max
            ref(d)
        }
        return lists(h, before, after, lt, emptyList())
    }

    /**
     * Walks input and output in step: every output NAL unit has nuh_layer_id 0 and parses; output POC LSBs are
     * scale * L + offset; inter slices have the same reference pictures in the same list positions. Returns the
     * number of checked inter slices.
     */
    private fun checkStructure(r: Rewrite, copies: Boolean = true): Int {
        val scale = if (copies) 4 else 2
        val inSets = HevcParameterSets()
        r.config.forEach { inSets.accept(HevcNalUnit.parse(it)).getOrThrow() }
        val outSets = HevcParameterSets()
        var checked = 0
        for ((n, au) in r.input.withIndex()) {
            val inSlices = ArrayList<HevcSliceSegment>()
            for (b in au) {
                val nal = HevcNalUnit.parse(b)
                if (nal.header.type in 32..34) inSets.accept(nal).getOrThrow()
                if (HevcNalType.isSlice(nal.header.type)) inSlices += HevcSliceSegment.parse(nal, inSets).getOrThrow()
            }
            val outAus = r.output[n]
            val base = inSlices.filter { it.nal.layerId == 0 }
            val second = inSlices.filter { it.nal.layerId != 0 }
            val hasCopy = copies && second[0].header.numActiveRefLayerPics > 0
            assertEquals(if (hasCopy) 3 else 2, outAus.size, "AU $n: output access units")
            val groups = listOf(0 to base, 2 to second)
            val outSlicesByAu = outAus.map { outAu ->
                outAu.mapNotNull { b ->
                    val nal = HevcNalUnit.parse(b)
                    assertEquals(0, nal.header.layerId, "AU $n: output nuh_layer_id")
                    if (nal.header.type in 32..34) outSets.accept(nal).getOrThrow()
                    if (HevcNalType.isVcl(nal.header.type)) HevcSliceSegment.parse(nal, outSets).getOrThrow() else null
                }
            }
            val lsb = base[0].header.slicePicOrderCntLsb
            if (hasCopy) {
                val c = outSlicesByAu[1].single()
                assertEquals(HevcCopyPicture.PPS_ID, c.header.ppsId)
                assertFalse(c.header.picOutputFlag, "copy is not output")
                assertEquals(scale * lsb + 1, c.header.slicePicOrderCntLsb)
                val cSps = outSets.sps[outSets.pps[c.header.ppsId]!!.spsId]!!
                assertEquals(listOf(Ref(0, 0)), outputLists(c, cSps, scale, 1).first, "copy references its base picture")
            }
            for ((offset, ins) in groups) {
                val outs = outSlicesByAu[if (offset == 0) 0 else outAus.size - 1]
                assertEquals(ins.size, outs.size, "AU $n: slices of view offset $offset")
                for ((i, o) in outs.withIndex()) {
                    val inSeg = ins[i]
                    val outOffset = if (offset == 0) 0 else scale / 2
                    if (offset != 0) assertFalse(HevcNalType.isIrap(o.nal.type), "AU $n: second view is not IRAP in the output")
                    if (!o.header.dependentSliceSegment && !HevcNalType.isIdr(o.nal.type)) {
                        assertEquals(scale * lsb + outOffset, o.header.slicePicOrderCntLsb, "AU $n: output POC LSB")
                    }
                    if (o.header.dependentSliceSegment || o.header.isIntra) continue
                    val inSps = inSets.sps[inSets.pps[inSeg.header.ppsId]!!.spsId]!!
                    val outSps = outSets.sps[outSets.pps[o.header.ppsId]!!.spsId]!!
                    assertEquals(inputLists(inSeg, inSps, copies), outputLists(o, outSps, scale, outOffset), "AU $n view offset $offset slice $i: reference lists")
                    checked++
                }
            }
        }
        return checked
    }

    // ---- Fixtures ----

    @Test fun fixtureMvhevc1080p() {
        val r = rewrite(fixture(0))
        assertTrue(checkStructure(r) > 0)
        val v = r.rw.views!!
        assertEquals(listOf(0, 1, 0, 1), listOf(v.baseLayerId, v.secondLayerId, v.baseViewId, v.secondViewId))
        val o = r.rw.outputSets!!
        assertEquals(13, o.sps.log2MaxPicOrderCntLsb)
        assertEquals(listOf(10), o.sps.maxDecPicBufferingMinus1, "5 + 5 + copy")
        assertEquals(listOf(4), o.sps.maxNumReorderPics)
        assertEquals(150, o.sps.profileTierLevel!!.generalLevelIdc, "1080p with an 11-picture DPB needs level 5")
        assertTrue(o.sps.longTermRefPicsPresent)
        assertTrue(o.sps.shortTermRefPicSets.isEmpty())
        assertEquals(o.sps.profileTierLevel!!.generalLevelIdc, o.vps.profileTierLevel.generalLevelIdc)
        assertEquals(0, o.vps.maxLayersMinus1)
        assertTrue(o.pps.values.all { it.spsId == o.sps.spsId })
        assertTrue(o.pps.filterKeys { it != HevcCopyPicture.PPS_ID }.values.all { it.listsModificationPresent })
        assertTrue(o.pps.getValue(HevcCopyPicture.PPS_ID).outputFlagPresent)
        // Parameter sets only before the first output picture (out-of-band input).
        val ps = r.output.flatten().map { au -> au.count { HevcNalHeader.parse(it).type in 32..34 } }
        assertTrue(ps[0] == 2 + o.pps.size && ps.drop(1).all { it == 0 }, "parameter sets $ps")
    }

    @Test fun fixtureFateMultiview() {
        val r = rewrite(fixture(1))
        assertTrue(checkStructure(r) > 0)
        // First AU: base IDR_N_LP + layer-1 CRA (P from the inter-layer reference) -> IDR + copy + TRAIL_R.
        val types = r.output[0].map { au -> HevcNalHeader.parse(au.last()).type }
        assertEquals(listOf(HevcNalType.IDR_N_LP, HevcNalType.TRAIL_R, HevcNalType.TRAIL_R), types)
    }

    @Test fun fixtureFramePackingAnnexB() {
        val s = fixture(2)
        val aus = accessUnits(s)
        assertEquals(5, aus.size, "Annex B access units")
        val r = rewrite(s)
        assertTrue(checkStructure(r) > 0)
        val v = r.rw.views!!
        assertEquals(0 to 6, v.baseLayerId to v.secondLayerId)
        assertEquals(1 to 0, v.baseViewId to v.secondViewId, "layer 0 carries view id 1")
        assertEquals(null, v.baseIsLeft)
        // Base TRAIL_N pictures used for inter-layer prediction become TRAIL_R; the second view keeps its N / R class.
        val inTypes = aus.map { au -> au.map { HevcNalHeader.parse(it) }.filter { HevcNalType.isVcl(it.type) }.map { it.layerId to it.type }.distinct() }
        assertTrue(inTypes.any { it.contains(0 to HevcNalType.TRAIL_N) })
        val baseOut = r.output.map { HevcNalHeader.parse(it[0].last()).type }
        assertFalse(baseOut.contains(HevcNalType.TRAIL_N))
        val secondOut = r.output.map { HevcNalHeader.parse(it.last().last()).type }
        assertTrue(secondOut.contains(HevcNalType.TRAIL_N))
    }

    @Test fun fixturesWithoutCopies() {
        for (i in 0..2) {
            val r = rewrite(fixture(i), MvHevcRewriter.Options(interLayerCopies = false))
            assertTrue(checkStructure(r, copies = false) > 0)
            assertEquals(0, r.rw.stats.copyPictures)
            assertEquals(r.rw.outputSets!!.sps.log2MaxPicOrderCntLsb, if (i == 2) 9 else 12)
            assertFalse(r.rw.outputSets!!.sps.longTermRefPicsPresent)
        }
    }

    @Test fun outputConfigRecord() {
        val s = fixture(0)
        val r = rewrite(s)
        val rec = HevcConfigRecord.parse(s.hvcC!!, false).getOrThrow()
        val out = r.rw.outputConfigRecord(rec)
        val back = HevcConfigRecord.parse(out.toBytes(), false).getOrThrow()
        assertEquals(150, back.generalLevelIdc)
        assertEquals(listOf(HevcNalType.VPS, HevcNalType.SPS, HevcNalType.PPS), back.arrays.map { it.nalUnitType }.take(3))
        assertContentEquals(r.rw.outputSets!!.nalUnits[1], back.arrays[1].nalUnits.single())
    }

    /** HF10: the user's 4K DV MV-HEVC MP4 has 0x80 after a parameter set's own trailing bits; it cost the whole 3D picture. */
    @Test fun parameterSetsWithASecondTrailingByteAreAccepted() {
        val s = fixture(0)
        val clean = rewrite(s)
        val r = rewrite(s.configNals.map { if (HevcNalHeader.parse(it).type in 32..34) it + 0x80.toByte() else it }, accessUnits(s))
        assertTrue(r.rw.parameterSetNotes.isNotEmpty())
        assertTrue(clean.rw.parameterSetNotes.isEmpty(), clean.rw.parameterSetNotes.toString())
        assertEquals(clean.output.flatten().flatten().map { it.toList() }, r.output.flatten().flatten().map { it.toList() })
    }

    /** HF10: each output picture carries a Dolby Vision RPU of its own (the copy picture none). */
    @Test fun dolbyVisionRpuGoesToBothViews() {
        val s = fixture(0)
        fun rpu(tag: Int, layer: Int = 0) = byteArrayOf(0x7C, ((layer shl 3) or 1).toByte(), 0x19, tag.toByte(), 0x80.toByte())
        fun last(aus: List<List<ByteArray>>) = aus.map { au -> au.filter { HevcNalHeader.parse(it).type == HevcNalType.DOVI_RPU }.map { it[3].toInt() } }
        val aus = accessUnits(s)
        val one = rewrite(s.configNals, aus.map { it + rpu(1) }).output[0]
        assertEquals(listOf(listOf(1), emptyList(), listOf(1)), last(one))
        for (layer in 0..1) {
            val two = rewrite(s.configNals, aus.map { it + rpu(1) + rpu(2, layer) }).output[0]
            assertEquals(listOf(listOf(1), emptyList(), listOf(2)), last(two))
            assertTrue(two.flatten().all { HevcNalHeader.parse(it).layerId == 0 })
        }
    }

    // ---- Unsupported input ----

    @Test fun accessUnitWithoutSecondViewIsUnsupportedAndSticky() {
        val s = fixture(1)
        val aus = accessUnits(s)
        val rw = MvHevcRewriter()
        rw.acceptParameterSets(s.configNals).getOrThrow()
        assertIs<ParseResult.Ok<*>>(rw.rewrite(aus[0]))
        val baseOnly = aus[1].filter { HevcNalHeader.parse(it).layerId == 0 }
        val r = rw.rewrite(baseOnly)
        assertIs<ParseResult.Unsupported>(r)
        assertTrue(r.reason.contains("second-view"), r.reason)
        assertEquals(r, rw.rewrite(aus[2]), "after a failure every call returns it")
    }

    @Test fun reservedCopyPpsIdIsUnsupported() {
        val s = fixture(1)
        val pps = s.configNals.map { HevcNalUnit.parse(it) }.first { it.header.type == HevcNalType.PPS }
        val p63 = HevcPps.parse(pps.rbsp, 0).getOrThrow().copy(ppsId = HevcCopyPicture.PPS_ID)
        val config = s.configNals + HevcNalUnit.toBytes(pps.header, p63.toRbsp())
        val rw = MvHevcRewriter()
        rw.acceptParameterSets(config).getOrThrow()
        assertIs<ParseResult.Unsupported>(rw.rewrite(accessUnits(s)[0]))
        val rw2 = MvHevcRewriter(MvHevcRewriter.Options(interLayerCopies = false))
        rw2.acceptParameterSets(config).getOrThrow()
        assertIs<ParseResult.Ok<*>>(rw2.rewrite(accessUnits(s)[0]), "without copies PPS 63 is free")
    }

    /**
     * The stream with changed parameter sets and slice headers, re-serialized consistently: [sps] maps every SPS,
     * [header] every independent slice header (layer, AU index, header).
     */
    private fun mutate(s: TestStream, sps: (HevcSps) -> HevcSps, header: (Int, Int, HevcSliceHeader) -> HevcSliceHeader = { _, _, h -> h }): Pair<List<ByteArray>, List<List<ByteArray>>> {
        val inSets = HevcParameterSets()
        val outSets = HevcParameterSets()
        fun conv(b: ByteArray, au: Int): ByteArray {
            val nal = HevcNalUnit.parse(b)
            if (nal.header.type in 32..34) {
                val v = inSets.accept(nal).getOrThrow()
                val out = if (v is HevcSps) HevcNalUnit.toBytes(nal.header, sps(v).toRbsp()) else b
                outSets.accept(HevcNalUnit.parse(out)).getOrThrow()
                return out
            }
            if (!HevcNalType.isSlice(nal.header.type)) return b
            val seg = HevcSliceSegment.parse(nal, inSets).getOrThrow()
            val h = if (seg.header.dependentSliceSegment) seg.header else header(nal.header.layerId, au, seg.header)
            return seg.toNal({ outSets.sliceContext(it, nal.header.layerId) }, h)
        }
        val config = s.configNals.map { conv(it, -1) }
        return config to accessUnits(s).mapIndexed { i, au -> au.map { conv(it, i) } }
    }

    @Test fun pocLsbWithoutRoomIsUnsupported() {
        val (config, aus) = mutate(fixture(0), { it.copy(log2MaxPicOrderCntLsbMinus4 = 11) })
        val rw = MvHevcRewriter()
        rw.acceptParameterSets(config).getOrThrow()
        val r = rw.rewrite(aus[0])
        assertIs<ParseResult.Unsupported>(r)
        assertTrue(r.reason.contains("POC LSB"), r.reason)
        // Without copies one more bit fits (15 -> 16 bits).
        val r2 = rewrite(config, aus, MvHevcRewriter.Options(interLayerCopies = false))
        assertEquals(16, r2.rw.outputSets!!.sps.log2MaxPicOrderCntLsb)
        assertTrue(checkStructure(r2, copies = false) > 0)
    }

    /**
     * [nal], a VPS, with both layers' max_vps_dec_pic_buffering_minus1 of the two-layer output layer set replaced by
     * [minus1] (the extension is kept verbatim, so the two ue(v) codes are found in its bits).
     */
    private fun withOlsDpb(nal: ByteArray, minus1: Int): ByteArray {
        fun ue(v: Int) = Integer.toBinaryString(v + 1).let { "0".repeat(it.length - 1) + it }
        fun dpb(vps: HevcVps) = vps.extension!!.outputLayerSets.first { it.layerIds.size == 2 }.maxVpsDecPicBufferingMinus1[0]
        val unit = HevcNalUnit.parse(nal)
        val vps = HevcVps.parse(unit.rbsp).getOrThrow()
        val ext = vps.extensionBits!!
        val bits = (0 until ext.bitLength).joinToString("") { ext.bit(it).toString() }
        val old = dpb(vps).joinToString("") { ue(it!!) }
        var at = bits.indexOf(old)
        while (at >= 0) {
            val changed = bits.substring(0, at) + ue(minus1).repeat(2) + bits.substring(at + old.length)
            val bytes = ByteArray((changed.length + 7) / 8)
            changed.forEachIndexed { i, c -> if (c == '1') bytes[i / 8] = (bytes[i / 8].toInt() or (0x80 ushr (i % 8))).toByte() }
            val out = HevcNalUnit.toBytes(unit.header, vps.copy(extensionBits = BitString(bytes, changed.length)).toRbsp())
            val back = HevcVps.parse(HevcNalUnit.parse(out).rbsp).getOrNull()
            if (back?.extension != null && dpb(back) == listOf(minus1, minus1)) return out
            at = bits.indexOf(old, at + 1)
        }
        error("dpb_size() of the two-layer output layer set not found")
    }

    /** BL15: base + second view + copy pictures over HEVC's 16 are capped and reported; the stream still plays in 3D. */
    @Test fun overDeclaredDpbIsStillRewrittenAndReported() {
        val s = fixture(0)
        fun reported(pictures: Int, copies: Boolean): Int {
            fun change(nal: ByteArray) =
                if (HevcNalHeader.parse(nal).type == HevcNalType.VPS) withOlsDpb(nal, pictures - 1) else nal
            val rw = MvHevcRewriter(MvHevcRewriter.Options(interLayerCopies = copies))
            rw.acceptParameterSets(s.configNals.map(::change)).getOrThrow()
            assertIs<ParseResult.Ok<*>>(rw.rewrite(accessUnits(s)[0].map(::change)))
            assertTrue(rw.outputSets!!.sps.maxDecPicBufferingMinus1.last() <= 15)
            return rw.stats.dpbDeclaredOver16
        }
        assertEquals(0, reported(7, copies = true))  // 7 + 7 + 1 = 15
        assertEquals(17, reported(8, copies = true))
        assertEquals(0, reported(8, copies = false))  // 8 + 8 = 16
        assertEquals(18, reported(9, copies = false))
    }

    /**
     * HF22: a 4K film that declares max_num_reorder 3 and max_latency_increase_plus1 5 (a picture waits for at most 7 others).
     * The copy pictures count as well, so a doubled limit put one picture in eight out before its turn. No limit is written.
     */
    @Test fun outputLatencyIsNotLimited() {
        val sets = listOf(
            "40010c11ffff022000000300b00000030000030096988605700000030010000003018f9620002116939311000003005ec400000300004b4687800438" +
                "522431887e9080",
            "420101022000000300b00000030000030096a001e020021c4d94621a490a5d9bfff9220b087fffffffffffffff9bfffffffffffffff90820b087ffff" +
                "fffffffffffcdfffffffffffffffe42082c21fffffffffffffffe4af014612201f6c9f3c78f4",
            "4401c5724d8eda8050",
            "4e01b004040d002080",
            "42090e85924296b37fff2441610ffffffffffffffff37fffffffffffffff21041610ffffffffffffffff9bfffffffffffffffc84105843ffffffffff" +
                "fffffc95a808",
            "4409485724d8eda805",
        ).map { h -> h.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
        val input = HevcParameterSets()
        sets.map { HevcNalUnit.parse(it) }.filter { it.header.type in 32..34 }.forEach { input.accept(it).getOrThrow() }
        val (base, second) = input.sps.values.sortedBy { it.nuhLayerId }
        assertEquals(listOf(3) to listOf(5L), base.maxNumReorderPics to base.maxLatencyIncreasePlus1)
        val o = MvHevcRewriter(MvHevcRewriter.Options(frameRate = 24.0)).buildOutput(input.vps.values.single(), base, second)
        assertEquals(listOf(6), o.sps.maxNumReorderPics)
        assertEquals(listOf(0L), o.sps.maxLatencyIncreasePlus1)
        assertEquals(listOf(0L), o.vps.maxLatencyIncreasePlus1)
    }

    @Test fun secondViewSpsDifferenceAffectingSliceDataIsUnsupported() {
        val (config, aus) = mutate(fixture(0), { if (it.nuhLayerId > 0) it.copy(ampEnabled = !it.ampEnabled) else it })
        val rw = MvHevcRewriter()
        rw.acceptParameterSets(config).getOrThrow()
        val r = rw.rewrite(aus[0])
        assertIs<ParseResult.Unsupported>(r)
        assertTrue(r.reason.contains("amp_enabled_flag"), r.reason)
    }

    @Test fun longTermReferencePicturesAreUnsupported() {
        val ltSps = { sps: HevcSps -> sps.copy(longTermRefPicsPresent = true) }
        // long_term_ref_pics_present_flag alone (no long-term picture used) is fine.
        val (config, aus) = mutate(fixture(0), ltSps)
        assertTrue(checkStructure(rewrite(config, aus)) > 0)
        val (config2, aus2) = mutate(fixture(0), ltSps) { layer, au, h ->
            if (layer == 0 && au == 2 && !h.isIntra) h.copy(
                numLongTermPics = 1, ltIdxSps = listOf(0), pocLsbLt = listOf(0), usedByCurrPicLtFlag = listOf(false),
                deltaPocMsbPresent = listOf(false), deltaPocMsbCycleLt = listOf(0),
            ) else h
        }
        val rw = MvHevcRewriter()
        rw.acceptParameterSets(config2).getOrThrow()
        assertIs<ParseResult.Ok<*>>(rw.rewrite(aus2[0]))
        assertIs<ParseResult.Ok<*>>(rw.rewrite(aus2[1]))
        val r = rw.rewrite(aus2[2])
        assertIs<ParseResult.Unsupported>(r)
        assertTrue(r.reason.contains("long-term"), r.reason)
    }

    // ---- Pieces ----

    @Test fun seiSplitJoinAndReferenceDisplays() {
        val w = BitWriter()
        w.writeUe(31); w.writeFlag(false); w.writeUe(0); w.writeUe(1); w.writeUe(0); w.writeBits(0, 6); w.writeBits(0, 1); w.writeFlag(false); w.writeFlag(false)
        while (!w.byteAligned) w.writeBit(0)
        val tdrdi = w.toByteArray()
        val payload5 = ByteArray(300) { (it * 7).toByte() }
        val rbsp = byteArrayOf(0, 1, 0x55) + byteArrayOf(5, 0xFF.toByte(), (300 - 255).toByte()) + payload5 +
            byteArrayOf(176.toByte(), tdrdi.size.toByte()) + tdrdi + byteArrayOf(0x80.toByte())
        val msgs = HevcSei.split(rbsp)
        assertEquals(listOf(0, 5, 176), msgs.map { it.payloadType })
        assertContentEquals(payload5, msgs[1].payload())
        assertContentEquals(rbsp, HevcSei.join(msgs))
        assertEquals(1 to 0, HevcSei.referenceDisplayViewIds(msgs[2].payload()))
    }

    @Test fun levels() {
        val p1080 = 1920L * 1088
        assertEquals(6, HevcLevels.maxDpbSize(HevcLevels.byIdc(123)!!, p1080))
        assertEquals(16, HevcLevels.maxDpbSize(HevcLevels.byIdc(150)!!, p1080))
        assertEquals(123, HevcLevels.outputLevel(120, p1080, 6, null), "4.0 at double rate: 4.1")
        assertEquals(150, HevcLevels.outputLevel(120, p1080, 11, null), "DPB 11 at 1080p: level 5")
        assertEquals(123, HevcLevels.outputLevel(93, p1080, 6, (p1080 * 60).toLong()), "1080p60 from fps")
        assertEquals(0, HevcLevels.outputLevel(0, 128L * 128, 11, null), "unspecified level kept")
        assertEquals(153, HevcLevels.outputLevel(123, p1080, 11, null, 3), "4.1 with copies: 3x 4.1's MaxLumaSr needs 5.1")
        assertEquals(150, HevcLevels.outputLevel(123, p1080, 11, p1080 * 90), "1080p30 with copies: 90 decoded pictures/s")
    }

    @Test fun mvScaling() {
        assertEquals(256, MvScaling.distScaleFactor(1, 1))
        assertEquals(128, MvScaling.distScaleFactor(1, 2))
        assertFalse(MvScaling.differsWhenScaled(1, 2, 2))
        assertTrue(MvScaling.differsWhenScaled(8, -7, 2))
        assertTrue(MvScaling.differsWhenScaled(8, -3, 4))
    }

    /** Arithmetic decoder of H.265 §9.3.4.3 (decision, terminate), for checking [CabacEncoder]. */
    private class CabacDecoder(private val r: BitReader) {
        private var range = 510
        private var offset = r.readBits(9)

        fun decision(c: CabacEncoder.Context): Int {
            val lps = CabacEncoder.RANGE_TAB_LPS[c.state][(range shr 6) and 3]
            range -= lps
            val bin: Int
            if (offset >= range) {
                bin = 1 - c.mps
                offset -= range
                range = lps
                if (c.state == 0) c.mps = 1 - c.mps
                c.state = CabacEncoder.TRANS_IDX_LPS[c.state]
            } else {
                bin = c.mps
                if (c.state < 62) c.state++
            }
            while (range < 256) { range = range shl 1; offset = (offset shl 1) or r.readBit() }
            return bin
        }

        fun terminate(): Int {
            range -= 2
            if (offset >= range) return 1
            while (range < 256) { range = range shl 1; offset = (offset shl 1) or r.readBit() }
            return 0
        }
    }

    @Test fun cabacRoundTrip() {
        val rnd = Random(7)
        repeat(20) { round ->
            val inits = List(4) { rnd.nextInt(256) }
            val bins = List(200 + rnd.nextInt(2000)) { (rnd.nextInt(4)) to (if (rnd.nextInt(10) < 8) 1 else 0) }
            val w = BitWriter()
            val enc = CabacEncoder(w)
            val ctx = inits.map { enc.context(it, 26) }
            for ((k, bin) in bins.withIndex()) {
                enc.decision(ctx[bin.first], bin.second)
                if (k % 97 == 96) enc.terminate(0)
            }
            enc.terminate(1)
            while (!w.byteAligned) w.writeBit(0)
            val data = w.toByteArray()
            val r = BitReader(data)
            val dec = CabacDecoder(r)
            val dctx = inits.map { enc.context(it, 26) }
            for ((k, bin) in bins.withIndex()) {
                assertEquals(bin.second, dec.decision(dctx[bin.first]), "round $round bin $k")
                if (k % 97 == 96) assertEquals(0, dec.terminate())
            }
            assertEquals(1, dec.terminate())
            // After the terminating bin the decoder has read up to the encoder's last flushed bit, which is the
            // rbsp_stop_one_bit; only alignment zeros follow.
            val stop = r.position - 1
            assertEquals(1, (data[stop / 8].toInt() ushr (7 - stop % 8)) and 1, "round $round: stop bit")
            assertTrue((r.position until data.size * 8).all { (data[it / 8].toInt() ushr (7 - it % 8)) and 1 == 0 }, "round $round: zero padding")
        }
    }

    @Test fun copyPictureSlice() {
        val r = rewrite(fixture(2))
        val o = r.rw.outputSets!!
        val copyNal = r.output[1][1].single()
        val sets = HevcParameterSets()
        o.nalUnits.forEach { sets.accept(HevcNalUnit.parse(it)).getOrThrow() }
        val seg = HevcSliceSegment.parse(HevcNalUnit.parse(copyNal), sets).getOrThrow()
        assertEquals(HevcSliceType.P, seg.header.sliceType)
        assertEquals(4, seg.header.fiveMinusMaxNumMergeCand, "MaxNumMergeCand 1")
        assertEquals(listOf(-1), seg.header.shortTermRefPicSet!!.deltaPocS0.filterIndexed { i, _ -> seg.header.shortTermRefPicSet!!.usedByCurrPicS0[i] })
        // 128x128, CTB 64: four CTUs, each split_cu_flag 0 + cu_skip_flag 1 + end_of_slice_segment_flag: a few bytes.
        assertTrue(seg.rbsp.size - seg.dataOffset in 1..8, "copy slice data ${seg.rbsp.size - seg.dataOffset} bytes")
    }

    // ---- Full media (skipped when absent) ----

    private fun media(i: Int): Rewrite {
        val s = MvHevcMedia.fullStream(MvHevcMedia.items[i])
        assumeTrue("test media ${MvHevcMedia.items[i].path} not present", s != null)
        return rewrite(s!!)
    }

    @Test fun mediaMvhevc1080p() {
        val r = media(0)
        assertEquals(900 * 2, r.rw.stats.outputPictures)
        assertEquals(900, r.rw.stats.copyPictures)
        assertEquals(0, r.rw.stats.ilpCollocatedSlices)
        assertEquals(0, r.rw.stats.scalingRiskPictures)
        assertEquals(true, r.rw.views!!.baseIsLeft, "the 1080p sample signals base = left (FFmpeg: view_pos_available 1,2)")
        assertTrue(checkStructure(r) > 1500)
    }

    @Test fun mediaFateMultiview() {
        val r = media(1)
        assertEquals(22, r.rw.stats.outputPictures)
        assertEquals(false, r.rw.views!!.baseIsLeft, "FATE multiview.mov signals base = right (FFmpeg: view_pos_available 2,1)")
        assertTrue(checkStructure(r) > 0)
    }

    @Test fun mediaFramePackingAnnexB() {
        val r = media(2)
        assertEquals(10, r.rw.stats.outputPictures)
        assertTrue(checkStructure(r) > 0)
    }
}

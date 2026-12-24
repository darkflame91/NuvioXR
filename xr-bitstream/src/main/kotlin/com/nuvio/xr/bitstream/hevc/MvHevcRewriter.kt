package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitstreamException
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported

/**
 * Which nuh_layer_id carries which view (vps_extension()), and, when the bitstream signals it in a
 * three_dimensional_reference_displays_info SEI, which view is the left eye. Layer 0 is not necessarily the left view
 * (the FFmpeg FATE frame-packing sample has view ids 1 / 0 for layers 0 / 6).
 */
data class MvHevcViews(
    val baseLayerId: Int,
    val secondLayerId: Int,
    val baseViewId: Int,
    val secondViewId: Int,
    val leftViewId: Int? = null,
    val rightViewId: Int? = null,
) {
    /** true: the base view is the left eye; false: the right eye; null: not signalled in the bitstream (use container metadata). */
    val baseIsLeft: Boolean?
        get() = when {
            leftViewId == baseViewId && rightViewId == secondViewId -> true
            leftViewId == secondViewId && rightViewId == baseViewId -> false
            else -> null
        }
}

/** Counters of an [MvHevcRewriter] run; the `ilp*` and `scaling*` ones are diagnostics for classifying mismatches. */
class MvHevcRewriteStats {
    var accessUnits = 0
    var outputPictures = 0
    var listModifiedSlices = 0
    /** Copy pictures inserted (one per access unit whose second view uses inter-layer prediction, with copies on). */
    var copyPictures = 0
    var droppedSeiMessages = 0
    var droppedNalUnits = 0
    /** Second-view slices whose collocated picture (TMVP) is the inter-layer reference. */
    var ilpCollocatedSlices = 0
    /** Second-view slices whose reference lists hold the inter-layer reference and temporal references (see [MvHevcRewriter]). */
    var ilpMixedSlices = 0
    /** Pictures where a POC distance pair could scale a motion vector differently once POCs are doubled (see [MvScaling]). */
    var scalingRiskPictures = 0
    /** BL15: pictures the two views (and the copy) declare together when above HEVC's 16, which caps the output; else 0. */
    var dpbDeclaredOver16 = 0

    override fun toString(): String =
        "accessUnits=$accessUnits outputPictures=$outputPictures copyPictures=$copyPictures listModifiedSlices=$listModifiedSlices " +
            "droppedSeiMessages=$droppedSeiMessages droppedNalUnits=$droppedNalUnits ilpCollocatedSlices=$ilpCollocatedSlices " +
            "ilpMixedSlices=$ilpMixedSlices scalingRiskPictures=$scalingRiskPictures dpbDeclaredOver16=$dpbDeclaredOver16"
}

/**
 * MV-HEVC (two views, H.265 Annex G) -> single-layer HEVC at twice the output picture rate, without decoding (D5).
 * Every access unit with picture order count P becomes, all with nuh_layer_id 0: the base view at POC 4P; a copy of
 * the base picture at POC 4P + 1 ([HevcCopyPicture], pic_output_flag 0, only when the second view uses inter-layer
 * prediction); the second view at POC 4P + 2. Output order alternates base / second view. Slice data is copied
 * unchanged; what is rewritten:
 *
 * - **Parameter sets:** the base VPS / SPS (two more POC LSB bits, DPB sizes of both layers summed plus the copy,
 *   reorder doubled, no latency limit, level raised for the double rate, VUI / VPS timing at twice the rate, HRD and the
 *   multi-layer extensions removed, no SPS RPS sets, long_term_ref_pics_present_flag 1); every PPS with
 *   nuh_layer_id 0, its SPS id mapped to the base SPS, lists_modification_present_flag 1, no extra slice header bits,
 *   no slice header extension; the copy PPS ([HevcCopyPicture.PPS_ID]).
 * - **Slice headers:** POC LSB 4L / 4L + 2; an explicit short-term RPS that also keeps the other view's reference
 *   pictures (as unused by the current picture). The second view references the copy as a **long-term** picture:
 *   MV-HEVC marks the inter-layer reference picture "used for long-term reference" while the second view is decoded
 *   (F.8.1), which changes motion vector prediction (no POC scaling; long- and short-term candidates do not mix),
 *   but the base picture must stay short-term for the next base picture, so it cannot itself be marked long-term in
 *   a single-layer stream. Reference list modification makes every second-view list hold the same pictures in the
 *   same order as the MV-HEVC lists (F.8.3.4: the inter-layer picture follows RefPicSetStCurrBefore in list 0 and ends
 *   list 1).
 * - **NAL types:** second-view IRAP pictures become TRAIL_R (they reference the base picture); a second-view (and
 *   copy) picture is a RASL / RADL picture when its base picture is one, else a trailing picture; TSA / STSA become
 *   TRAIL (their sub-layer switching constraints no longer hold); a base sub-layer non-reference picture used for
 *   inter-layer prediction becomes the reference type.
 * - **Dolby Vision RPU** (NAL type 62, HF10): kept at the end of both output pictures (each view's own one, else the
 *   base view's), so the player can undo the IPT-PQ-c2 colour of profile 20 for each eye.
 * - **Other NAL units:** base-layer AUD, SEI (without buffering period, picture timing, decoding unit, active
 *   parameter set and scalable nesting messages), EOS / EOB are kept; NAL units of the second layer other than its
 *   slices are dropped (its parameter sets are merged into the output sets).
 *
 * With [Options.interLayerCopies] = false the base picture itself is the (short-term) inter-layer reference, at POC
 * 2P / 2P + 1: cheaper to decode, but not exact (see [MvHevcRewriteStats.ilpMixedSlices]).
 *
 * Known inexactness, counted in [stats] (ARCHITECTURE-bitstream.md B4): the copy has no motion field, so a second
 * view whose TMVP collocated picture is the inter-layer reference (motion inter-layer prediction) decodes differently
 * ([MvHevcRewriteStats.ilpCollocatedSlices]); scaled POC distances can round a scaled motion vector differently
 * ([MvScaling], [MvHevcRewriteStats.scalingRiskPictures]).
 *
 * Unsupported streams ([ParseResult.Unsupported], callers play the base view in 2D): more than two layers or other
 * scalability types, a second view without its own picture in every access unit, slice-data-relevant SPS fields that
 * differ between the views, long-term reference pictures, POC resets, POC LSBs over 14 bits, field coding, an output
 * RPS beyond the DPB size. After the first non-Ok result the rewriter returns that result for every later call.
 */
class MvHevcRewriter(private val options: Options = Options()) {
    data class Options(
        /** Access units per second, for the output level; null: assume the input level's maximum luma sample rate. */
        val frameRate: Double? = null,
        /**
         * true (default): the second view references a copy of the base picture ([HevcCopyPicture], not output) as a
         * long-term picture, like MV-HEVC's inter-layer reference, at POC 4P / 4P + 1 (copy) / 4P + 2: bit-exact unless
         * the inter-layer picture is the TMVP collocated picture. false: the base picture itself is the short-term
         * reference at POC 2P / 2P + 1 (two pictures per access unit, inexact when motion vector prediction mixes the
         * inter-layer and temporal references).
         */
        val interLayerCopies: Boolean = true,
    )

    /** The rewritten parameter sets (output nuh_layer_id 0) and the facts they were derived from. */
    class OutputSets internal constructor(
        val vps: HevcVps,
        val sps: HevcSps,
        val pps: Map<Int, HevcPps>,
        val views: MvHevcViews,
        val inputLevelIdc: Int,
        internal val secondLayerId: Int,
        /** Whether the inter-layer reference is in RefPicSetInterLayer0 (else 1), F.8.1 by view ids. */
        internal val ilpInSet0: Boolean,
        internal val maxPocLsbIn: Int,
        /** Output POC = [pocScale] * P + offset (2 without copies: offsets 0 / 1; 4 with copies: 0 / 1 (copy) / 2). */
        val pocScale: Int,
    ) {
        internal val copies: Boolean get() = pocScale == 4
        internal val secondOffset: Int get() = pocScale / 2
        internal val maxPocLsbOut: Int get() = 1 shl sps.log2MaxPicOrderCntLsb

        val nalUnits: List<ByteArray> = listOf(
            HevcNalUnit.toBytes(HevcNalHeader(HevcNalType.VPS, 0, 1), vps.toRbsp()),
            HevcNalUnit.toBytes(HevcNalHeader(HevcNalType.SPS, 0, 1), sps.toRbsp()),
        ) + pps.toSortedMap().values.map { HevcNalUnit.toBytes(HevcNalHeader(HevcNalType.PPS, 0, 1), it.toRbsp()) }

        private val contexts = HashMap<Int, HevcSliceContext>()

        /** The copy pictures' slice data: the same for every one of them under these parameter sets. */
        internal val copySliceData: ByteArray by lazy(LazyThreadSafetyMode.NONE) { HevcCopyPicture.sliceData(context(HevcCopyPicture.PPS_ID)) }

        fun context(ppsId: Int): HevcSliceContext = contexts.getOrPut(ppsId) {
            HevcSliceContext(vps, sps, pps[ppsId] ?: malformed("slice refers to PPS $ppsId, which is not for the active SPS"), 0)
        }
    }

    private class Slice(val seg: HevcSliceSegment, val ctx: HevcSliceContext) {
        val h: HevcSliceHeader get() = seg.header
    }

    /** One short-term RPS entry: POC delta and used_by_curr_pic. */
    private data class Entry(val delta: Int, val used: Boolean)

    private val sets = HevcParameterSets()
    private var setsChanged = true
    private var out: OutputSets? = null
    private var lastEmitted: List<ByteArray>? = null
    private var failure: ParseResult<Nothing>? = null
    private var leftRight: Pair<Int, Int>? = null
    private val checkedPps: MutableSet<HevcPps> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
    /** ST reference POC deltas (input units) of recent pictures by (layer, POC LSB), for [MvHevcRewriteStats.scalingRiskPictures]. */
    private val refDeltas = HashMap<Int, IntArray>()

    val stats = MvHevcRewriteStats()

    /** The current output parameter sets (null before the first access unit). */
    val outputSets: OutputSets? get() = out

    /** Parameter sets whose data did not end cleanly (HF10, for logs); empty for a normal stream. */
    val parameterSetNotes: List<String>
        get() = sets.vps.values.mapNotNull { v -> v.tailNote?.let { "VPS ${v.vpsId}: $it" } } +
            sets.sps.values.mapNotNull { s -> s.tailNote?.let { "SPS ${s.spsId}: $it" } } +
            sets.pps.values.mapNotNull { p -> p.tailNote?.let { "PPS ${p.ppsId}: $it" } }

    /** VUI matrix_coeffs of the base SPS (15 = IPT-PQ-c2, Dolby Vision without a compatible base layer), null when absent. */
    val matrixCoeffs: Int?
        get() = sets.sps.values.firstOrNull { it.nuhLayerId == 0 }?.vui?.takeIf { it.colourDescriptionPresent }?.matrixCoeffs

    /** The view mapping (null before the first access unit). */
    val views: MvHevcViews? get() = out?.views?.copy(leftViewId = leftRight?.first, rightViewId = leftRight?.second)

    /** Feeds out-of-band parameter sets (hvcC then lhvC NAL units, or any VPS / SPS / PPS / SEI NAL units). */
    fun acceptParameterSets(nals: List<ByteArray>): ParseResult<Unit> = guarded {
        for (bytes in nals) {
            val nal = HevcNalUnit.parse(bytes)
            when (nal.header.type) {
                HevcNalType.VPS, HevcNalType.SPS, HevcNalType.PPS -> acceptSet(nal)
                HevcNalType.SEI_PREFIX, HevcNalType.SEI_SUFFIX -> filterSei(nal)
                else -> {}
            }
        }
    }

    /**
     * Rewrites one MV-HEVC access unit (all its NAL units, both layers, decode order, without start codes or length
     * prefixes) into two or three output access units (D79): the base-view picture (preceded by the output parameter sets when
     * they are new or changed, or when the input carried parameter sets in band), the non-output copy picture when one
     * is made, and the second-view picture.
     */
    fun rewrite(accessUnit: List<ByteArray>): ParseResult<List<List<ByteArray>>> = guarded { rewriteAu(accessUnit) }

    /**
     * An hvcC for the rewritten stream from the input [hvcC]: the output VPS / SPS / PPS, the input's base-layer SEI
     * arrays, the output profile / level / frame rate / temporal nesting. Call after the first [rewrite].
     */
    fun outputConfigRecord(hvcC: HevcConfigRecord): HevcConfigRecord {
        val o = out ?: error("no access unit rewritten yet")
        val ptl = o.sps.profileTierLevel!!
        val arrays = listOf(
            NalArray(true, 0, HevcNalType.VPS, listOf(o.nalUnits[0])),
            NalArray(true, 0, HevcNalType.SPS, listOf(o.nalUnits[1])),
            NalArray(true, 0, HevcNalType.PPS, o.nalUnits.drop(2)),
        ) + hvcC.arrays.filter { it.nalUnitType == HevcNalType.SEI_PREFIX || it.nalUnitType == HevcNalType.SEI_SUFFIX }
        return hvcC.copy(
            generalProfileSpace = ptl.generalProfileSpace, generalTierFlag = ptl.generalTierFlag, generalProfileIdc = ptl.generalProfileIdc,
            generalProfileCompatibilityFlags = ptl.generalProfileCompatibilityFlags, generalConstraintIndicatorFlags = ptl.generalConstraintFlags,
            generalLevelIdc = ptl.generalLevelIdc, avgFrameRate = minOf(0xFFFF, hvcC.avgFrameRate * 2),
            temporalIdNested = o.sps.temporalIdNesting, arrays = arrays,
        )
    }

    private inline fun <T> guarded(block: () -> T): ParseResult<T> {
        failure?.let { return it }
        val r: ParseResult<T> = try {
            ParseResult.catching(block)
        } catch (e: IllegalArgumentException) {
            ParseResult.Malformed("internal check failed: ${e.message}")
        } catch (e: IllegalStateException) {
            ParseResult.Malformed("internal check failed: ${e.message}")
        } catch (e: IndexOutOfBoundsException) {
            ParseResult.Malformed("internal check failed: ${e.message}")
        }
        when (r) {
            is ParseResult.Unsupported -> failure = r
            is ParseResult.Malformed -> failure = r
            is ParseResult.Ok -> {}
        }
        return r
    }

    private fun acceptSet(nal: HevcNalUnit) {
        sets.accept(nal).getOrThrow()
        setsChanged = true
    }

    private fun rewriteAu(nals: List<ByteArray>): List<List<ByteArray>> {
        val aud = ArrayList<ByteArray>()
        val prefix = ArrayList<ByteArray>()
        val suffix = ArrayList<ByteArray>()
        val end = ArrayList<ByteArray>()
        val base = ArrayList<Slice>()
        val second = ArrayList<Slice>()
        var baseRpu: ByteArray? = null
        var secondRpu: ByteArray? = null
        var inBandSets = false
        for (bytes in nals) {
            val h = HevcNalHeader.parse(bytes)
            when {
                h.type == HevcNalType.VPS || h.type == HevcNalType.SPS || h.type == HevcNalType.PPS -> {
                    acceptSet(HevcNalUnit.parse(bytes))
                    inBandSets = true
                }
                HevcNalType.isVcl(h.type) -> {
                    if (!HevcNalType.isSlice(h.type)) malformed("reserved VCL NAL unit type ${h.type}")
                    val seg = HevcSliceSegment.parse(bytes, h, sets).getOrThrow()
                    val s = Slice(seg, sets.sliceContext(seg.header.ppsId, h.layerId))
                    if (h.layerId == 0) {
                        if (second.isNotEmpty()) malformed("base-layer slice after a second-layer slice in one access unit")
                        base += s
                    } else {
                        second += s
                    }
                }
                h.type == HevcNalType.AUD -> if (h.layerId == 0 && base.isEmpty() && aud.isEmpty()) aud += bytes else stats.droppedNalUnits++
                h.type == HevcNalType.SEI_PREFIX || h.type == HevcNalType.SEI_SUFFIX -> {
                    val kept = filterSei(HevcNalUnit.parse(bytes))
                    when {
                        kept == null -> {}
                        h.type == HevcNalType.SEI_SUFFIX -> suffix += kept
                        base.isEmpty() -> prefix += kept
                        else -> stats.droppedNalUnits++
                    }
                }
                (h.type == HevcNalType.EOS || h.type == HevcNalType.EOB) && h.layerId == 0 -> end += bytes
                h.type == HevcNalType.DOVI_RPU -> {
                    val rpu = if (h.layerId == 0) bytes else HevcNalHeader(h.type, 0, h.temporalIdPlus1).toBytes() + bytes.copyOfRange(HevcNalHeader.SIZE, bytes.size)
                    // One per picture: the second view's comes with nuh_layer_id > 0 or as the second RPU after its slices.
                    if (h.layerId == 0 && baseRpu == null) baseRpu = rpu else secondRpu = rpu
                }
                else -> stats.droppedNalUnits++
            }
        }
        if (base.isEmpty() && second.isEmpty()) {
            // No picture (e.g. only parameter sets or an end of stream): keep the base-layer NAL units.
            val rest = aud + prefix + suffix + end
            return if (rest.isEmpty()) emptyList() else listOf(rest)
        }
        stats.accessUnits++
        if (base.isEmpty()) unsupported("access unit without a base-layer picture")
        if (second.isEmpty()) unsupported("access unit without a second-view picture (the second layer is missing)")
        checkOnePicture(base, "base")
        checkOnePicture(second, "second-view")

        val b0 = base[0]
        val e0 = second[0]
        val vps = e0.ctx.vps ?: unsupported("second view without a VPS")
        if (setsChanged || out == null) {
            val o = buildOutput(vps, b0.ctx.sps, e0.ctx.sps)
            val prev = out
            if (prev != null && prev.sps != o.sps && !HevcNalType.isIrap(b0.seg.nal.type)) {
                unsupported("the output SPS would change outside a base IRAP access unit")
            }
            out = o
            setsChanged = false
        }
        val o = out!!
        if (e0.seg.nal.layerId != o.secondLayerId) unsupported("slice of nuh_layer_id ${e0.seg.nal.layerId}; the second view is layer ${o.secondLayerId}")
        for (s in base + second) {
            if (sets.pps[s.h.ppsId] !== s.ctx.pps || sets.sps[s.ctx.pps.spsId] !== s.ctx.sps) {
                unsupported("a parameter set used by this access unit was replaced within it")
            }
            checkPps(s.ctx.pps)
            checkSliceHeaderExtension(s)
            if (s.h.numLongTermSps + s.h.numLongTermPics > 0) unsupported("long-term reference pictures")
        }

        val bNal = b0.seg.nal
        val eNal = e0.seg.nal
        if (bNal.temporalIdPlus1 != eNal.temporalIdPlus1) unsupported("views with different TemporalId in one access unit")
        val lsb = b0.h.slicePicOrderCntLsb
        if (e0.h.slicePicOrderCntLsb != lsb) unsupported("second-view POC LSB ${e0.h.slicePicOrderCntLsb} differs from the base ${lsb}")
        val rpsB = entries(b0)
        val rpsE = entries(e0)
        val ilpUsed = e0.h.numActiveRefLayerPics > 0
        for (s in second) if (!s.h.dependentSliceSegment && (s.h.numActiveRefLayerPics > 0) != ilpUsed) {
            unsupported("slices of one second-view picture differ in inter-layer prediction")
        }
        val baseClearsDpb = HevcNalType.isIdr(bNal.type) || bNal.type in HevcNalType.BLA_W_LP..HevcNalType.BLA_N_LP
        if (baseClearsDpb && rpsE.any { it.used }) unsupported("second view references pictures across a base IDR / BLA picture")

        // Output POCs: base k*P, copy k*P + 1, second view k*P + offE. RPS deltas are relative to each output picture.
        val k = o.pocScale
        val offE = o.secondOffset
        val copy = o.copies && ilpUsed
        val outRpsB = if (HevcNalType.isIdr(bNal.type)) null else
            outputRps(rpsB.map { Entry(k * it.delta, it.used) } + rpsE.map { Entry(k * it.delta + offE, false) }, 0)
        val outRpsC = if (!copy) null else
            outputRps(listOf(Entry(-1, true)) + rpsB.map { Entry(k * it.delta - 1, false) } + rpsE.map { Entry(k * it.delta + offE - 1, false) }, 0)
        val outRpsE = outputRps(
            listOf(Entry(-offE, ilpUsed && !copy)) + rpsE.map { Entry(k * it.delta, it.used) } + rpsB.map { Entry(k * it.delta - offE, false) },
            if (copy) 1 else 0,
        )
        val copyLsb = (k * lsb + 1) and (o.maxPocLsbOut - 1)
        val newBNal = HevcNalHeader(baseNalType(bNal.type, ilpUsed), 0, bNal.temporalIdPlus1)
        val newENal = HevcNalHeader(secondNalType(eNal.type, bNal.type), 0, eNal.temporalIdPlus1)

        val auB = ArrayList<ByteArray>()
        auB += aud
        val emit = lastEmitted == null || inBandSets || lastEmitted!!.size != o.nalUnits.size ||
            lastEmitted!!.indices.any { !lastEmitted!![it].contentEquals(o.nalUnits[it]) }
        if (emit) {
            auB += o.nalUnits
            lastEmitted = o.nalUnits
        }
        auB += prefix
        for (s in base) auB += s.seg.toNal(o::context, rewriteBase(s, outRpsB, k), newBNal)
        auB += suffix
        (baseRpu ?: secondRpu)?.let { auB += it }
        val result = arrayListOf<List<ByteArray>>(auB)
        if (outRpsC != null) {
            // The copy has the base picture's NAL type class (leading pictures stay leading), always a reference picture.
            val cType = secondNalType(HevcNalType.TRAIL_R, bNal.type)
            val cNal = HevcNalHeader(cType, 0, bNal.temporalIdPlus1)
            result += listOf(HevcCopyPicture.sliceNal(o.context(HevcCopyPicture.PPS_ID), cNal, copyLsb, outRpsC, data = o.copySliceData))
            stats.copyPictures++
        }
        val auE = ArrayList<ByteArray>()
        for (s in second) auE += s.seg.toNal(o::context, rewriteSecond(s, outRpsE, rpsE, ilpUsed, o, if (copy) copyLsb else null), newENal)
        (secondRpu ?: baseRpu)?.let { auE += it }
        auE += end
        result += auE
        stats.outputPictures += 2
        diagnose(base, rpsB, 0, lsb, o)
        diagnose(second, rpsE, o.secondLayerId, lsb, o)
        return result
    }

    private fun checkOnePicture(slices: List<Slice>, what: String) {
        if (!slices[0].h.firstSliceSegmentInPic) malformed("$what picture does not start with first_slice_segment_in_pic_flag = 1")
        if (slices.drop(1).any { it.h.firstSliceSegmentInPic }) unsupported("more than one $what picture in an access unit")
        val layer = slices[0].seg.nal.layerId
        if (slices.any { it.seg.nal.layerId != layer || it.seg.nal.type != slices[0].seg.nal.type }) malformed("$what slices of different layers or NAL types")
    }

    /** Short-term RPS entries of a picture (none for IDR), in RPS order (S0 then S1). */
    private fun entries(s: Slice): List<Entry> {
        val rps = s.h.activeShortTermRps(s.seg.nal, s.ctx.sps) ?: return emptyList()
        return rps.deltaPocS0.indices.map { Entry(rps.deltaPocS0[it], rps.usedByCurrPicS0[it]) } +
            rps.deltaPocS1.indices.map { Entry(rps.deltaPocS1[it], rps.usedByCurrPicS1[it]) }
    }

    /** An explicit short-term RPS from [entries]; [longTerm] long-term entries also count against the DPB size. */
    private fun outputRps(entries: List<Entry>, longTerm: Int): StRefPicSet {
        val neg = entries.filter { it.delta < 0 }.sortedByDescending { it.delta }
        val pos = entries.filter { it.delta > 0 }.sortedBy { it.delta }
        if (entries.map { it.delta }.toSet().size != entries.size || entries.any { it.delta == 0 }) malformed("duplicate RPS entries")
        val maxDpbMinus1 = out!!.sps.maxDecPicBufferingMinus1.last()
        if (neg.size + pos.size + longTerm > maxDpbMinus1) {
            unsupported("output RPS of ${neg.size + pos.size + longTerm} pictures exceeds sps_max_dec_pic_buffering_minus1 $maxDpbMinus1")
        }
        return StRefPicSet.explicit(neg.map { it.delta }, neg.map { it.used }, pos.map { it.delta }, pos.map { it.used })
    }

    private fun rewriteBase(s: Slice, rps: StRefPicSet?, k: Int): HevcSliceHeader {
        val h = s.h
        if (h.dependentSliceSegment) return h.copy(headerExtension = null)
        val keepMod = s.ctx.pps.listsModificationPresent
        return h.copy(
            slicePicOrderCntLsb = k * h.slicePicOrderCntLsb,
            shortTermRefPicSetSpsFlag = false, shortTermRefPicSet = rps, shortTermRefPicSetIdx = 0,
            numLongTermSps = 0, numLongTermPics = 0, ltIdxSps = emptyList(), pocLsbLt = emptyList(), usedByCurrPicLtFlag = emptyList(),
            deltaPocMsbPresent = emptyList(), deltaPocMsbCycleLt = emptyList(),
            discardableFlag = false, crossLayerBlaFlag = false, sliceReservedFlags = emptyList(),
            refPicListModificationFlagL0 = keepMod && h.refPicListModificationFlagL0,
            listEntryL0 = if (keepMod && h.refPicListModificationFlagL0) h.listEntryL0 else emptyList(),
            refPicListModificationFlagL1 = keepMod && h.refPicListModificationFlagL1,
            listEntryL1 = if (keepMod && h.refPicListModificationFlagL1) h.listEntryL1 else emptyList(),
            headerExtension = null,
        )
    }

    /** [copyLsb]: POC LSB of the copy picture that replaces the inter-layer reference as a long-term picture, or null. */
    private fun rewriteSecond(s: Slice, rps: StRefPicSet, rpsE: List<Entry>, ilpUsed: Boolean, o: OutputSets, copyLsb: Int?): HevcSliceHeader {
        val h = s.h
        if (h.dependentSliceSegment) return h.copy(noOutputOfPriorPics = false, headerExtension = null)
        var modL0 = false; var entL0 = emptyList<Int>(); var modL1 = false; var entL1 = emptyList<Int>()
        if (!h.isIntra) {
            val (want0, want1) = mvHevcLists(h, rpsE, ilpUsed, o.ilpInSet0)
            // Output lists in key form: the base picture (short-term, delta -offE) or the copy (long-term) is the inter-layer
            // reference (key 0); delta k*e is the second-view picture with key e.
            fun key(d: Int) = if (d == -o.secondOffset) 0 else d / o.pocScale
            val before = rps.deltaPocS0.indices.filter { rps.usedByCurrPicS0[it] }.map { key(rps.deltaPocS0[it]) }
            val after = rps.deltaPocS1.indices.filter { rps.usedByCurrPicS1[it] }.map { key(rps.deltaPocS1[it]) }
            val lt = if (copyLsb != null) listOf(0) else emptyList()
            val total = before.size + after.size + lt.size
            if (total != h.numPicTotalCurr) malformed("NumPicTotalCurr ${h.numPicTotalCurr} vs output $total")
            val r0 = modification(want0, cycle(listOf(before, after, lt), maxOf(h.numRefIdxL0ActiveMinus1 + 1, total)), total)
            modL0 = r0 != null; entL0 = r0 ?: emptyList()
            if (h.isB) {
                val r1 = modification(want1, cycle(listOf(after, before, lt), maxOf(h.numRefIdxL1ActiveMinus1 + 1, total)), total)
                modL1 = r1 != null; entL1 = r1 ?: emptyList()
            }
            if (modL0 || modL1) stats.listModifiedSlices++
        }
        return h.copy(
            noOutputOfPriorPics = false,
            slicePicOrderCntLsb = o.pocScale * h.slicePicOrderCntLsb + o.secondOffset,
            shortTermRefPicSetSpsFlag = false, shortTermRefPicSet = rps, shortTermRefPicSetIdx = 0,
            numLongTermSps = 0, numLongTermPics = if (copyLsb != null) 1 else 0, ltIdxSps = listOfNotNull(copyLsb?.let { 0 }),
            pocLsbLt = listOfNotNull(copyLsb), usedByCurrPicLtFlag = listOfNotNull(copyLsb?.let { true }),
            // delta_poc_msb_present_flag 0: no other picture within the POC window has the copy's LSB.
            deltaPocMsbPresent = listOfNotNull(copyLsb?.let { false }), deltaPocMsbCycleLt = listOfNotNull(copyLsb?.let { 0 }),
            interLayerPredEnabled = false, numInterLayerRefPicsMinus1 = 0, interLayerPredLayerIdc = emptyList(),
            discardableFlag = false, crossLayerBlaFlag = false, sliceReservedFlags = emptyList(),
            refPicListModificationFlagL0 = modL0, listEntryL0 = entL0, refPicListModificationFlagL1 = modL1, listEntryL1 = entL1,
            headerExtension = null,
        )
    }

    /** list_entry values that turn [temp] into [want], or null when [temp]'s first entries already are [want]. */
    private fun modification(want: List<Int>, temp: List<Int>, total: Int): List<Int>? {
        if (temp.subList(0, want.size) == want) return null
        if (total < 2) malformed("list modification needed with NumPicTotalCurr $total")
        return want.map { k -> temp.subList(0, total).indexOf(k).also { if (it < 0) malformed("reference $k not in the output lists") } }
    }

    private fun baseNalType(t: Int, usedForInterLayer: Boolean): Int = when (t) {
        HevcNalType.TSA_N, HevcNalType.STSA_N -> if (usedForInterLayer) HevcNalType.TRAIL_R else HevcNalType.TRAIL_N
        HevcNalType.TSA_R, HevcNalType.STSA_R -> HevcNalType.TRAIL_R
        HevcNalType.TRAIL_N, HevcNalType.RADL_N, HevcNalType.RASL_N -> if (usedForInterLayer) t + 1 else t
        else -> t
    }

    private fun secondNalType(t: Int, baseType: Int): Int {
        val reference = HevcNalType.isIrap(t) || !HevcNalType.isSubLayerNonReference(t)
        return when (baseType) {
            HevcNalType.RASL_N, HevcNalType.RASL_R -> if (reference) HevcNalType.RASL_R else HevcNalType.RASL_N
            HevcNalType.RADL_N, HevcNalType.RADL_R -> {
                if (t == HevcNalType.RASL_N || t == HevcNalType.RASL_R) unsupported("second-view RASL picture with a RADL base picture")
                if (reference) HevcNalType.RADL_R else HevcNalType.RADL_N
            }
            else -> if (reference) HevcNalType.TRAIL_R else HevcNalType.TRAIL_N
        }
    }

    private fun checkPps(p: HevcPps) {
        if (!checkedPps.add(p)) return
        val bits = p.multilayerExtension ?: return
        val r = bits.reader()
        r.readFlag() // poc_reset_info_present_flag (checked per slice)
        if (r.readFlag()) unsupported("pps_infer_scaling_list_flag = 1 (scaling list from another layer)")
        val numRefLoc = r.readUe()
        if (numRefLoc > 0) unsupported("num_ref_loc_offsets = $numRefLoc (inter-layer resampling offsets)")
    }

    /** POC reset and POC MSB signalling in slice_segment_header_extension (F.7.3.6.1) change POC derivation: refuse. */
    private fun checkSliceHeaderExtension(s: Slice) {
        val ext = s.h.headerExtension ?: return
        if (ext.bitLength == 0) return
        try {
            val r = ext.reader()
            if (s.ctx.pps.pocResetInfoPresent) {
                val idc = r.readBits(2)
                if (idc != 0) unsupported("poc_reset_idc $idc (POC reset)")
            }
            val aligned = s.ctx.vps?.extension?.pocLsbAligned ?: false
            val craOrBla = s.seg.nal.type == HevcNalType.CRA_NUT || s.seg.nal.type in HevcNalType.BLA_W_LP..HevcNalType.BLA_N_LP
            val msbRequired = craOrBla && (!aligned || s.ctx.numDirectRefLayers == 0)
            val msbPresent = if (!msbRequired && aligned) r.readFlag() else msbRequired
            if (msbPresent) unsupported("poc_msb_cycle_val (explicit POC MSB)")
        } catch (e: BitstreamException) {
            malformed("slice_segment_header_extension: ${e.message}")
        }
    }

    private fun filterSei(nal: HevcNalUnit): ByteArray? {
        val msgs = try {
            HevcSei.split(nal.rbsp)
        } catch (e: BitstreamException) {
            stats.droppedNalUnits++
            return null
        }
        msgs.firstOrNull { it.payloadType == HevcSei.THREE_DIMENSIONAL_REFERENCE_DISPLAYS_INFO }?.let { m ->
            try {
                leftRight = HevcSei.referenceDisplayViewIds(m.payload())
            } catch (_: BitstreamException) {
            }
        }
        if (nal.header.layerId != 0) {
            stats.droppedNalUnits++
            return null
        }
        val kept = msgs.filter { it.payloadType !in DROPPED_SEI }
        stats.droppedSeiMessages += msgs.size - kept.size
        if (kept.isEmpty()) return null
        if (kept.size == msgs.size) return nal.toBytes()
        return HevcNalUnit.toBytes(nal.header, HevcSei.join(kept))
    }

    internal fun buildOutput(vps: HevcVps, spsB: HevcSps, spsE: HevcSps): OutputSets {
        val ext = vps.extension ?: unsupported("VPS ${vps.vpsId} has no usable vps_extension(): ${vps.extensionIssue ?: "absent"}")
        if (!vps.baseLayerInternal || !vps.baseLayerAvailable) unsupported("base layer not internal / not available")
        if (ext.maxLayersMinus1 != 1) unsupported("${ext.maxLayersMinus1 + 1} layers (only two-view MV-HEVC is supported)")
        val otherScalability = ext.scalabilityMask.indices.filter { ext.scalabilityMask[it] && it != 1 }
        if (otherScalability.isNotEmpty() || !ext.scalabilityMask[1]) unsupported("scalability types $otherScalability (only multiview)")
        val layerE = ext.layerIdInNuh[1]
        if (ext.directRefLayers(layerE) != listOf(0)) unsupported("layer $layerE does not depend on the base layer alone")
        val baseViewId = ext.viewId(0)
        val secondViewId = ext.viewId(layerE)
        if (baseViewId == secondViewId) malformed("both layers have view id $baseViewId")
        if (spsB.nuhLayerId != 0 || spsB.multiLayerExtSps) unsupported("base layer with a multi-layer SPS")

        val fB = spsB.format(vps, 0)
        val fE = spsE.format(vps, layerE)
        if (fB != fE) unsupported("second-view picture format $fE differs from the base $fB")
        checkSliceDataCompatible(spsB, spsE)
        if (spsB.log2MaxPicOrderCntLsb != spsE.log2MaxPicOrderCntLsb) unsupported("POC LSB lengths differ between the views")
        val pocScale = if (options.interLayerCopies) 4 else 2
        val extraPocBits = if (options.interLayerCopies) 2 else 1
        if (spsB.log2MaxPicOrderCntLsbMinus4 + extraPocBits > 12) unsupported("${spsB.log2MaxPicOrderCntLsb}-bit POC LSB: no room for the scaled POC")
        if (options.interLayerCopies && sets.pps.containsKey(HevcCopyPicture.PPS_ID)) unsupported("input uses PPS id ${HevcCopyPicture.PPS_ID}, reserved for the copy pictures")
        if (spsB.vui?.fieldSeq == true) unsupported("field_seq_flag = 1 (field coding)")

        // DPB: each MV-HEVC layer has its own sub-DPB; the single-layer DPB holds both (dpb_size() of the two-layer OLS).
        val maxSub = spsB.maxSubLayersMinus1Coded
        val ols = ext.outputLayerSets.firstOrNull { it.layerIds == listOf(0, layerE) && it.maxVpsDecPicBufferingMinus1.isNotEmpty() }
        val dpb = ArrayList<Int>()
        val reorder = ArrayList<Int>()
        // HF22 (D91): no latency limit. It counts decoded pictures, and the copies count too although they are never output:
        // doubled for two views, it made the Quest 2's decoder put out one picture of each group of 7 or 8 before its turn.
        // The reorder count, which only output pictures enter, keeps the order by itself.
        val latency = List(maxSub + 1) { 0L }
        for (i in 0..maxSub) {
            val j = minOf(i, (ols?.maxVpsDecPicBufferingMinus1?.size ?: 0) - 1)
            val olsDpb = if (j >= 0) ols?.maxVpsDecPicBufferingMinus1?.get(j) else null
            val dB = (olsDpb?.getOrNull(0) ?: spsB.maxDecPicBufferingMinus1[i]) + 1
            val dE = (olsDpb?.getOrNull(1) ?: spsE.maxDecPicBufferingMinus1.getOrNull(i) ?: (dB - 1)) + 1
            val r = (if (j >= 0) ols?.maxVpsNumReorderPics?.getOrNull(j) else null) ?: spsB.maxNumReorderPics[i]
            val declared = dB + dE + (if (options.interLayerCopies) 1 else 0)
            // BL15: files often declare more than they use, so the stream is still rewritten; only recorded.
            if (declared > 16) stats.dpbDeclaredOver16 = maxOf(stats.dpbDeclaredOver16, declared)
            val d = minOf(16, declared)
            dpb += d - 1
            reorder += minOf(2 * r, d - 1)
        }
        val ptlB = spsB.profileTierLevel ?: malformed("base SPS without profile_tier_level")
        val picSize = fB.picWidthInLumaSamples.toLong() * fB.picHeightInLumaSamples
        // MaxLumaSr limits every decoded picture, so the non-output copies count: 3 decoded pictures per access unit.
        val decodedPerAu = if (options.interLayerCopies) 3 else 2
        val level = HevcLevels.outputLevel(
            ptlB.generalLevelIdc, picSize, dpb.last() + 1, options.frameRate?.let { (picSize * decodedPerAu * it).toLong() }, decodedPerAu,
        )
        val nesting = if (maxSub == 0) spsB.temporalIdNesting else false
        val vui = spsB.vui?.let { v ->
            val (tick, scale) = if (v.timingInfoPresent) doubleRate(v.numUnitsInTick, v.timeScale) else v.numUnitsInTick to v.timeScale
            v.copy(numUnitsInTick = tick, timeScale = scale, hrdParametersPresent = false, hrdParameters = null, frameFieldInfoPresent = false)
        }
        val spsOut = spsB.copy(
            temporalIdNesting = nesting,
            profileTierLevel = ptlB.copy(generalLevelIdc = level),
            log2MaxPicOrderCntLsbMinus4 = spsB.log2MaxPicOrderCntLsbMinus4 + extraPocBits,
            subLayerOrderingInfoPresent = true,
            maxDecPicBufferingMinus1 = dpb, maxNumReorderPics = reorder, maxLatencyIncreasePlus1 = latency,
            shortTermRefPicSets = emptyList(),
            longTermRefPicsPresent = options.interLayerCopies, ltRefPicPocLsbSps = emptyList(), usedByCurrPicLtSps = emptyList(),
            temporalMvpEnabled = spsB.temporalMvpEnabled || spsE.temporalMvpEnabled,
            saoEnabled = spsB.saoEnabled || spsE.saoEnabled,
            vui = vui,
            multilayerExtensionFlag = false, interViewMvVertConstraint = false,
            extensionPresent = spsB.rangeExtensionFlag || spsB.extension4Bits != 0,
        )
        val n = vps.maxSubLayersMinus1 + 1
        val (vTick, vScale) = if (vps.timingInfoPresent) doubleRate(vps.numUnitsInTick, vps.timeScale) else vps.numUnitsInTick to vps.timeScale
        val vpsOut = vps.withoutExtension().copy(
            maxLayersMinus1 = 0, maxLayerId = 0, numLayerSetsMinus1 = 0, layerIdIncludedFlag = emptyList(),
            temporalIdNesting = if (vps.maxSubLayersMinus1 == 0) vps.temporalIdNesting else false,
            profileTierLevel = vps.profileTierLevel.copy(generalLevelIdc = level),
            subLayerOrderingInfoPresent = true,
            maxDecPicBufferingMinus1 = fit(dpb, n), maxNumReorderPics = fit(reorder, n), maxLatencyIncreasePlus1 = fit(latency, n),
            numUnitsInTick = vTick, timeScale = vScale, hrd = emptyList(),
        )
        val ppsOut = HashMap<Int, HevcPps>()
        for ((id, p) in sets.pps) {
            val mapped = if (p.spsId == spsE.spsId) spsB.spsId else p.spsId
            if (mapped != spsB.spsId) continue
            ppsOut[id] = p.copy(
                nuhLayerId = 0, spsId = mapped, numExtraSliceHeaderBits = 0, listsModificationPresent = true,
                sliceSegmentHeaderExtensionPresent = false,
                multilayerExtensionFlag = false, multilayerExtension = null, pocResetInfoPresent = false,
                extensionPresent = p.rangeExtensionFlag || p.extension4Bits != 0,
            )
        }
        if (options.interLayerCopies) ppsOut[HevcCopyPicture.PPS_ID] = HevcCopyPicture.pps(spsB.spsId)
        // F.8.1 (RefPicSetInterLayer0/1): a reference layer goes into set 0 when the current view id is on the same
        // side of both the base view id and the reference layer's view id. With the base as the only reference layer
        // that always holds.
        val v0 = baseViewId
        val ilpInSet0 = (secondViewId <= v0 && secondViewId <= baseViewId) || (secondViewId >= v0 && secondViewId >= baseViewId)
        return OutputSets(
            vpsOut, spsOut, ppsOut, MvHevcViews(0, layerE, baseViewId, secondViewId), ptlB.generalLevelIdc, layerE, ilpInSet0,
            1 shl spsB.log2MaxPicOrderCntLsb, pocScale,
        )
    }

    private fun checkSliceDataCompatible(b: HevcSps, e: HevcSps) {
        fun same(name: String, x: Any?, y: Any?) {
            if (x != y) unsupported("second-view SPS $name ($y) differs from the base SPS ($x)")
        }
        same("log2_min_luma_coding_block_size_minus3", b.log2MinLumaCodingBlockSizeMinus3, e.log2MinLumaCodingBlockSizeMinus3)
        same("log2_diff_max_min_luma_coding_block_size", b.log2DiffMaxMinLumaCodingBlockSize, e.log2DiffMaxMinLumaCodingBlockSize)
        same("log2_min_luma_transform_block_size_minus2", b.log2MinLumaTransformBlockSizeMinus2, e.log2MinLumaTransformBlockSizeMinus2)
        same("log2_diff_max_min_luma_transform_block_size", b.log2DiffMaxMinLumaTransformBlockSize, e.log2DiffMaxMinLumaTransformBlockSize)
        same("max_transform_hierarchy_depth_inter", b.maxTransformHierarchyDepthInter, e.maxTransformHierarchyDepthInter)
        same("max_transform_hierarchy_depth_intra", b.maxTransformHierarchyDepthIntra, e.maxTransformHierarchyDepthIntra)
        if (e.scalingListEnabled && e.inferScalingList) unsupported("sps_infer_scaling_list_flag = 1 (scaling list from another layer)")
        same("scaling_list_enabled_flag", b.scalingListEnabled, e.scalingListEnabled)
        if (b.scalingListEnabled) {
            same("sps_scaling_list_data_present_flag", b.scalingListDataPresent, e.scalingListDataPresent)
            same("scaling_list_data", b.scalingListData, e.scalingListData)
        }
        same("amp_enabled_flag", b.ampEnabled, e.ampEnabled)
        same("pcm_enabled_flag", b.pcmEnabled, e.pcmEnabled)
        if (b.pcmEnabled) {
            same("pcm parameters",
                listOf(b.pcmSampleBitDepthLumaMinus1, b.pcmSampleBitDepthChromaMinus1, b.log2MinPcmLumaCodingBlockSizeMinus3, b.log2DiffMaxMinPcmLumaCodingBlockSize, b.pcmLoopFilterDisabled),
                listOf(e.pcmSampleBitDepthLumaMinus1, e.pcmSampleBitDepthChromaMinus1, e.log2MinPcmLumaCodingBlockSizeMinus3, e.log2DiffMaxMinPcmLumaCodingBlockSize, e.pcmLoopFilterDisabled))
        }
        same("strong_intra_smoothing_enabled_flag", b.strongIntraSmoothing, e.strongIntraSmoothing)
        same("sps_range_extension", b.rangeExtensionFlags, e.rangeExtensionFlags)
    }

    /** Diagnostics only: see [MvHevcRewriteStats.ilpCollocatedSlices], [MvHevcRewriteStats.scalingRiskPictures]. */
    private fun diagnose(slices: List<Slice>, rps: List<Entry>, layer: Int, lsb: Int, o: OutputSets) {
        val ilp = layer != 0 && slices[0].h.numActiveRefLayerPics > 0
        val picDeltas = HashSet<Int>()
        var risk = false
        for (s in slices) {
            val h = s.h
            if (h.dependentSliceSegment || h.isIntra) continue
            val (l0, l1) = mvHevcLists(h, rps, ilp, o.ilpInSet0)
            val st = (l0 + l1).filter { it != 0 }.toSet()
            picDeltas += st
            if (layer != 0 && ilp && st.isNotEmpty()) stats.ilpMixedSlices++
            for (a in st) for (c in st) if (MvScaling.differsWhenScaled(-a, -c, o.pocScale)) risk = true
            if (h.sliceTemporalMvpEnabled) {
                val colKey = (if (h.collocatedFromL0) l0 else l1)[h.collocatedRefIdx]
                if (colKey == 0 && layer != 0) stats.ilpCollocatedSlices++
                val colLayer = if (colKey == 0) 0 else layer
                val colDeltas = refDeltas[(colLayer shl 16) or Math.floorMod(lsb + colKey, o.maxPocLsbIn)]
                if (colDeltas != null) for (a in st) for (c in colDeltas) if (MvScaling.differsWhenScaled(-a, -c, o.pocScale)) risk = true
            }
        }
        if (risk) stats.scalingRiskPictures++
        refDeltas[(layer shl 16) or lsb] = picDeltas.toIntArray()
    }

    private companion object {
        val DROPPED_SEI = setOf(
            HevcSei.BUFFERING_PERIOD, HevcSei.PIC_TIMING, HevcSei.ACTIVE_PARAMETER_SETS, HevcSei.DECODING_UNIT_INFO, HevcSei.SCALABLE_NESTING,
            160, 161, 162, 163, 164, // layers_not_present, inter_layer_constrained_tile_sets, bsp_nesting, bsp_initial_arrival_time, sub_bitstream_property
        )

        fun <T> fit(values: List<T>, n: Int): List<T> = List(n) { values[minOf(it, values.size - 1)] }

        /** (num_units_in_tick, time_scale) at twice the rate. */
        fun doubleRate(tick: Long, scale: Long): Pair<Long, Long> = when {
            scale * 2 <= 0xFFFFFFFFL -> tick to scale * 2
            tick % 2 == 0L -> tick / 2 to scale
            else -> unsupported("VUI / VPS timing cannot express twice the rate")
        }

        /**
         * The MV-HEVC reference picture lists of a second-view slice (F.8.3.4) as keys: POC delta of a second-view
         * picture, 0 for the inter-layer reference. For a base-layer slice (no inter-layer reference) these are the
         * single-layer lists (8.3.4).
         */
        private fun mvHevcLists(h: HevcSliceHeader, rps: List<Entry>, ilp: Boolean, ilpInSet0: Boolean): Pair<List<Int>, List<Int>> {
            val before = rps.filter { it.delta < 0 && it.used }.map { it.delta }
            val after = rps.filter { it.delta > 0 && it.used }.map { it.delta }
            val il0 = if (ilp && ilpInSet0) listOf(0) else emptyList()
            val il1 = if (ilp && !ilpInSet0) listOf(0) else emptyList()
            val total = before.size + after.size + il0.size + il1.size
            if (total != h.numPicTotalCurr) malformed("NumPicTotalCurr ${h.numPicTotalCurr} vs RPS $total")
            if (total == 0) malformed("inter slice without reference pictures")
            val t0 = cycle(listOf(before, il0, after, il1), maxOf(h.numRefIdxL0ActiveMinus1 + 1, total))
            val l0 = (0..h.numRefIdxL0ActiveMinus1).map { i -> t0[if (h.refPicListModificationFlagL0) h.listEntryL0[i] else i] }
            if (!h.isB) return l0 to emptyList()
            val t1 = cycle(listOf(after, il1, before, il0), maxOf(h.numRefIdxL1ActiveMinus1 + 1, total))
            val l1 = (0..h.numRefIdxL1ActiveMinus1).map { i -> t1[if (h.refPicListModificationFlagL1) h.listEntryL1[i] else i] }
            return l0 to l1
        }

        /** RefPicListTemp: the groups repeated in order until [n] entries (8-8 / F-65). */
        private fun cycle(groups: List<List<Int>>, n: Int): List<Int> {
            val out = ArrayList<Int>(n)
            if (groups.all { it.isEmpty() }) malformed("empty reference picture set")
            while (out.size < n) for (g in groups) for (x in g) if (out.size < n) out += x
            return out
        }
    }
}

/**
 * Motion vector scaling (H.265 8-182..8-186 / 8-202..8-206): distScaleFactor from the POC distances tb and td. With all
 * POCs scaled the same vector can scale differently because tx is rounded at a different point; the rewrite cannot
 * see motion vectors, so it only counts pictures whose reference structure makes this possible.
 */
object MvScaling {
    fun distScaleFactor(tb: Int, td: Int): Int {
        val tbc = tb.coerceIn(-128, 127)
        val tdc = td.coerceIn(-128, 127)
        val tx = (16384 + Math.abs(tdc) / 2) / tdc
        return ((tbc * tx + 32) shr 6).coerceIn(-4096, 4095)
    }

    /** Whether distances tb, td (both short-term) scale differently once all POCs are multiplied by [k]. */
    fun differsWhenScaled(tb: Int, td: Int, k: Int): Boolean = tb != td && distScaleFactor(tb, td) != distScaleFactor(k * tb, k * td)
}

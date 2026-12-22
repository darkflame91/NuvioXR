package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.BitstreamException
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.UnsupportedBitstreamException
import com.nuvio.xr.bitstream.hevc.HevcSei
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported
import kotlin.math.ceil

/** The two views of an MVC stream: the base view (VOIdx 0) and the one non-base view (VOIdx 1). */
data class MvcViews(val baseViewId: Int, val secondViewId: Int)

/** Counters of the MVC rewrite, plus the pictures whose decode may differ from MVC (ARCHITECTURE-bitstream-mvc.md M4). */
class MvcRewriteStats {
    var accessUnits = 0
    /** Access units before the first one the rewrite can start at (IDR, or a non-IDR anchor access unit). */
    var skippedBeforeStart = 0
    /** 1 when the output starts at a non-IDR anchor access unit (open GOP, e.g. after a Blu-ray seek). */
    var nonIdrStarts = 0
    /** Leading access units dropped after such a start: they precede it in output order and may refer to earlier pictures. */
    var droppedLeading = 0
    /** Slices after such a start whose reference lists name a picture that was never decoded (another one stands in). */
    var missingReferenceSlices = 0
    var outputPictures = 0
    /** Base pictures with nal_ref_idc 0 in the input made reference pictures because the second view predicts from them. */
    var interViewOnlyBasePictures = 0
    var interViewSlices = 0
    var explicitListSlices = 0
    /** Second-view B slices, spatial direct, whose RefPicList1[0] is the inter-view picture (colZeroFlag may differ). */
    var colZeroRiskSlices = 0
    /** B slices with temporal direct whose distance scale factor changes (inter-view picture or POC x2 rounding). */
    var temporalDirectRiskSlices = 0
    /** B slices with implicit weighted prediction whose weights change (inter-view picture or POC x2 rounding). */
    var implicitWeightRiskSlices = 0

    val riskSlices: Int get() = colZeroRiskSlices + temporalDirectRiskSlices + implicitWeightRiskSlices

    override fun toString(): String =
        "accessUnits=$accessUnits skippedBeforeStart=$skippedBeforeStart nonIdrStarts=$nonIdrStarts droppedLeading=$droppedLeading " +
            "missingReferenceSlices=$missingReferenceSlices outputPictures=$outputPictures " +
            "interViewOnlyBasePictures=$interViewOnlyBasePictures interViewSlices=$interViewSlices explicitListSlices=$explicitListSlices " +
            "colZeroRiskSlices=$colZeroRiskSlices temporalDirectRiskSlices=$temporalDirectRiskSlices implicitWeightRiskSlices=$implicitWeightRiskSlices"
}

/**
 * Rewrites two-view H.264 MVC (base view + one non-base view, Annex G Stereo High / Multiview High) into one
 * single-view AVC stream at twice the picture rate, decodable by a plain AVC decoder (D5). Each input access unit
 * becomes two output access units: the base view at POC 2P, then the second view at POC 2P + 1, so output frames
 * alternate base / second view. Both views share one DPB and one frame_num sequence: every slice gets the frame_num
 * and POC of the combined stream, an explicit reference list that reproduces the MVC list (incl. the inter-view
 * picture, G.8.2), and explicit MMCO marking that reproduces each view's own marking (G.8.3). Slice data is copied.
 * The output starts at an IDR access unit or at a non-IDR anchor access unit ([canStartAt]), whose base view becomes an
 * IDR picture; the leading pictures after it are dropped.
 * Design and limits: notes:ARCHITECTURE-bitstream-mvc.
 */
class MvcRewriter(private val options: Options = Options()) {
    data class Options(
        /** Content (per view) frame rate, for the output level; null: from the VUI timing, else twice the input level's rate. */
        val frameRate: Double? = null,
    )

    /** The output parameter sets: the SPS built from the base SPS and the subset SPS, and the rewritten PPSs. */
    class OutputSets internal constructor(
        val sps: H264Sps,
        val inputLevelIdc: Int,
        internal val baseSps: H264Sps,
        internal val subsetSps: H264SubsetSps,
        internal val baseViewId: Int,
        internal val secondViewId: Int,
    ) {
        val spsNal: ByteArray = H264NalUnit.toBytes(H264NalHeader(3, H264NalType.SPS), sps.toRbsp())
    }

    private class Pic(val view: Int, val frameNum: Int, val poc: Int, val isRef: Boolean, val idr: Boolean) {
        /** False for a picture the output doesn't hold: before a non-IDR start, or a dropped leading picture. */
        var available = true
        var outRef = false
        var outAbs = 0L
        var outFrameNum = 0
        var outPoc = 0
    }

    private class ViewState {
        val refs = ArrayList<Pic>()
        var started = false
        var prevRefFrameNum = 0
        var prevPocMsb = 0
        var prevPocLsb = 0
        var prevFrameNumOffset = 0
        var prevFrameNum = 0
    }

    private class PicSlices(val view: Int, val slices: List<H264Slice>, val ext: MvcNalExtension, val sps: H264Sps) {
        val first get() = slices[0]
        val nalRefIdc get() = first.nal.header.nalRefIdc
    }

    private val spsById = HashMap<Int, H264Sps>()
    private val subsetById = HashMap<Int, H264SubsetSps>()
    private val ppsById = HashMap<Int, H264Pps>()

    var outputSets: OutputSets? = null
        private set
    val views: MvcViews? get() = outputSets?.let { MvcViews(it.baseViewId, it.secondViewId) }
    val stats = MvcRewriteStats()

    private val base = ViewState()
    private val second = ViewState()
    private val outRefs = ArrayList<Pic>()
    private var outStarted = false
    private var outLastRefAbs = 0L
    private var outPrevPocMsb = 0
    private var outPrevPocLsb = 0
    private var started = false
    /** After a non-IDR start, until the next IDR: the start's POC. Earlier pictures are dropped, references may be missing. */
    private var openStartPoc: Int? = null
    /** POC of the last output IDR in the input (0 unless the output started at a non-IDR picture). */
    private var pocOrigin = 0
    private var setsEmitted = false
    private var failure: ParseResult<Nothing>? = null

    /** Out-of-band parameter sets (SPS, subset SPS, PPS NAL units, e.g. from avcC / mvcC); emitted with the first output AU. */
    fun acceptParameterSets(nals: List<ByteArray>): ParseResult<Unit> = guarded {
        for (n in nals) acceptSet(H264NalUnit.parse(n))
    }

    /**
     * Rewrites one MVC access unit (all NAL units of both views, decoding order) into output access units (each a list
     * of NAL units without start codes): normally two, base then second view; none before the first access unit it can
     * start at, and none for the leading pictures of a non-IDR start.
     * The first non-Ok result is sticky.
     */
    fun rewrite(accessUnit: List<ByteArray>): ParseResult<List<List<ByteArray>>> = guarded { rewriteAu(accessUnit) }

    /** The current output SPS and PPS NAL units (e.g. for csd buffers or an avcC record). */
    fun outputParameterSetNals(): List<ByteArray> {
        val o = outputSets ?: return emptyList()
        return listOf(o.spsNal) + ppsById.values.sortedBy { it.ppsId }.map { ppsNal(it, o) }
    }

    private inline fun <T> guarded(block: () -> T): ParseResult<T> {
        failure?.let { return it }
        return try {
            ParseResult.Ok(block())
        } catch (e: UnsupportedBitstreamException) {
            ParseResult.Unsupported(e.message ?: "unsupported").also { failure = it }
        } catch (e: BitstreamException) {
            ParseResult.Malformed(e.message ?: "malformed").also { failure = it }
        }
    }

    private fun acceptSet(nal: H264NalUnit) {
        try {
            acceptSetOrThrow(nal)
        } catch (e: UnsupportedBitstreamException) {
            unsupported("NAL type ${nal.type}: ${e.message}")
        } catch (e: BitstreamException) {
            malformed("NAL type ${nal.type}: ${e.message}")
        }
    }

    private fun acceptSetOrThrow(nal: H264NalUnit) {
        when (nal.type) {
            H264NalType.SPS -> H264Sps.parse(nal.rbsp).getOrThrow().let { spsById[it.spsId] = it }
            H264NalType.SUBSET_SPS -> H264SubsetSps.parse(nal.rbsp).getOrThrow().let { subsetById[it.sps.spsId] = it }
            H264NalType.PPS -> {
                val sid = H264Pps.peekSpsId(nal.rbsp).getOrThrow()
                val chroma = (spsById[sid] ?: subsetById[sid]?.sps)?.chromaFormatIdc ?: 1
                H264Pps.parse(nal.rbsp, chroma).getOrThrow().let { ppsById[it.ppsId] = it }
            }
        }
    }

    private fun ppsNal(p: H264Pps, o: OutputSets): ByteArray =
        H264NalUnit.toBytes(H264NalHeader(3, H264NalType.PPS), p.copy(spsId = o.sps.spsId).toRbsp(o.sps.chromaFormatIdc))

    // ---- access unit ------------------------------------------------------------------------------------------------

    private fun rewriteAu(nals: List<ByteArray>): List<List<ByteArray>> {
        val units = nals.filter { it.isNotEmpty() }.map { H264NalUnit.parse(it) }
        // Parameter sets first (they precede the slices that use them).
        for (u in units) acceptSet(u)
        val baseNals = ArrayList<H264NalUnit>()
        val secondNals = ArrayList<H264NalUnit>()
        var prefix: MvcNalExtension? = null
        var baseExt: MvcNalExtension? = null
        for (u in units) {
            when (u.type) {
                H264NalType.PREFIX -> { prefix = u.header.mvc; continue }
                H264NalType.SLICE, H264NalType.IDR -> {
                    val e = prefix ?: MvcNalExtension(u.type != H264NalType.IDR, 0, -1, 0, false, true)
                    if (baseExt == null) baseExt = e
                    baseNals += u
                }
                H264NalType.SLICE_EXT -> secondNals += u
                2, 3, 4 -> unsupported("data partitioning (NAL type ${u.type})")
            }
            prefix = null
        }
        if (baseNals.isEmpty()) malformed("access unit without a base-view picture")
        val idrAu = baseNals[0].type == H264NalType.IDR
        val openStart = !started && !idrAu
        if (openStart && !canStartAt(baseNals, secondNals)) {
            stats.skippedBeforeStart++
            return emptyList()
        }
        if (idrAu || openStart) activate(baseNals[0], secondNals.firstOrNull())
        val o = outputSets ?: malformed("no parameter sets")
        val viewIds = secondNals.map { it.header.mvc!!.viewId }.toSet()
        if (viewIds.isEmpty()) unsupported("access unit without the second view")
        if (viewIds != setOf(o.secondViewId)) unsupported("second-view NAL units with view ids $viewIds (expected ${o.secondViewId})")
        stats.accessUnits++
        started = true

        val bExt0 = baseExt!!
        val secondExt = secondNals[0].header.mvc!!
        val bExt = bExt0.copy(viewId = o.baseViewId, anchorPicFlag = if (prefixMissing(bExt0)) secondExt.anchorPicFlag else bExt0.anchorPicFlag)
        val bp = PicSlices(0, baseNals.map { parseSlice(it, o.baseSps, false) }, bExt, o.baseSps)
        val sp = PicSlices(1, secondNals.map { parseSlice(it, o.subsetSps.sps, true) }, secondExt, o.subsetSps.sps)
        checkPicture(bp)
        checkPicture(sp)
        if (bp.first.nal.type == H264NalType.IDR != !secondExt.nonIdrFlag) malformed("base IDR and non_idr_flag of the second view disagree")

        val bPic = decodePicture(bp, base, openStart)
        val sPic = decodePicture(sp, second, openStart)
        if (bPic.poc != sPic.poc) malformed("views of one access unit with different POC (${bPic.poc} / ${sPic.poc})")
        if (idrAu) {
            openStartPoc = null
            pocOrigin = 0
        } else if (openStart) {
            stats.nonIdrStarts++
            openStartPoc = bPic.poc
            pocOrigin = bPic.poc
        }
        if (openStartPoc?.let { bPic.poc < it } == true) {
            // A leading picture. It stays in its view's reference set (later lists count it), but is not output.
            stats.droppedLeading++
            for ((slices, pic, view) in listOf(Triple(bp, bPic, base), Triple(sp, sPic, second))) {
                pic.available = false
                markOriginal(slices, pic, view)
            }
            return emptyList()
        }

        // Original MVC reference lists (before any marking of this access unit).
        val bLists = bp.slices.map { originalLists(it, bPic, base, bp.sps, null, bp.ext) }
        val sLists = sp.slices.map { originalLists(it, sPic, second, sp.sps, bPic.takeIf { bp.ext.interViewFlag }, sp.ext) }
        val bUsedInterView = sLists.any { (l0, l1) -> l0.any { it === bPic } || l1.any { it === bPic } }
        bPic.outRef = bPic.isRef || bUsedInterView
        sPic.outRef = sPic.isRef
        if (!bPic.isRef && bUsedInterView) stats.interViewOnlyBasePictures++

        val outBase = ArrayList<ByteArray>()
        val outSecond = ArrayList<ByteArray>()
        var target = outBase
        var hadAud = false
        var spsEmitted = false
        for (u in units) {
            when (u.type) {
                H264NalType.AUD -> { hadAud = true; outBase += u.toBytes() }
                H264NalType.SPS, H264NalType.SUBSET_SPS -> if (!spsEmitted) { target += o.spsNal; spsEmitted = true; setsEmitted = true }
                H264NalType.PPS -> target += ppsNal(ppsById[ppsIdOf(u)]!!, o)
                H264NalType.SEI -> filterSei(u)?.let { target += it }
                H264NalType.SLICE, H264NalType.IDR -> target = outSecond
                H264NalType.END_OF_SEQ, H264NalType.END_OF_STREAM -> {}
            }
        }
        if (!setsEmitted) {
            outBase.add(0, o.spsNal)
            ppsById.values.sortedBy { it.ppsId }.forEachIndexed { i, p -> outBase.add(1 + i, ppsNal(p, o)) }
            setsEmitted = true
        }
        // Base picture, then the second view (the base picture's marking happens between them, as in MVC).
        val bAfter = markOriginal(bp, bPic, base)
        outBase += writePicture(bp, bPic, bLists, desired = bAfter + second.refs + listOfNotNull(bPic.takeIf { it.outRef }), o)
        val sAfter = markOriginal(sp, sPic, second)
        val secondSlices = writePicture(sp, sPic, sLists, desired = base.refs + sAfter + listOfNotNull(sPic.takeIf { it.outRef }), o)
        val secondAu = ArrayList<ByteArray>()
        if (hadAud) secondAu += H264NalUnit.toBytes(H264NalHeader(0, H264NalType.AUD), byteArrayOf(0xF0.toByte()))
        secondAu += outSecond
        secondAu += secondSlices
        units.filter { it.type == H264NalType.END_OF_SEQ || it.type == H264NalType.END_OF_STREAM }.forEach { secondAu += it.toBytes() }
        stats.outputPictures += 2
        return listOf(outBase, secondAu)
    }

    /**
     * Whether the output can start at this non-IDR access unit: an anchor access unit (G.3: no picture that follows it in
     * output order refers to one that precedes it in decoding order) with an intra base picture and known parameter sets.
     */
    private fun canStartAt(baseNals: List<H264NalUnit>, secondNals: List<H264NalUnit>): Boolean {
        val second = secondNals.firstOrNull() ?: return false
        return second.header.mvc!!.anchorPicFlag && baseNals.all { it.header.nalRefIdc != 0 && isIntra(it) } &&
            ppsById[slicePpsId(baseNals[0])]?.let { it.spsId in spsById } == true &&
            ppsById[slicePpsId(second)]?.let { it.spsId in subsetById } == true
    }

    private fun isIntra(u: H264NalUnit): Boolean =
        com.nuvio.xr.bitstream.BitReader(u.rbsp).run { readUe(); readUe() } % 5 == H264SliceType.I

    /** pic_parameter_set_id of a PPS NAL unit (its first ue(v)). */
    private fun ppsIdOf(u: H264NalUnit): Int = com.nuvio.xr.bitstream.BitReader(u.rbsp).readUe()

    /** pic_parameter_set_id of a slice NAL unit (the third ue(v) of the header). */
    private fun slicePpsId(u: H264NalUnit): Int = com.nuvio.xr.bitstream.BitReader(u.rbsp).run { readUe(); readUe(); readUe() }

    private fun prefixMissing(e: MvcNalExtension) = e.viewId == -1

    private fun parseSlice(u: H264NalUnit, sps: H264Sps, secondView: Boolean): H264Slice = H264Slice.parse(u) { ppsId ->
        val pps = ppsById[ppsId] ?: malformed("slice refers to missing PPS $ppsId")
        val o = outputSets!!
        val want = if (secondView) o.subsetSps.sps.spsId else o.baseSps.spsId
        if (pps.spsId != want) unsupported("PPS $ppsId refers to SPS ${pps.spsId}, active ${if (secondView) "subset " else ""}SPS is $want")
        val idr = if (secondView) !u.header.mvc!!.nonIdrFlag else u.type == H264NalType.IDR
        H264SliceContext(sps, pps, u.type, u.header.nalRefIdc, idr)
    }

    /** At an IDR access unit or a non-IDR start: the SPS / subset SPS pair in use; builds the output SPS when it changes. */
    private fun activate(firstBase: H264NalUnit, firstSecond: H264NalUnit?) {
        val bPps = ppsById[slicePpsId(firstBase)] ?: malformed("base slice refers to a missing PPS")
        val b = spsById[bPps.spsId] ?: malformed("missing SPS ${bPps.spsId}")
        if (firstSecond == null) unsupported("first access unit without the second view")
        val sPps = ppsById[slicePpsId(firstSecond)] ?: malformed("second-view slice refers to a missing PPS")
        val s = subsetById[sPps.spsId] ?: malformed("missing subset SPS ${sPps.spsId}")
        val cur = outputSets
        if (cur != null && cur.baseSps == b && cur.subsetSps == s) return
        outputSets = buildOutput(b, s)
        setsEmitted = false
    }

    private fun checkPicture(p: PicSlices) {
        val f = p.first.header
        for (s in p.slices) {
            val h = s.header
            if (h.fieldPicFlag) unsupported("field pictures (field_pic_flag 1)")
            if (h.frameNum != f.frameNum || h.picOrderCntLsb != f.picOrderCntLsb || h.deltaPicOrderCntBottom != f.deltaPicOrderCntBottom ||
                h.deltaPicOrderCnt0 != f.deltaPicOrderCnt0 || s.nal.header.nalRefIdc == 0 != (p.nalRefIdc == 0) ||
                h.decRefPicMarking != f.decRefPicMarking || h.idrPicId != f.idrPicId
            ) malformed("slices of one picture disagree (frame_num / POC / marking)")
        }
        if (p.nalRefIdc == 0 && p.ext.anchorPicFlag && p.view == 1) malformed("anchor picture with nal_ref_idc 0")
    }

    // ---- decoding-process emulation (per view, H.264 8.2.1, G.8.1, G.8.3) ---------------------------------------------

    /** [start]: nothing before this non-IDR picture is known; its frame_num and POC LSBs become the origin. */
    private fun decodePicture(p: PicSlices, vs: ViewState, start: Boolean): Pic {
        val h = p.first.header
        val sps = p.sps
        val idr = p.first.context.idrPicFlag
        val isRef = p.nalRefIdc != 0
        val maxFn = sps.maxFrameNum
        if (start) {
            vs.prevRefFrameNum = h.frameNum
            vs.prevFrameNum = h.frameNum
            vs.prevFrameNumOffset = 0
            vs.prevPocMsb = 0
            vs.prevPocLsb = h.picOrderCntLsb
        } else if (!idr) {
            if (!vs.started) malformed("view ${p.view} starts without an IDR picture")
            if (h.frameNum != vs.prevRefFrameNum && h.frameNum != (vs.prevRefFrameNum + 1) % maxFn) unsupported("gaps in frame_num (view ${p.view})")
        } else if (h.frameNum != 0) malformed("IDR picture with frame_num ${h.frameNum}")
        vs.started = true
        val marking = h.decRefPicMarking
        if (marking?.mmcos?.any { it.op == 5 } == true) unsupported("memory_management_control_operation 5")
        val top: Int
        val bottom: Int
        when (sps.picOrderCntType) {
            0 -> {
                if (idr) { vs.prevPocMsb = 0; vs.prevPocLsb = 0 }
                val maxLsb = sps.maxPicOrderCntLsb
                val lsb = h.picOrderCntLsb
                val msb = when {
                    lsb < vs.prevPocLsb && vs.prevPocLsb - lsb >= maxLsb / 2 -> vs.prevPocMsb + maxLsb
                    lsb > vs.prevPocLsb && lsb - vs.prevPocLsb > maxLsb / 2 -> vs.prevPocMsb - maxLsb
                    else -> vs.prevPocMsb
                }
                top = msb + lsb
                bottom = top + h.deltaPicOrderCntBottom
                if (isRef) { vs.prevPocMsb = msb; vs.prevPocLsb = lsb }
            }
            else -> {
                val offset = when {
                    idr -> 0
                    vs.prevFrameNum > h.frameNum -> vs.prevFrameNumOffset + maxFn
                    else -> vs.prevFrameNumOffset
                }
                if (sps.picOrderCntType == 1) {
                    val n = sps.offsetForRefFrame.size
                    var abs = if (n != 0) offset + h.frameNum else 0
                    if (!isRef && abs > 0) abs--
                    var expected = 0
                    if (abs > 0) {
                        val cycle = (abs - 1) / n
                        val inCycle = (abs - 1) % n
                        expected = cycle * sps.offsetForRefFrame.sum()
                        for (i in 0..inCycle) expected += sps.offsetForRefFrame[i]
                    }
                    if (!isRef) expected += sps.offsetForNonRefPic
                    top = expected + h.deltaPicOrderCnt0
                    bottom = top + sps.offsetForTopToBottomField + h.deltaPicOrderCnt1
                } else {
                    val t = when {
                        idr -> 0
                        !isRef -> 2 * (offset + h.frameNum) - 1
                        else -> 2 * (offset + h.frameNum)
                    }
                    top = t
                    bottom = t
                }
                vs.prevFrameNumOffset = offset
                vs.prevFrameNum = h.frameNum
            }
        }
        if (isRef) vs.prevRefFrameNum = h.frameNum
        return Pic(p.view, h.frameNum, minOf(top, bottom), isRef, idr)
    }

    /** G.8.3 / 8.2.5 for the picture's own view; returns the view's reference set after it. */
    private fun markOriginal(p: PicSlices, pic: Pic, vs: ViewState): List<Pic> {
        if (!pic.isRef) return vs.refs.toList()
        val m = p.first.header.decRefPicMarking!!
        val sps = p.sps
        val maxRefs = maxOf(sps.maxNumRefFrames, 1)
        if (pic.idr) {
            if (m.longTermReferenceFlag) unsupported("long-term reference pictures (long_term_reference_flag)")
            vs.refs.clear()
        } else if (m.mmcos != null) {
            for (op in m.mmcos) when (op.op) {
                1 -> {
                    val pn = pic.frameNum - (op.differenceOfPicNumsMinus1 + 1)
                    val r = vs.refs.firstOrNull { picNum(it, pic, sps) == pn }
                    if (r != null) vs.refs.remove(r) else if (openStartPoc == null) malformed("MMCO 1 for a missing picture (PicNum $pn)")
                }
                else -> unsupported("long-term reference pictures (memory_management_control_operation ${op.op})")
            }
        } else {
            while (vs.refs.size >= maxRefs) vs.refs.remove(vs.refs.minByOrNull { picNum(it, pic, sps) }!!)
        }
        vs.refs += pic
        if (vs.refs.size > maxRefs) malformed("view ${p.view} holds more than max_num_ref_frames ($maxRefs) reference frames")
        return vs.refs.toList()
    }

    private fun picNum(r: Pic, cur: Pic, sps: H264Sps): Int = if (r.frameNum > cur.frameNum) r.frameNum - sps.maxFrameNum else r.frameNum

    private fun <T> fit(list: List<T?>, n: Int): MutableList<T?> = MutableList(n) { list.getOrNull(it) }

    /** RefPicList0 / RefPicList1 of one slice as MVC builds them (8.2.4.2, G.8.2.1, G.8.2.2). */
    private fun originalLists(s: H264Slice, pic: Pic, vs: ViewState, sps: H264Sps, interView: Pic?, ext: MvcNalExtension): Pair<List<Pic?>, List<Pic?>> {
        val h = s.header
        if (!h.isInter) return emptyList<Pic?>() to emptyList()
        val n0 = h.numRefIdxL0ActiveMinus1 + 1
        val n1 = if (h.isB) h.numRefIdxL1ActiveMinus1 + 1 else 0
        val l0: MutableList<Pic?>
        val l1: MutableList<Pic?>
        if (s.context.idrPicFlag) {
            l0 = fit(emptyList(), n0)
            l1 = fit(emptyList(), n1)
        } else if (!h.isB) {
            l0 = fit(vs.refs.sortedByDescending { picNum(it, pic, sps) }, n0)
            l1 = fit(emptyList(), 0)
        } else {
            val before = vs.refs.filter { it.poc < pic.poc }.sortedByDescending { it.poc }
            val after = vs.refs.filter { it.poc > pic.poc }.sortedBy { it.poc }
            val a = before + after
            val b = (after + before).toMutableList()
            if (b.size > 1 && b == a) { val t = b[0]; b[0] = b[1]; b[1] = t }
            l0 = fit(a, n0)
            l1 = fit(b, n1)
        }
        val o = outputSets!!
        val mvc = o.subsetSps.mvc
        if (pic.view == 1) {
            fun ivRefs(x: Int) = (if (ext.anchorPicFlag) (if (x == 0) mvc.anchorRefsL0 else mvc.anchorRefsL1) else (if (x == 0) mvc.nonAnchorRefsL0 else mvc.nonAnchorRefsL1))[1]
            for ((x, list) in listOf(0 to l0, 1 to l1)) {
                if (x == 1 && !h.isB) continue
                for (vid in ivRefs(x)) {
                    if (vid != o.baseViewId) malformed("inter-view reference to unknown view $vid")
                    if (interView == null) continue
                    val pos = list.indexOfFirst { it == null }
                    if (pos >= 0) list[pos] = interView
                }
            }
            val r0 = modify(h.modL0, l0, n0, pic, vs, sps, interView, ivRefs(0))
            val r1 = if (h.isB) modify(h.modL1, l1, n1, pic, vs, sps, interView, ivRefs(1)) else l1
            return r0 to r1
        }
        return modify(h.modL0, l0, n0, pic, vs, sps, null, emptyList()) to
            (if (h.isB) modify(h.modL1, l1, n1, pic, vs, sps, null, emptyList()) else l1)
    }

    private fun modify(mods: List<RefPicListMod>?, init: List<Pic?>, n: Int, pic: Pic, vs: ViewState, sps: H264Sps, interView: Pic?, ivRefs: List<Int>): List<Pic?> {
        if (mods == null) return init
        val maxPicNum = sps.maxFrameNum
        val curr = pic.frameNum
        val lst = MutableList(n + 1) { init.getOrNull(it) }
        var refIdx = 0
        var pred = curr
        var viewPred = -1
        fun place(t: Pic) {
            if (refIdx >= n) malformed("more reference list modifications than entries")
            for (c in n downTo refIdx + 1) lst[c] = lst[c - 1]
            lst[refIdx++] = t
            var nIdx = refIdx
            for (c in refIdx..n) if (lst[c] !== t) lst[nIdx++] = lst[c]
        }
        for (m in mods) when (m.idc) {
            0, 1 -> {
                val d = m.value + 1
                val noWrap = if (m.idc == 0) (if (pred - d < 0) pred - d + maxPicNum else pred - d) else (if (pred + d >= maxPicNum) pred + d - maxPicNum else pred + d)
                pred = noWrap
                val pn = if (noWrap > curr) noWrap - maxPicNum else noWrap
                place(vs.refs.firstOrNull { picNum(it, pic, sps) == pn } ?: missingPicture(pic, pn))
            }
            2 -> unsupported("long-term reference pictures (modification_of_pic_nums_idc 2)")
            4, 5 -> {
                val maxViewIdx = ivRefs.size - 1
                val d = m.value + 1
                val idx = if (m.idc == 4) (if (viewPred - d < 0) viewPred - d + maxViewIdx + 1 else viewPred - d) else (if (viewPred + d >= maxViewIdx + 1) viewPred + d - (maxViewIdx + 1) else viewPred + d)
                if (idx < 0 || idx > maxViewIdx) malformed("inter-view list modification index $idx")
                viewPred = idx
                if (interView == null) malformed("inter-view list modification without an inter-view picture")
                place(interView)
            }
            else -> malformed("modification_of_pic_nums_idc ${m.idc}")
        }
        return lst.subList(0, n).toList()
    }

    /** The target of a list modification that isn't there: a picture from before a non-IDR start, else a broken stream. */
    private fun missingPicture(cur: Pic, picNum: Int): Pic {
        if (openStartPoc == null) malformed("list modification to a missing picture (PicNum $picNum)")
        return Pic(cur.view, picNum, cur.poc, isRef = true, idr = false).apply { available = false }
    }

    // ---- output ---------------------------------------------------------------------------------------------------

    private fun writePicture(p: PicSlices, pic: Pic, lists: List<Pair<List<Pic?>, List<Pic?>>>, desired: List<Pic>, o: OutputSets): List<ByteArray> {
        val maxFn = o.sps.maxFrameNum
        val outIdr = pic.view == 0 && (pic.idr || !outStarted)
        pic.outAbs = if (outIdr) 0L else outLastRefAbs + 1
        pic.outFrameNum = (pic.outAbs % maxFn).toInt()
        pic.outPoc = 2 * (pic.poc - pocOrigin) + pic.view
        if (outIdr) {
            outRefs.clear()
            outStarted = true
        }
        for (r in outRefs) if (pic.outAbs - r.outAbs >= maxFn) unsupported("frame_num range: a reference ${pic.outAbs - r.outAbs} pictures back (MaxFrameNum $maxFn)")
        // POC: type 0 in the output; check that a decoder derives the intended value (8.2.1.1).
        val maxLsb = o.sps.maxPicOrderCntLsb
        val lsb = Math.floorMod(pic.outPoc, maxLsb)
        if (outIdr) { outPrevPocMsb = 0; outPrevPocLsb = 0 }
        val msb = when {
            lsb < outPrevPocLsb && outPrevPocLsb - lsb >= maxLsb / 2 -> outPrevPocMsb + maxLsb
            lsb > outPrevPocLsb && lsb - outPrevPocLsb > maxLsb / 2 -> outPrevPocMsb - maxLsb
            else -> outPrevPocMsb
        }
        if (msb + lsb != pic.outPoc) unsupported("POC range: output POC ${pic.outPoc} not reachable with $maxLsb LSB values")
        // Marking of the output picture: explicit MMCO 1 for every reference neither view holds any more.
        val keep = desired.toSet()
        val removals = if (pic.outRef && !outIdr) outRefs.filter { it !in keep } else emptyList()
        val marking: DecRefPicMarking? = when {
            !pic.outRef -> null
            outIdr -> DecRefPicMarking(noOutputOfPriorPicsFlag = p.first.header.decRefPicMarking!!.noOutputOfPriorPicsFlag)
            removals.isEmpty() && outRefs.size < o.sps.maxNumRefFrames -> DecRefPicMarking()
            else -> DecRefPicMarking(mmcos = removals.map { Mmco(1, differenceOfPicNumsMinus1 = pic.outFrameNum - outPicNum(it, pic) - 1) })
        }
        val nalRefIdc = if (pic.outRef) maxOf(p.nalRefIdc, 1) else 0
        val nalType = if (outIdr) H264NalType.IDR else H264NalType.SLICE
        val out = ArrayList<ByteArray>()
        for ((i, s) in p.slices.withIndex()) {
            val h = s.header
            val missing = lists[i].let { (a, b) -> (a + b).any { it != null && !it.available } }
            if (missing) stats.missingReferenceSlices++
            val (t0, t1) = if (missing) decodable(lists[i].first, pic) to decodable(lists[i].second, pic) else lists[i]
            if (pic.view == 1 && (t0 + t1).any { it != null && it.view == 0 }) stats.interViewSlices++
            for (r in t0 + t1) if (r != null && r !in outRefs) malformed("reference picture not in the output DPB")
            val (i0, i1) = outInitLists(pic, t0.size, t1.size, h.isB)
            val m0 = if (h.isInter) outModification(t0, i0, pic) else null
            val m1 = if (h.isB) outModification(t1, i1, pic) else null
            if (m0 != null || m1 != null) stats.explicitListSlices++
            diagnose(s, pic, t0, t1)
            val ctx = H264SliceContext(o.sps, s.context.pps, nalType, nalRefIdc, outIdr)
            val nh = h.copy(
                frameNum = pic.outFrameNum,
                idrPicId = if (outIdr) h.idrPicId else 0,
                picOrderCntLsb = lsb,
                deltaPicOrderCntBottom = 0,
                deltaPicOrderCnt0 = 0,
                deltaPicOrderCnt1 = 0,
                modL0 = m0,
                modL1 = m1,
                decRefPicMarking = marking,
            )
            out += s.toNal(H264NalHeader(nalRefIdc, nalType), nh, ctx)
        }
        if (pic.outRef) {
            outRefs.removeAll(removals.toSet())
            outRefs += pic
            if (outRefs.size > o.sps.maxNumRefFrames) unsupported("output DPB: ${outRefs.size} reference frames > max_num_ref_frames ${o.sps.maxNumRefFrames}")
            outLastRefAbs = pic.outAbs
            outPrevPocMsb = msb
            outPrevPocLsb = lsb
        }
        return out
    }

    /** [list] with every picture the output doesn't hold replaced by a decodable one (slices should not use those entries). */
    private fun decodable(list: List<Pic?>, cur: Pic): List<Pic?> {
        if (list.none { it != null && !it.available }) return list
        val standIn = list.firstOrNull { it != null && it.available } ?: outRefs.lastOrNull { it.view == cur.view } ?: outRefs.lastOrNull()
        return list.map { if (it == null || it.available) it else standIn }
    }

    private fun outPicNum(r: Pic, cur: Pic): Int = cur.outFrameNum - (cur.outAbs - r.outAbs).toInt()

    /** The initial lists a plain AVC decoder builds from the output DPB (8.2.4.2.1, 8.2.4.2.3). */
    private fun outInitLists(pic: Pic, n0: Int, n1: Int, isB: Boolean): Pair<List<Pic?>, List<Pic?>> {
        if (!isB) return fit(outRefs.sortedByDescending { outPicNum(it, pic) }, n0) to fit(emptyList(), n1)
        val before = outRefs.filter { it.outPoc < pic.outPoc }.sortedByDescending { it.outPoc }
        val after = outRefs.filter { it.outPoc > pic.outPoc }.sortedBy { it.outPoc }
        val a = before + after
        val b = (after + before).toMutableList()
        if (b.size > 1 && b == a) { val t = b[0]; b[0] = b[1]; b[1] = t }
        return fit(a, n0) to fit(b, n1)
    }

    /** Explicit modification commands that make the output list equal [target]; null when [init] already does. */
    private fun outModification(target: List<Pic?>, init: List<Pic?>, pic: Pic): List<RefPicListMod>? {
        if (target.isEmpty() || target.indices.all { target[it] == null || target[it] === init[it] }) return null
        val fill = target.firstOrNull { it != null } ?: malformed("reference list without any picture")
        val maxFn = outputSets!!.sps.maxFrameNum
        var pred = pic.outFrameNum
        return target.map { t0 ->
            val pn = outPicNum(t0 ?: fill, pic)
            val noWrap = if (pn < 0) pn + maxFn else pn
            val d = noWrap - pred
            pred = noWrap
            when {
                d < 0 -> RefPicListMod(0, -d - 1)
                d > 0 -> RefPicListMod(1, d - 1)
                else -> RefPicListMod(0, maxFn - 1)
            }
        }
    }

    /**
     * Counts slices whose decode may differ from MVC (M4): MVC treats the inter-view picture as neither short- nor
     * long-term with the POC of the current picture (G.8.4); the output has it as a short-term reference at POC - 1,
     * and every other POC distance doubled.
     */
    private fun diagnose(s: H264Slice, pic: Pic, l0: List<Pic?>, l1: List<Pic?>) {
        val h = s.header
        if (!h.isB) return
        val p1 = l1.firstOrNull() ?: return
        if (h.directSpatialMvPredFlag) {
            if (p1.view != pic.view) stats.colZeroRiskSlices++
        } else if (l0.any { it != null && directKey(pic.poc, it.poc, p1.poc) != directKey(pic.outPoc, it.outPoc, p1.outPoc) }) {
            stats.temporalDirectRiskSlices++
        }
        if (s.context.pps.weightedBipredIdc == 2) {
            val differs = l0.any { a -> a != null && l1.any { b -> b != null && implicitW1(pic.poc, a.poc, b.poc) != implicitW1(pic.outPoc, a.outPoc, b.outPoc) } }
            if (differs) stats.implicitWeightRiskSlices++
        }
    }

    private fun filterSei(u: H264NalUnit): ByteArray? {
        val msgs = HevcSei.split(u.rbsp)
        val keep = msgs.filter { it.payloadType !in DROPPED_SEI && it.payloadType !in 23..44 }
        if (keep.isEmpty()) return null
        if (keep.size == msgs.size) return u.toBytes()
        return H264NalUnit.toBytes(H264NalHeader(0, H264NalType.SEI), HevcSei.join(keep))
    }

    private fun buildOutput(b: H264Sps, sub: H264SubsetSps): OutputSets {
        val s = sub.sps
        if (b.profileIdc !in setOf(66, 77, 100)) unsupported("base view profile ${b.profileIdc}")
        if (b.chromaFormatIdc != 1 || b.bitDepthLumaMinus8 != 0 || b.bitDepthChromaMinus8 != 0) unsupported("base view not 4:2:0 8-bit")
        fun same(name: String, x: Any?, y: Any?) { if (x != y) unsupported("second-view SPS differs from the base SPS in $name ($x / $y)") }
        same("chroma_format_idc", b.chromaFormatIdc, s.chromaFormatIdc)
        same("separate_colour_plane_flag", b.separateColourPlaneFlag, s.separateColourPlaneFlag)
        same("bit depth", b.bitDepthLumaMinus8 to b.bitDepthChromaMinus8, s.bitDepthLumaMinus8 to s.bitDepthChromaMinus8)
        same("qpprime_y_zero_transform_bypass_flag", b.qpprimeYZeroTransformBypassFlag, s.qpprimeYZeroTransformBypassFlag)
        same("scaling matrices", b.seqScalingMatrix, s.seqScalingMatrix)
        same("picture size", b.picWidthInMbsMinus1 to b.picHeightInMapUnitsMinus1, s.picWidthInMbsMinus1 to s.picHeightInMapUnitsMinus1)
        same("frame_mbs_only_flag", b.frameMbsOnlyFlag, s.frameMbsOnlyFlag)
        same("mb_adaptive_frame_field_flag", b.mbAdaptiveFrameFieldFlag, s.mbAdaptiveFrameFieldFlag)
        same("direct_8x8_inference_flag", b.direct8x8InferenceFlag, s.direct8x8InferenceFlag)
        same("frame cropping", b.frameCropping, s.frameCropping)
        if (b.mbAdaptiveFrameFieldFlag) unsupported("MBAFF (mb_adaptive_frame_field_flag 1)")
        val mvc = sub.mvc
        if (mvc.numViews != 2) unsupported("${mvc.numViews} views (only stereo, 2 views)")
        val log2Fn = minOf(16, maxOf(b.log2MaxFrameNumMinus4, s.log2MaxFrameNumMinus4) + 4 + 2)
        val log2Poc = if (b.picOrderCntType == 0 && s.picOrderCntType == 0) minOf(16, maxOf(b.log2MaxPicOrderCntLsbMinus4, s.log2MaxPicOrderCntLsbMinus4) + 4 + 2) else 16
        val maxRefs = minOf(16, maxOf(b.maxNumRefFrames, 1) + maxOf(s.maxNumRefFrames, 1) + 1)
        val frameMbs = b.frameSizeInMbs
        val inLevel = H264Levels.byIdc(b.levelIdc)
        val dfbBase = b.vui?.takeIf { it.bitstreamRestrictionFlag }?.maxDecFrameBuffering ?: inLevel?.let { H264Levels.maxDpbFrames(it, frameMbs) } ?: 16
        val dpb = minOf(16, maxOf(maxRefs, 2 * maxOf(dfbBase, 1) + 1))
        val vui = b.vui
        val fps = options.frameRate ?: vui?.takeIf { it.timingInfoPresentFlag && it.numUnitsInTick > 0 }?.let { it.timeScale.toDouble() / (2.0 * it.numUnitsInTick) }
        val mbps = fps?.let { ceil(2 * it * frameMbs).toLong() }
        val level = H264Levels.outputLevel(b.levelIdc, frameMbs, dpb, mbps)
        val outVui = vui?.let { v ->
            var tick = v.numUnitsInTick
            var scale = v.timeScale
            if (v.timingInfoPresentFlag) {
                if (scale * 2 <= 0xFFFFFFFFL) scale *= 2 else if (tick % 2 == 0L) tick /= 2 else unsupported("VUI timing cannot be doubled")
            }
            v.copy(
                numUnitsInTick = tick, timeScale = scale, nalHrd = null, vclHrd = null, lowDelayHrdFlag = false, picStructPresentFlag = false,
                maxDecFrameBuffering = if (v.bitstreamRestrictionFlag) dpb else v.maxDecFrameBuffering,
                maxNumReorderFrames = if (v.bitstreamRestrictionFlag) minOf(dpb, 2 * v.maxNumReorderFrames) else v.maxNumReorderFrames,
            )
        }
        val out = b.copy(
            profileIdc = 100, constraintFlags = 0, levelIdc = level,
            log2MaxFrameNumMinus4 = log2Fn - 4, picOrderCntType = 0, log2MaxPicOrderCntLsbMinus4 = log2Poc - 4,
            deltaPicOrderAlwaysZeroFlag = false, offsetForNonRefPic = 0, offsetForTopToBottomField = 0, offsetForRefFrame = emptyList(),
            maxNumRefFrames = maxRefs, gapsInFrameNumValueAllowedFlag = false, vui = outVui,
        )
        return OutputSets(out, b.levelIdc, b, sub, mvc.viewIds[0], mvc.viewIds[1])
    }

    companion object {
        private val DROPPED_SEI = setOf(0, 1, 6, 7, 8, 10, 11, 12)

        /** DistScaleFactor (8-197, 8-198), or null for the td = 0 case (8.4.1.2.3, 8.4.2.3). */
        fun distScaleFactor(cur: Int, poc0: Int, poc1: Int): Int? {
            if (poc1 - poc0 == 0) return null
            val tb = (cur - poc0).coerceIn(-128, 127)
            val td = (poc1 - poc0).coerceIn(-128, 127)
            val tx = (16384 + Math.abs(td / 2)) / td
            return ((tb * tx + 32) shr 6).coerceIn(-1024, 1023)
        }

        /** Temporal direct: null (mvL0 = mvCol) or the DistScaleFactor. Short-term references only (no long-term input). */
        internal fun directKey(cur: Int, poc0: Int, poc1: Int): Int? = distScaleFactor(cur, poc0, poc1)

        /** Implicit bi-prediction weight w1 (w0 = 64 - w1); 32 for the default case (8.4.2.3). */
        internal fun implicitW1(cur: Int, poc0: Int, poc1: Int): Int {
            val dsf = distScaleFactor(cur, poc0, poc1) ?: return 32
            return if ((dsf shr 2) < -64 || (dsf shr 2) > 128) 32 else dsf shr 2
        }
    }
}

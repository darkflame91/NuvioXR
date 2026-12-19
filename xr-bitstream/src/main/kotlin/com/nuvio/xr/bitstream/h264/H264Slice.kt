package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitString
import com.nuvio.xr.bitstream.BitWriter
import com.nuvio.xr.bitstream.SyntaxIo
import com.nuvio.xr.bitstream.SyntaxReader
import com.nuvio.xr.bitstream.SyntaxWriter
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported

/** Slice types (Table 7-6), slice_type % 5. */
object H264SliceType {
    const val P = 0
    const val B = 1
    const val I = 2
    const val SP = 3
    const val SI = 4
}

/** One ref_pic_list_modification() / ref_pic_list_mvc_modification() entry: modification_of_pic_nums_idc and its value. */
data class RefPicListMod(val idc: Int, val value: Int = 0)

/** One memory_management_control_operation with its arguments (§7.3.3.3). */
data class Mmco(val op: Int, val differenceOfPicNumsMinus1: Int = 0, val longTermPicNum: Int = 0, val longTermFrameIdx: Int = 0, val maxLongTermFrameIdxPlus1: Int = 0)

/** dec_ref_pic_marking() (§7.3.3.3). [mmcos] is null for the sliding window (adaptive_ref_pic_marking_mode_flag 0). */
data class DecRefPicMarking(
    val noOutputOfPriorPicsFlag: Boolean = false,
    val longTermReferenceFlag: Boolean = false,
    val mmcos: List<Mmco>? = null,
)

/** What a slice header's syntax depends on: the NAL header, the active (view) SPS and the PPS. */
data class H264SliceContext(val sps: H264Sps, val pps: H264Pps, val nalType: Int, val nalRefIdc: Int, val idrPicFlag: Boolean) {
    val mvcModification: Boolean get() = nalType == H264NalType.SLICE_EXT || nalType == H264NalType.SLICE_EXT_3D
}

/** slice_header() (H.264 §7.3.3 with the G.7.3.3 MVC list modification). Field and slice-group syntax is parsed. */
data class H264SliceHeader(
    val firstMbInSlice: Int,
    val sliceType: Int,
    val ppsId: Int,
    val colourPlaneId: Int = 0,
    val frameNum: Int,
    val fieldPicFlag: Boolean = false,
    val bottomFieldFlag: Boolean = false,
    val idrPicId: Int = 0,
    val picOrderCntLsb: Int = 0,
    val deltaPicOrderCntBottom: Int = 0,
    val deltaPicOrderCnt0: Int = 0,
    val deltaPicOrderCnt1: Int = 0,
    val redundantPicCnt: Int = 0,
    val directSpatialMvPredFlag: Boolean = false,
    val numRefIdxActiveOverrideFlag: Boolean = false,
    val numRefIdxL0ActiveMinus1: Int = 0,
    val numRefIdxL1ActiveMinus1: Int = 0,
    /** null: ref_pic_list_modification_flag_l0 = 0. */
    val modL0: List<RefPicListMod>? = null,
    val modL1: List<RefPicListMod>? = null,
    val predWeightTable: BitString? = null,
    val decRefPicMarking: DecRefPicMarking? = null,
    val cabacInitIdc: Int = 0,
    val sliceQpDelta: Int = 0,
    val spForSwitchFlag: Boolean = false,
    val sliceQsDelta: Int = 0,
    val disableDeblockingFilterIdc: Int = 0,
    val sliceAlphaC0OffsetDiv2: Int = 0,
    val sliceBetaOffsetDiv2: Int = 0,
) {
    val type: Int get() = sliceType % 5
    val isB: Boolean get() = type == H264SliceType.B
    val isInter: Boolean get() = type == H264SliceType.P || type == H264SliceType.B || type == H264SliceType.SP

    fun syntax(io: SyntaxIo, c: H264SliceContext): H264SliceHeader {
        val sps = c.sps
        val pps = c.pps
        val first = io.ue(firstMbInSlice)
        val st = io.ue(sliceType)
        if (st > 9) malformed("slice_type $st")
        val t = st % 5
        val ppsIdV = io.ue(ppsId)
        val plane = if (sps.separateColourPlaneFlag) io.u(2, colourPlaneId) else 0
        val fn = io.u(sps.log2MaxFrameNumMinus4 + 4, frameNum)
        var field = false
        var bottom = false
        if (!sps.frameMbsOnlyFlag) {
            field = io.flag(fieldPicFlag)
            if (field) bottom = io.flag(bottomFieldFlag)
        }
        val idr = if (c.idrPicFlag) io.ue(idrPicId) else 0
        var lsb = 0
        var dBottom = 0
        var d0 = 0
        var d1 = 0
        if (sps.picOrderCntType == 0) {
            lsb = io.u(sps.log2MaxPicOrderCntLsbMinus4 + 4, picOrderCntLsb)
            if (pps.bottomFieldPicOrderInFramePresentFlag && !field) dBottom = io.se(deltaPicOrderCntBottom)
        }
        if (sps.picOrderCntType == 1 && !sps.deltaPicOrderAlwaysZeroFlag) {
            d0 = io.se(deltaPicOrderCnt0)
            if (pps.bottomFieldPicOrderInFramePresentFlag && !field) d1 = io.se(deltaPicOrderCnt1)
        }
        val rpc = if (pps.redundantPicCntPresentFlag) io.ue(redundantPicCnt) else 0
        val direct = if (t == H264SliceType.B) io.flag(directSpatialMvPredFlag) else false
        var override = false
        var l0 = pps.numRefIdxL0DefaultActiveMinus1
        var l1 = pps.numRefIdxL1DefaultActiveMinus1
        val inter = t == H264SliceType.P || t == H264SliceType.SP || t == H264SliceType.B
        if (inter) {
            override = io.flag(numRefIdxActiveOverrideFlag)
            if (override) {
                l0 = io.ue(numRefIdxL0ActiveMinus1)
                if (t == H264SliceType.B) l1 = io.ue(numRefIdxL1ActiveMinus1)
            }
            val maxIdx = if (field) 31 else 15
            if (l0 > maxIdx || l1 > maxIdx) malformed("num_ref_idx_active_minus1 $l0 / $l1")
        }
        if (!inter) { l0 = 0; l1 = 0 } else if (t != H264SliceType.B) l1 = 0
        var m0: List<RefPicListMod>? = null
        var m1: List<RefPicListMod>? = null
        if (t != H264SliceType.I && t != H264SliceType.SI) {
            m0 = modification(io, modL0, c.mvcModification)
            if (t == H264SliceType.B) m1 = modification(io, modL1, c.mvcModification)
        }
        val pwt = if ((pps.weightedPredFlag && (t == H264SliceType.P || t == H264SliceType.SP)) || (pps.weightedBipredIdc == 1 && t == H264SliceType.B)) {
            io.raw(predWeightTable) { r -> skipPredWeightTable(r, sps.chromaArrayType, l0, if (t == H264SliceType.B) l1 else -1) }
        } else null
        val marking = if (c.nalRefIdc != 0) decRefPicMarkingSyntax(io, decRefPicMarking, c.idrPicFlag) else null
        val cabacInit = if (pps.entropyCodingModeFlag && t != H264SliceType.I && t != H264SliceType.SI) io.ue(cabacInitIdc) else 0
        if (cabacInit > 2) malformed("cabac_init_idc $cabacInit")
        val qp = io.se(sliceQpDelta)
        var sp = false
        var qs = 0
        if (t == H264SliceType.SP || t == H264SliceType.SI) {
            if (t == H264SliceType.SP) sp = io.flag(spForSwitchFlag)
            qs = io.se(sliceQsDelta)
        }
        var dbf = 0
        var alpha = 0
        var beta = 0
        if (pps.deblockingFilterControlPresentFlag) {
            dbf = io.ue(disableDeblockingFilterIdc)
            if (dbf > 2) malformed("disable_deblocking_filter_idc $dbf")
            if (dbf != 1) {
                alpha = io.se(sliceAlphaC0OffsetDiv2)
                beta = io.se(sliceBetaOffsetDiv2)
            }
        }
        return H264SliceHeader(
            first, st, ppsIdV, plane, fn, field, bottom, idr, lsb, dBottom, d0, d1, rpc, direct, override, l0, l1, m0, m1,
            pwt, marking, cabacInit, qp, sp, qs, dbf, alpha, beta,
        )
    }

    companion object {
        private fun modification(io: SyntaxIo, value: List<RefPicListMod>?, mvc: Boolean): List<RefPicListMod>? {
            if (!io.flag(value != null)) return null
            val out = ArrayList<RefPicListMod>()
            var i = 0
            while (true) {
                val cur = if (io.reading) null else value!!.getOrNull(i) ?: RefPicListMod(3)
                val idc = io.ue(cur?.idc ?: 0)
                if (idc == 3) break
                when (idc) {
                    0, 1, 2 -> out += RefPicListMod(idc, io.ue(cur?.value ?: 0))
                    4, 5 -> if (mvc) out += RefPicListMod(idc, io.ue(cur?.value ?: 0)) else malformed("modification_of_pic_nums_idc $idc outside MVC")
                    else -> malformed("modification_of_pic_nums_idc $idc")
                }
                if (out.size > 66) malformed("too many reference list modifications")
                i++
            }
            return out
        }

        private fun decRefPicMarkingSyntax(io: SyntaxIo, v: DecRefPicMarking?, idr: Boolean): DecRefPicMarking {
            val m = v ?: DecRefPicMarking()
            if (idr) return DecRefPicMarking(io.flag(m.noOutputOfPriorPicsFlag), io.flag(m.longTermReferenceFlag))
            if (!io.flag(m.mmcos != null)) return DecRefPicMarking()
            val out = ArrayList<Mmco>()
            var i = 0
            while (true) {
                val cur = if (io.reading) Mmco(0) else m.mmcos!!.getOrNull(i) ?: Mmco(0)
                val op = io.ue(cur.op)
                if (op == 0) break
                if (op > 6) malformed("memory_management_control_operation $op")
                var diff = 0
                var ltpn = 0
                var ltfi = 0
                var maxLt = 0
                if (op == 1 || op == 3) diff = io.ue(cur.differenceOfPicNumsMinus1)
                if (op == 2) ltpn = io.ue(cur.longTermPicNum)
                if (op == 3 || op == 6) ltfi = io.ue(cur.longTermFrameIdx)
                if (op == 4) maxLt = io.ue(cur.maxLongTermFrameIdxPlus1)
                out += Mmco(op, diff, ltpn, ltfi, maxLt)
                if (out.size > 100) malformed("too many memory_management_control_operation entries")
                i++
            }
            return DecRefPicMarking(mmcos = out)
        }

        /** pred_weight_table() (§7.3.3.2), read only to find its end. [l1] is -1 for P / SP slices. */
        internal fun skipPredWeightTable(r: BitReader, chromaArrayType: Int, l0: Int, l1: Int) {
            r.readUe()
            if (chromaArrayType != 0) r.readUe()
            for (list in 0..1) {
                val n = if (list == 0) l0 else l1
                for (i in 0..n) {
                    if (r.readFlag()) { r.readSe(); r.readSe() }
                    if (chromaArrayType != 0 && r.readFlag()) repeat(4) { r.readSe() }
                }
            }
        }
    }
}

/**
 * One coded slice NAL unit (types 1, 5, 20): the header, and where slice_data() starts. [toNal] writes a (changed) header
 * under any context and copies the slice data: CABAC data byte-aligned after new cabac_alignment_one_bits, CAVLC data
 * bit by bit at the new header end.
 */
class H264Slice(val nal: H264NalUnit, val header: H264SliceHeader, val context: H264SliceContext, val headerEndBit: Int) {

    fun toNal(newNalHeader: H264NalHeader, newHeader: H264SliceHeader, newContext: H264SliceContext): ByteArray {
        require(newContext.pps.entropyCodingModeFlag == context.pps.entropyCodingModeFlag) { "entropy coding mode changed" }
        val w = SyntaxWriter(BitWriter(nal.rbsp.size + 16))
        newHeader.syntax(w, newContext)
        val bw = w.writer
        val rbsp = nal.rbsp
        if (context.pps.entropyCodingModeFlag) {
            while (!bw.byteAligned) bw.writeBit(1)
            bw.writeBytes(rbsp, (headerEndBit + 7) / 8, rbsp.size)
        } else {
            val r = BitReader(rbsp)
            val stop = r.stopBitPosition()
            r.seek(headerEndBit)
            bw.writeBitString(r.readBitString(stop - headerEndBit))
            bw.writeRbspTrailingBits()
        }
        return H264NalUnit.toBytes(newNalHeader, bw.toByteArray())
    }

    companion object {
        /** Parses the header; [contextFor] maps the PPS id to the context (Unsupported / Malformed via exceptions). */
        fun parse(nal: H264NalUnit, contextFor: (ppsId: Int) -> H264SliceContext): H264Slice {
            val peek = BitReader(nal.rbsp)
            peek.readUe()
            peek.readUe()
            val ctx = contextFor(peek.readUe())
            val r = SyntaxReader(BitReader(nal.rbsp))
            val h = H264SliceHeader(0, 0, 0, frameNum = 0).syntax(r, ctx)
            val end = r.position
            if (ctx.pps.entropyCodingModeFlag) {
                while (!r.reader.byteAligned) if (r.reader.readBit() != 1) malformed("cabac_alignment_one_bit is 0")
                if (!r.reader.moreRbspData()) malformed("CABAC slice without slice data")
            } else if (r.reader.stopBitPosition() < end) {
                malformed("slice header runs past the rbsp_stop_one_bit")
            }
            if (h.redundantPicCnt > 0) unsupported("redundant pictures (redundant_pic_cnt > 0)")
            return H264Slice(nal, h, ctx, end)
        }

        /** first_mb_in_slice of a slice NAL unit (types 1, 5, 20), or -1 when it cannot be read. */
        fun firstMbInSlice(nal: ByteArray): Int = try {
            val h = H264NalHeader.parse(nal)
            BitReader(com.nuvio.xr.bitstream.Rbsp.unescape(nal, h.size, minOf(nal.size, h.size + 16))).readUe()
        } catch (e: RuntimeException) {
            -1
        }
    }
}

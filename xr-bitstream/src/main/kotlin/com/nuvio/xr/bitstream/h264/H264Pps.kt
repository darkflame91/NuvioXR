package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitString
import com.nuvio.xr.bitstream.BitWriter
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.SyntaxIo
import com.nuvio.xr.bitstream.SyntaxReader
import com.nuvio.xr.bitstream.SyntaxWriter
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported

/** The optional tail of pic_parameter_set_rbsp() (present when more_rbsp_data() after redundant_pic_cnt_present_flag). */
data class H264PpsExtension(
    val transform8x8ModeFlag: Boolean,
    /** pic_scaling_matrix_present_flag = 1: the scaling list flags and lists, verbatim. */
    val picScalingMatrix: BitString?,
    val secondChromaQpIndexOffset: Int,
)

/** pic_parameter_set_rbsp() (H.264 §7.3.2.2). Slice groups (FMO) are Unsupported. */
data class H264Pps(
    val ppsId: Int,
    val spsId: Int,
    val entropyCodingModeFlag: Boolean,
    val bottomFieldPicOrderInFramePresentFlag: Boolean,
    val numRefIdxL0DefaultActiveMinus1: Int,
    val numRefIdxL1DefaultActiveMinus1: Int,
    val weightedPredFlag: Boolean,
    val weightedBipredIdc: Int,
    val picInitQpMinus26: Int,
    val picInitQsMinus26: Int,
    val chromaQpIndexOffset: Int,
    val deblockingFilterControlPresentFlag: Boolean,
    val constrainedIntraPredFlag: Boolean,
    val redundantPicCntPresentFlag: Boolean,
    val extension: H264PpsExtension? = null,
) {
    /** [chromaFormatIdc] of the referenced SPS: it sets the number of scaling lists in the extension. */
    fun syntax(io: SyntaxIo, chromaFormatIdc: Int): H264Pps {
        val id = io.ue(ppsId)
        if (id > 255) malformed("pic_parameter_set_id $id")
        val sid = io.ue(spsId)
        if (sid > 31) malformed("seq_parameter_set_id $sid")
        val cabac = io.flag(entropyCodingModeFlag)
        val bottom = io.flag(bottomFieldPicOrderInFramePresentFlag)
        if (io.ue(0) != 0) unsupported("slice groups (FMO)")
        val l0 = io.ue(numRefIdxL0DefaultActiveMinus1)
        val l1 = io.ue(numRefIdxL1DefaultActiveMinus1)
        if (l0 > 31 || l1 > 31) malformed("num_ref_idx_default_active_minus1")
        val wp = io.flag(weightedPredFlag)
        val wb = io.u(2, weightedBipredIdc)
        if (wb == 3) malformed("weighted_bipred_idc 3")
        val qp = io.se(picInitQpMinus26)
        val qs = io.se(picInitQsMinus26)
        val cqp = io.se(chromaQpIndexOffset)
        val dbf = io.flag(deblockingFilterControlPresentFlag)
        val cip = io.flag(constrainedIntraPredFlag)
        val rpc = io.flag(redundantPicCntPresentFlag)
        val present = if (io.reading) (io as SyntaxReader).reader.moreRbspData() else extension != null
        val ext = if (!present) null else {
            val t8 = io.flag(extension!!.transform8x8ModeFlag.takeIf { !io.reading } ?: false)
            val scaling = if (io.flag(extension.picScalingMatrix != null)) {
                val n = 6 + (if (chromaFormatIdc != 3) 2 else 6) * (if (t8) 1 else 0)
                io.raw(extension.picScalingMatrix) { r ->
                    for (i in 0 until n) if (r.readFlag()) skipScalingList(r, if (i < 6) 16 else 64)
                }
            } else null
            H264PpsExtension(t8, scaling, io.se(extension.secondChromaQpIndexOffset))
        }
        return H264Pps(id, sid, cabac, bottom, l0, l1, wp, wb, qp, qs, cqp, dbf, cip, rpc, ext)
    }

    fun toRbsp(chromaFormatIdc: Int): ByteArray {
        val w = SyntaxWriter(BitWriter())
        syntax(w, chromaFormatIdc)
        w.rbspTrailingBits()
        return w.writer.toByteArray()
    }

    companion object {
        private val placeholder = H264Pps(0, 0, false, false, 0, 0, false, 0, 0, 0, 0, false, false, false, H264PpsExtension(false, null, 0))

        /** The SPS id a PPS refers to (the first two ue(v) fields), to find the chroma format before a full parse. */
        fun peekSpsId(rbsp: ByteArray): ParseResult<Int> = ParseResult.catching {
            val r = BitReader(rbsp)
            r.readUe()
            r.readUe()
        }

        fun parse(rbsp: ByteArray, chromaFormatIdc: Int): ParseResult<H264Pps> = ParseResult.catching {
            val r = SyntaxReader(BitReader(rbsp))
            val pps = placeholder.syntax(r, chromaFormatIdc)
            r.rbspTrailingBits()
            pps
        }
    }
}

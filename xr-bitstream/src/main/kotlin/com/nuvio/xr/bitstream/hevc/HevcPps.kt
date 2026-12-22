package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitString
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.SyntaxIo
import com.nuvio.xr.bitstream.SyntaxReader
import com.nuvio.xr.bitstream.SyntaxWriter
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported

/**
 * pic_parameter_set_rbsp() (H.265 §7.3.2.3 with §F.7.3.2.3). pps_range_extension() and pps_multilayer_extension()
 * are kept verbatim, with the fields that change slice-header syntax decoded ([chromaQpOffsetListEnabled],
 * [pocResetInfoPresent]). Not supported: pps_3d_extension, pps_scc_extension, colour_mapping_enabled_flag = 1.
 */
data class HevcPps(
    val nuhLayerId: Int = 0,
    val ppsId: Int = 0,
    val spsId: Int = 0,
    val dependentSliceSegmentsEnabled: Boolean = false,
    val outputFlagPresent: Boolean = false,
    val numExtraSliceHeaderBits: Int = 0,
    val signDataHidingEnabled: Boolean = false,
    val cabacInitPresent: Boolean = false,
    val numRefIdxL0DefaultActiveMinus1: Int = 0,
    val numRefIdxL1DefaultActiveMinus1: Int = 0,
    val initQpMinus26: Int = 0,
    val constrainedIntraPred: Boolean = false,
    val transformSkipEnabled: Boolean = false,
    val cuQpDeltaEnabled: Boolean = false,
    val diffCuQpDeltaDepth: Int = 0,
    val cbQpOffset: Int = 0,
    val crQpOffset: Int = 0,
    val sliceChromaQpOffsetsPresent: Boolean = false,
    val weightedPred: Boolean = false,
    val weightedBipred: Boolean = false,
    val transquantBypassEnabled: Boolean = false,
    val tilesEnabled: Boolean = false,
    val entropyCodingSyncEnabled: Boolean = false,
    val numTileColumnsMinus1: Int = 0,
    val numTileRowsMinus1: Int = 0,
    val uniformSpacing: Boolean = true,
    val columnWidthMinus1: List<Int> = emptyList(),
    val rowHeightMinus1: List<Int> = emptyList(),
    val loopFilterAcrossTilesEnabled: Boolean = true,
    val loopFilterAcrossSlicesEnabled: Boolean = false,
    val deblockingFilterControlPresent: Boolean = false,
    val deblockingFilterOverrideEnabled: Boolean = false,
    val deblockingFilterDisabled: Boolean = false,
    val betaOffsetDiv2: Int = 0,
    val tcOffsetDiv2: Int = 0,
    val scalingListDataPresent: Boolean = false,
    val scalingListData: BitString? = null,
    val listsModificationPresent: Boolean = false,
    val log2ParallelMergeLevelMinus2: Int = 0,
    val sliceSegmentHeaderExtensionPresent: Boolean = false,
    val extensionPresent: Boolean = false,
    val rangeExtensionFlag: Boolean = false,
    val multilayerExtensionFlag: Boolean = false,
    val extension3dFlag: Boolean = false,
    val sccExtensionFlag: Boolean = false,
    val extension4Bits: Int = 0,
    val rangeExtension: BitString? = null,
    val chromaQpOffsetListEnabled: Boolean = false,
    val multilayerExtension: BitString? = null,
    val pocResetInfoPresent: Boolean = false,
    val extensionData: BitString? = null,
) {
    /** What followed the parsed syntax instead of a clean end (HF10, diagnostics only), or null. */
    var tailNote: String? = null
        internal set

    fun toRbsp(): ByteArray = SyntaxWriter().also { syntax(it, this, nuhLayerId) }.writer.toByteArray()

    companion object {
        fun parse(rbsp: ByteArray, nuhLayerId: Int): ParseResult<HevcPps> =
            ParseResult.catching {
            val io = SyntaxReader(BitReader(rbsp), lenientTail = true)
            syntax(io, null, nuhLayerId).also { it.tailNote = io.tailNote }
        }

        fun syntax(io: SyntaxIo, v: HevcPps?, nuhLayerId: Int): HevcPps {
            val c = v ?: HevcPps(nuhLayerId = nuhLayerId)
            val ppsId = io.ue(c.ppsId)
            if (ppsId > 63) malformed("pps_pic_parameter_set_id $ppsId > 63")
            val spsId = io.ue(c.spsId)
            if (spsId > 15) malformed("pps_seq_parameter_set_id $spsId > 15")
            val dep = io.flag(c.dependentSliceSegmentsEnabled)
            val outFlag = io.flag(c.outputFlagPresent)
            val extraBits = io.u(3, c.numExtraSliceHeaderBits)
            val sdh = io.flag(c.signDataHidingEnabled)
            val cabacInit = io.flag(c.cabacInitPresent)
            val l0 = io.ue(c.numRefIdxL0DefaultActiveMinus1)
            val l1 = io.ue(c.numRefIdxL1DefaultActiveMinus1)
            if (l0 > 14 || l1 > 14) malformed("num_ref_idx_default_active_minus1 > 14")
            val qp = io.se(c.initQpMinus26)
            val cip = io.flag(c.constrainedIntraPred)
            val tskip = io.flag(c.transformSkipEnabled)
            val cuQp = io.flag(c.cuQpDeltaEnabled)
            val cuQpDepth = if (cuQp) io.ue(c.diffCuQpDeltaDepth) else 0
            val cbOff = io.se(c.cbQpOffset)
            val crOff = io.se(c.crQpOffset)
            val sliceChroma = io.flag(c.sliceChromaQpOffsetsPresent)
            val wp = io.flag(c.weightedPred)
            val wbp = io.flag(c.weightedBipred)
            val tqb = io.flag(c.transquantBypassEnabled)
            val tiles = io.flag(c.tilesEnabled)
            val wpp = io.flag(c.entropyCodingSyncEnabled)
            var cols = c.numTileColumnsMinus1; var rows = c.numTileRowsMinus1; var uniform = c.uniformSpacing
            var colW = c.columnWidthMinus1; var rowH = c.rowHeightMinus1; var lfTiles = c.loopFilterAcrossTilesEnabled
            if (tiles) {
                cols = io.ue(cols); rows = io.ue(rows)
                if (cols > 19 || rows > 21) malformed("tile grid ${cols + 1}x${rows + 1}")
                uniform = io.flag(uniform)
                if (!uniform) {
                    colW = io.list(colW, cols, 0) { _, x -> io.ue(x) }
                    rowH = io.list(rowH, rows, 0) { _, x -> io.ue(x) }
                } else { colW = emptyList(); rowH = emptyList() }
                lfTiles = io.flag(lfTiles)
            }
            val lfSlices = io.flag(c.loopFilterAcrossSlicesEnabled)
            val dbCtrl = io.flag(c.deblockingFilterControlPresent)
            var dbOverride = false; var dbDisabled = false; var beta = 0; var tc = 0
            if (dbCtrl) {
                dbOverride = io.flag(c.deblockingFilterOverrideEnabled)
                dbDisabled = io.flag(c.deblockingFilterDisabled)
                if (!dbDisabled) { beta = io.se(c.betaOffsetDiv2); tc = io.se(c.tcOffsetDiv2) }
            }
            val slPresent = io.flag(c.scalingListDataPresent)
            val slData = if (slPresent) io.raw(c.scalingListData) { r -> skipScalingListData(r) } else null
            val listsMod = io.flag(c.listsModificationPresent)
            val pml = io.ue(c.log2ParallelMergeLevelMinus2)
            val sshExt = io.flag(c.sliceSegmentHeaderExtensionPresent)
            val extPresent = io.flag(c.extensionPresent)
            var range = false; var multi = false; var ext3d = false; var scc = false; var ext4 = 0
            if (extPresent) {
                range = io.flag(c.rangeExtensionFlag); multi = io.flag(c.multilayerExtensionFlag)
                ext3d = io.flag(c.extension3dFlag); scc = io.flag(c.sccExtensionFlag); ext4 = io.u(4, c.extension4Bits)
            }
            var rangeBits: BitString? = null
            var chromaQpList = false
            if (range) {
                rangeBits = io.raw(c.rangeExtension) { r ->
                    if (tskip) r.readUe() // log2_max_transform_skip_block_size_minus2
                    r.readFlag() // cross_component_prediction_enabled_flag
                    chromaQpList = r.readFlag()
                    if (chromaQpList) {
                        r.readUe() // diff_cu_chroma_qp_offset_depth
                        val len = r.readUe() + 1
                        if (len > 6) malformed("chroma_qp_offset_list_len_minus1 ${len - 1} > 5")
                        repeat(len) { r.readSe(); r.readSe() }
                    }
                    r.readUe(); r.readUe() // log2_sao_offset_scale_luma / chroma
                }
                if (!io.reading) chromaQpList = c.chromaQpOffsetListEnabled
            }
            var multiBits: BitString? = null
            var pocReset = false
            if (multi) {
                multiBits = io.raw(c.multilayerExtension) { r ->
                    pocReset = r.readFlag()
                    if (r.readFlag()) r.skip(6) // pps_infer_scaling_list_flag, pps_scaling_list_ref_layer_id
                    val numRefLoc = r.readUe()
                    if (numRefLoc > 63) malformed("num_ref_loc_offsets $numRefLoc > 63")
                    repeat(numRefLoc) {
                        r.skip(6) // ref_loc_offset_layer_id
                        if (r.readFlag()) repeat(4) { r.readSe() } // scaled_ref_layer_*_offset
                        if (r.readFlag()) repeat(4) { r.readSe() } // ref_region_*_offset
                        if (r.readFlag()) repeat(4) { r.readUe() } // phase_*
                    }
                    if (r.readFlag()) unsupported("colour_mapping_enabled_flag = 1 (colour gamut scalability)")
                }
                if (!io.reading) pocReset = c.pocResetInfoPresent
            }
            if (ext3d) unsupported("pps_3d_extension (3D-HEVC)")
            if (scc) unsupported("pps_scc_extension (screen content coding)")
            val extData = if (ext4 != 0) io.rawToRbspEnd(c.extensionData) else null
            io.rbspTrailingBits()
            return HevcPps(
                nuhLayerId, ppsId, spsId, dep, outFlag, extraBits, sdh, cabacInit, l0, l1, qp, cip, tskip, cuQp, cuQpDepth, cbOff, crOff,
                sliceChroma, wp, wbp, tqb, tiles, wpp, cols, rows, uniform, colW, rowH, lfTiles, lfSlices, dbCtrl, dbOverride, dbDisabled,
                beta, tc, slPresent, slData, listsMod, pml, sshExt, extPresent, range, multi, ext3d, scc, ext4, rangeBits, chromaQpList,
                multiBits, pocReset, extData,
            )
        }
    }
}

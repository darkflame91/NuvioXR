package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitString
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.SyntaxIo
import com.nuvio.xr.bitstream.SyntaxReader
import com.nuvio.xr.bitstream.SyntaxWriter
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported

/** vui_parameters() (H.265 §E.2.1); hrd_parameters() kept verbatim. */
data class HevcVui(
    val aspectRatioInfoPresent: Boolean = false,
    val aspectRatioIdc: Int = 0,
    val sarWidth: Int = 0,
    val sarHeight: Int = 0,
    val overscanInfoPresent: Boolean = false,
    val overscanAppropriate: Boolean = false,
    val videoSignalTypePresent: Boolean = false,
    val videoFormat: Int = 5,
    val videoFullRange: Boolean = false,
    val colourDescriptionPresent: Boolean = false,
    val colourPrimaries: Int = 2,
    val transferCharacteristics: Int = 2,
    val matrixCoeffs: Int = 2,
    val chromaLocInfoPresent: Boolean = false,
    val chromaSampleLocTypeTopField: Int = 0,
    val chromaSampleLocTypeBottomField: Int = 0,
    val neutralChromaIndication: Boolean = false,
    val fieldSeq: Boolean = false,
    val frameFieldInfoPresent: Boolean = false,
    val defaultDisplayWindow: Boolean = false,
    val defDispWinLeftOffset: Int = 0,
    val defDispWinRightOffset: Int = 0,
    val defDispWinTopOffset: Int = 0,
    val defDispWinBottomOffset: Int = 0,
    val timingInfoPresent: Boolean = false,
    val numUnitsInTick: Long = 0,
    val timeScale: Long = 0,
    val pocProportionalToTiming: Boolean = false,
    val numTicksPocDiffOneMinus1: Long = 0,
    val hrdParametersPresent: Boolean = false,
    val hrdParameters: BitString? = null,
    val bitstreamRestriction: Boolean = false,
    val tilesFixedStructure: Boolean = false,
    val motionVectorsOverPicBoundaries: Boolean = true,
    val restrictedRefPicLists: Boolean = false,
    val minSpatialSegmentationIdc: Int = 0,
    val maxBytesPerPicDenom: Int = 2,
    val maxBitsPerMinCuDenom: Int = 1,
    val log2MaxMvLengthHorizontal: Int = 15,
    val log2MaxMvLengthVertical: Int = 15,
) {
    companion object {
        fun syntax(io: SyntaxIo, v: HevcVui?, maxSubLayersMinus1: Int): HevcVui {
            val c = v ?: HevcVui()
            val arPresent = io.flag(c.aspectRatioInfoPresent)
            var arIdc = c.aspectRatioIdc; var sarW = c.sarWidth; var sarH = c.sarHeight
            if (arPresent) {
                arIdc = io.u(8, arIdc)
                if (arIdc == 255) { sarW = io.u(16, sarW); sarH = io.u(16, sarH) }
            }
            val overscanPresent = io.flag(c.overscanInfoPresent)
            val overscanAppropriate = if (overscanPresent) io.flag(c.overscanAppropriate) else c.overscanAppropriate
            val vstPresent = io.flag(c.videoSignalTypePresent)
            var format = c.videoFormat; var fullRange = c.videoFullRange; var cdPresent = c.colourDescriptionPresent
            var prim = c.colourPrimaries; var trc = c.transferCharacteristics; var mat = c.matrixCoeffs
            if (vstPresent) {
                format = io.u(3, format)
                fullRange = io.flag(fullRange)
                cdPresent = io.flag(cdPresent)
                if (cdPresent) { prim = io.u(8, prim); trc = io.u(8, trc); mat = io.u(8, mat) }
            }
            val clPresent = io.flag(c.chromaLocInfoPresent)
            var clTop = c.chromaSampleLocTypeTopField; var clBottom = c.chromaSampleLocTypeBottomField
            if (clPresent) { clTop = io.ue(clTop); clBottom = io.ue(clBottom) }
            val neutral = io.flag(c.neutralChromaIndication)
            val fieldSeq = io.flag(c.fieldSeq)
            val ffInfo = io.flag(c.frameFieldInfoPresent)
            val ddw = io.flag(c.defaultDisplayWindow)
            var l = c.defDispWinLeftOffset; var rr = c.defDispWinRightOffset; var t = c.defDispWinTopOffset; var b = c.defDispWinBottomOffset
            if (ddw) { l = io.ue(l); rr = io.ue(rr); t = io.ue(t); b = io.ue(b) }
            val timing = io.flag(c.timingInfoPresent)
            var tick = c.numUnitsInTick; var scale = c.timeScale; var pocProp = c.pocProportionalToTiming
            var pocDiff = c.numTicksPocDiffOneMinus1; var hrdPresent = c.hrdParametersPresent; var hrd = c.hrdParameters
            if (timing) {
                tick = io.bits(32, tick)
                scale = io.bits(32, scale)
                pocProp = io.flag(pocProp)
                if (pocProp) pocDiff = io.ueLong(pocDiff)
                hrdPresent = io.flag(hrdPresent)
                if (hrdPresent) hrd = io.raw(hrd) { r -> skipHrdParameters(r, true, maxSubLayersMinus1) }
            }
            val br = io.flag(c.bitstreamRestriction)
            var tfs = c.tilesFixedStructure; var mvob = c.motionVectorsOverPicBoundaries; var rrpl = c.restrictedRefPicLists
            var mss = c.minSpatialSegmentationIdc; var mbpp = c.maxBytesPerPicDenom; var mbmc = c.maxBitsPerMinCuDenom
            var mvh = c.log2MaxMvLengthHorizontal; var mvv = c.log2MaxMvLengthVertical
            if (br) {
                tfs = io.flag(tfs); mvob = io.flag(mvob); rrpl = io.flag(rrpl)
                mss = io.ue(mss); mbpp = io.ue(mbpp); mbmc = io.ue(mbmc); mvh = io.ue(mvh); mvv = io.ue(mvv)
            }
            return HevcVui(
                arPresent, arIdc, sarW, sarH, overscanPresent, overscanAppropriate, vstPresent, format, fullRange, cdPresent, prim, trc,
                mat, clPresent, clTop, clBottom, neutral, fieldSeq, ffInfo, ddw, l, rr, t, b, timing, tick, scale, pocProp, pocDiff,
                hrdPresent, hrd, br, tfs, mvob, rrpl, mss, mbpp, mbmc, mvh, mvv,
            )
        }
    }
}

/** Picture format of an SPS as used by a layer: from the SPS itself, or from a VPS rep_format() (multi-layer SPS). */
data class HevcPicFormat(
    val chromaFormatIdc: Int,
    val separateColourPlane: Boolean,
    val picWidthInLumaSamples: Int,
    val picHeightInLumaSamples: Int,
    val bitDepthLumaMinus8: Int,
    val bitDepthChromaMinus8: Int,
    val conformanceWindow: Boolean,
    val confWinLeftOffset: Int,
    val confWinRightOffset: Int,
    val confWinTopOffset: Int,
    val confWinBottomOffset: Int,
) {
    val chromaArrayType: Int get() = if (separateColourPlane) 0 else chromaFormatIdc
}

/**
 * seq_parameter_set_rbsp() (H.265 §7.3.2.2 with the multi-layer form of §F.7.3.2.2.1). [nuhLayerId] is the
 * nuh_layer_id of the SPS NAL unit, which selects the syntax. With [multiLayerExtSps] (nuh_layer_id > 0 and
 * sps_ext_or_max_sub_layers_minus1 = 7) the PTL, picture format and DPB sizes are not in the SPS but inferred from
 * the VPS ([format], [effectiveMaxSubLayersMinus1]). Not supported: sps_3d_extension, sps_scc_extension.
 */
data class HevcSps(
    val nuhLayerId: Int = 0,
    val vpsId: Int = 0,
    /** sps_max_sub_layers_minus1, or for nuh_layer_id > 0 sps_ext_or_max_sub_layers_minus1 as coded. */
    val maxSubLayersMinus1Coded: Int = 0,
    val temporalIdNesting: Boolean = true,
    val profileTierLevel: ProfileTierLevel? = ProfileTierLevel(true, 0),
    val spsId: Int = 0,
    val updateRepFormat: Boolean = false,
    val spsRepFormatIdx: Int = 0,
    val chromaFormatIdc: Int = 1,
    val separateColourPlane: Boolean = false,
    val picWidthInLumaSamples: Int = 0,
    val picHeightInLumaSamples: Int = 0,
    val conformanceWindow: Boolean = false,
    val confWinLeftOffset: Int = 0,
    val confWinRightOffset: Int = 0,
    val confWinTopOffset: Int = 0,
    val confWinBottomOffset: Int = 0,
    val bitDepthLumaMinus8: Int = 0,
    val bitDepthChromaMinus8: Int = 0,
    val log2MaxPicOrderCntLsbMinus4: Int = 0,
    val subLayerOrderingInfoPresent: Boolean = true,
    /** Indexed by sub-layer (entries not signalled are inferred from the highest one); empty for a multi-layer SPS. */
    val maxDecPicBufferingMinus1: List<Int> = listOf(0),
    val maxNumReorderPics: List<Int> = listOf(0),
    val maxLatencyIncreasePlus1: List<Long> = listOf(0),
    val log2MinLumaCodingBlockSizeMinus3: Int = 0,
    val log2DiffMaxMinLumaCodingBlockSize: Int = 0,
    val log2MinLumaTransformBlockSizeMinus2: Int = 0,
    val log2DiffMaxMinLumaTransformBlockSize: Int = 0,
    val maxTransformHierarchyDepthInter: Int = 0,
    val maxTransformHierarchyDepthIntra: Int = 0,
    val scalingListEnabled: Boolean = false,
    val inferScalingList: Boolean = false,
    val scalingListRefLayerId: Int = 0,
    val scalingListDataPresent: Boolean = false,
    val scalingListData: BitString? = null,
    val ampEnabled: Boolean = false,
    val saoEnabled: Boolean = false,
    val pcmEnabled: Boolean = false,
    val pcmSampleBitDepthLumaMinus1: Int = 0,
    val pcmSampleBitDepthChromaMinus1: Int = 0,
    val log2MinPcmLumaCodingBlockSizeMinus3: Int = 0,
    val log2DiffMaxMinPcmLumaCodingBlockSize: Int = 0,
    val pcmLoopFilterDisabled: Boolean = false,
    val shortTermRefPicSets: List<StRefPicSet> = emptyList(),
    val longTermRefPicsPresent: Boolean = false,
    val ltRefPicPocLsbSps: List<Int> = emptyList(),
    val usedByCurrPicLtSps: List<Boolean> = emptyList(),
    val temporalMvpEnabled: Boolean = false,
    val strongIntraSmoothing: Boolean = false,
    val vuiPresent: Boolean = false,
    val vui: HevcVui? = null,
    val extensionPresent: Boolean = false,
    val rangeExtensionFlag: Boolean = false,
    val multilayerExtensionFlag: Boolean = false,
    val extension3dFlag: Boolean = false,
    val sccExtensionFlag: Boolean = false,
    val extension4Bits: Int = 0,
    /** sps_range_extension(): its 9 flags, first flag in bit 8. */
    val rangeExtensionFlags: Int = 0,
    val interViewMvVertConstraint: Boolean = false,
    val extensionData: BitString? = null,
    /** sps_max_sub_layers_minus1 used for parsing (inferred from the VPS for a multi-layer SPS). */
    val effectiveMaxSubLayersMinus1: Int = maxSubLayersMinus1Coded,
) {
    /** What followed the parsed syntax instead of a clean end (HF10, diagnostics only), or null. */
    var tailNote: String? = null
        internal set

    val multiLayerExtSps: Boolean get() = nuhLayerId != 0 && maxSubLayersMinus1Coded == 7
    val numShortTermRefPicSets: Int get() = shortTermRefPicSets.size
    val numLongTermRefPicsSps: Int get() = ltRefPicPocLsbSps.size
    val log2MaxPicOrderCntLsb: Int get() = log2MaxPicOrderCntLsbMinus4 + 4
    val ctbLog2SizeY: Int get() = log2MinLumaCodingBlockSizeMinus3 + 3 + log2DiffMaxMinLumaCodingBlockSize
    val highPrecisionOffsetsEnabled: Boolean get() = (rangeExtensionFlags ushr 2) and 1 == 1

    /** Picture format for a layer: the SPS's own, or (multi-layer SPS) the VPS rep_format() it refers to. */
    fun format(vps: HevcVps?, layerId: Int): HevcPicFormat {
        if (!multiLayerExtSps) {
            val own = HevcPicFormat(
                chromaFormatIdc, separateColourPlane, picWidthInLumaSamples, picHeightInLumaSamples, bitDepthLumaMinus8,
                bitDepthChromaMinus8, conformanceWindow, confWinLeftOffset, confWinRightOffset, confWinTopOffset, confWinBottomOffset,
            )
            if (layerId == 0) return own
            // A layer > 0 slice using a single-layer SPS: F.7.4.3.2.1 takes the format from the VPS rep_format(), not from the
            // SPS. Use it only when both agree; otherwise refuse rather than guess.
            val ext = vps?.extension ?: unsupported("layer $layerId slice with SPS $spsId needs VPS ${vpsId}'s vps_extension(): ${vps?.extensionIssue ?: "VPS missing"}")
            val rep = ext.repFormatForLayer(layerId)
            val fromVps = HevcPicFormat(
                rep.chromaFormatIdc, rep.separateColourPlane, rep.picWidthInLumaSamples, rep.picHeightInLumaSamples,
                rep.bitDepthLumaMinus8, rep.bitDepthChromaMinus8, rep.conformanceWindow, rep.confWinLeftOffset,
                rep.confWinRightOffset, rep.confWinTopOffset, rep.confWinBottomOffset,
            )
            if (fromVps != own) unsupported("SPS $spsId (nuh_layer_id $nuhLayerId) used by layer $layerId differs from the VPS rep_format(): $own vs $fromVps")
            return fromVps
        }
        val ext = vps?.extension ?: unsupported("multi-layer SPS $spsId needs VPS ${vpsId}'s vps_extension(): ${vps?.extensionIssue ?: "VPS missing"}")
        val rep = if (updateRepFormat) ext.repFormats.getOrNull(spsRepFormatIdx)
            ?: malformed("sps_rep_format_idx $spsRepFormatIdx out of range")
        else ext.repFormatForLayer(layerId)
        return HevcPicFormat(
            rep.chromaFormatIdc, rep.separateColourPlane, rep.picWidthInLumaSamples, rep.picHeightInLumaSamples,
            rep.bitDepthLumaMinus8, rep.bitDepthChromaMinus8, rep.conformanceWindow, rep.confWinLeftOffset,
            rep.confWinRightOffset, rep.confWinTopOffset, rep.confWinBottomOffset,
        )
    }

    /** PicSizeInCtbsY for a layer (§7.4.3.2.1). */
    fun picSizeInCtbsY(vps: HevcVps?, layerId: Int): Int {
        val f = format(vps, layerId)
        val ctb = 1 shl ctbLog2SizeY
        return ((f.picWidthInLumaSamples + ctb - 1) / ctb) * ((f.picHeightInLumaSamples + ctb - 1) / ctb)
    }

    fun toRbsp(): ByteArray = SyntaxWriter().also { syntax(it, this, nuhLayerId) { null } }.writer.toByteArray()

    companion object {
        /** [vpsLookup] is needed only for a multi-layer SPS that carries VUI HRD parameters. */
        fun parse(rbsp: ByteArray, nuhLayerId: Int, vpsLookup: (Int) -> HevcVps? = { null }): ParseResult<HevcSps> =
            ParseResult.catching {
            val io = SyntaxReader(BitReader(rbsp), lenientTail = true)
            syntax(io, null, nuhLayerId, vpsLookup).also { it.tailNote = io.tailNote }
        }

        fun syntax(io: SyntaxIo, v: HevcSps?, nuhLayerId: Int, vpsLookup: (Int) -> HevcVps?): HevcSps {
            val c = v ?: HevcSps(nuhLayerId = nuhLayerId)
            val vpsId = io.u(4, c.vpsId)
            val maxSubCoded = io.u(3, c.maxSubLayersMinus1Coded)
            val multi = nuhLayerId != 0 && maxSubCoded == 7
            if (!multi && maxSubCoded > 6) malformed("sps_max_sub_layers_minus1 $maxSubCoded > 6")
            var effMaxSub = maxSubCoded
            if (multi) {
                // F.7.4.3.2.1: inferred from the VPS; only needed for VUI HRD parsing, so a missing VPS is tolerated until then.
                effMaxSub = if (io.reading) vpsLookup(vpsId)?.maxSubLayersMinus1 ?: -1 else c.effectiveMaxSubLayersMinus1
            }
            var nesting = c.temporalIdNesting
            var ptl: ProfileTierLevel? = null
            if (!multi) {
                nesting = io.flag(nesting)
                ptl = ProfileTierLevel.syntax(io, c.profileTierLevel, true, maxSubCoded)
            }
            val spsId = io.ue(c.spsId)
            if (spsId > 15) malformed("sps_seq_parameter_set_id $spsId > 15")
            var updateRep = c.updateRepFormat; var repIdx = c.spsRepFormatIdx
            var chroma = c.chromaFormatIdc; var separate = c.separateColourPlane; var w = c.picWidthInLumaSamples
            var h = c.picHeightInLumaSamples; var conf = c.conformanceWindow; var cl = c.confWinLeftOffset
            var cr = c.confWinRightOffset; var ct = c.confWinTopOffset; var cb = c.confWinBottomOffset
            var bdl = c.bitDepthLumaMinus8; var bdc = c.bitDepthChromaMinus8
            if (multi) {
                updateRep = io.flag(updateRep)
                if (updateRep) repIdx = io.u(8, repIdx)
            } else {
                chroma = io.ue(chroma)
                if (chroma > 3) malformed("chroma_format_idc $chroma")
                separate = if (chroma == 3) io.flag(separate) else false
                w = io.ue(w); h = io.ue(h)
                conf = io.flag(conf)
                if (conf) { cl = io.ue(cl); cr = io.ue(cr); ct = io.ue(ct); cb = io.ue(cb) }
                bdl = io.ue(bdl); bdc = io.ue(bdc)
                if (bdl > 8 || bdc > 8) malformed("bit depth minus8 $bdl/$bdc > 8")
            }
            val log2PocMinus4 = io.ue(c.log2MaxPicOrderCntLsbMinus4)
            if (log2PocMinus4 > 12) malformed("log2_max_pic_order_cnt_lsb_minus4 $log2PocMinus4 > 12")
            var orderingPresent = c.subLayerOrderingInfoPresent
            var dpb: List<Int> = emptyList(); var reorder: List<Int> = emptyList(); var latency: List<Long> = emptyList()
            if (!multi) {
                orderingPresent = io.flag(orderingPresent)
                val d = MutableList(maxSubCoded + 1) { 0 }; val ro = MutableList(maxSubCoded + 1) { 0 }; val la = MutableList(maxSubCoded + 1) { 0L }
                for (i in (if (orderingPresent) 0 else maxSubCoded)..maxSubCoded) {
                    d[i] = io.ue(if (io.reading) 0 else c.maxDecPicBufferingMinus1[i])
                    ro[i] = io.ue(if (io.reading) 0 else c.maxNumReorderPics[i])
                    la[i] = io.ueLong(if (io.reading) 0 else c.maxLatencyIncreasePlus1[i])
                }
                if (!orderingPresent) for (i in 0 until maxSubCoded) { d[i] = d[maxSubCoded]; ro[i] = ro[maxSubCoded]; la[i] = la[maxSubCoded] }
                dpb = d; reorder = ro; latency = la
            }
            val minCb = io.ue(c.log2MinLumaCodingBlockSizeMinus3)
            val diffCb = io.ue(c.log2DiffMaxMinLumaCodingBlockSize)
            if (minCb + 3 + diffCb > 6) malformed("CTB size 2^${minCb + 3 + diffCb} > 64")
            val minTb = io.ue(c.log2MinLumaTransformBlockSizeMinus2)
            val diffTb = io.ue(c.log2DiffMaxMinLumaTransformBlockSize)
            val thInter = io.ue(c.maxTransformHierarchyDepthInter)
            val thIntra = io.ue(c.maxTransformHierarchyDepthIntra)
            val slEnabled = io.flag(c.scalingListEnabled)
            var infer = c.inferScalingList; var slRef = c.scalingListRefLayerId; var slPresent = c.scalingListDataPresent
            var slData = c.scalingListData
            if (slEnabled) {
                infer = if (multi) io.flag(infer) else false
                if (infer) {
                    slRef = io.u(6, slRef)
                } else {
                    slPresent = io.flag(slPresent)
                    if (slPresent) slData = io.raw(slData) { r -> skipScalingListData(r) }
                }
            }
            val amp = io.flag(c.ampEnabled)
            val sao = io.flag(c.saoEnabled)
            val pcm = io.flag(c.pcmEnabled)
            var pcmL = c.pcmSampleBitDepthLumaMinus1; var pcmC = c.pcmSampleBitDepthChromaMinus1
            var pcmMin = c.log2MinPcmLumaCodingBlockSizeMinus3; var pcmDiff = c.log2DiffMaxMinPcmLumaCodingBlockSize
            var pcmLf = c.pcmLoopFilterDisabled
            if (pcm) {
                pcmL = io.u(4, pcmL); pcmC = io.u(4, pcmC); pcmMin = io.ue(pcmMin); pcmDiff = io.ue(pcmDiff); pcmLf = io.flag(pcmLf)
            }
            val numStRps = io.ue(c.shortTermRefPicSets.size)
            if (numStRps > 64) malformed("num_short_term_ref_pic_sets $numStRps > 64")
            val sets = ArrayList<StRefPicSet>()
            for (i in 0 until numStRps) sets += StRefPicSet.syntax(io, c.shortTermRefPicSets.getOrNull(i), i, numStRps, sets)
            val ltPresent = io.flag(c.longTermRefPicsPresent)
            var ltLsb: List<Int> = emptyList(); var ltUsed: List<Boolean> = emptyList()
            if (ltPresent) {
                val numLt = io.ue(c.ltRefPicPocLsbSps.size)
                if (numLt > 32) malformed("num_long_term_ref_pics_sps $numLt > 32")
                val lsb = ArrayList<Int>(); val used = ArrayList<Boolean>()
                for (i in 0 until numLt) {
                    lsb += io.u(log2PocMinus4 + 4, if (io.reading) 0 else c.ltRefPicPocLsbSps[i])
                    used += io.flag(if (io.reading) false else c.usedByCurrPicLtSps[i])
                }
                ltLsb = lsb; ltUsed = used
            }
            val tmvp = io.flag(c.temporalMvpEnabled)
            val strong = io.flag(c.strongIntraSmoothing)
            val vuiPresent = io.flag(c.vuiPresent)
            var vui: HevcVui? = null
            if (vuiPresent) {
                vui = HevcVui.syntax(io, c.vui, if (effMaxSub < 0) 0 else effMaxSub)
                if (effMaxSub < 0 && vui.hrdParametersPresent) unsupported("multi-layer SPS VUI HRD without the VPS")
            }
            val extPresent = io.flag(c.extensionPresent)
            var range = false; var multiExt = false; var ext3d = false; var scc = false; var ext4 = 0
            if (extPresent) {
                range = io.flag(c.rangeExtensionFlag); multiExt = io.flag(c.multilayerExtensionFlag)
                ext3d = io.flag(c.extension3dFlag); scc = io.flag(c.sccExtensionFlag); ext4 = io.u(4, c.extension4Bits)
            }
            val rangeFlags = if (range) io.u(9, c.rangeExtensionFlags) else 0
            val ivmv = if (multiExt) io.flag(c.interViewMvVertConstraint) else false
            if (ext3d) unsupported("sps_3d_extension (3D-HEVC)")
            if (scc) unsupported("sps_scc_extension (screen content coding)")
            val extData = if (ext4 != 0) io.rawToRbspEnd(c.extensionData) else null
            io.rbspTrailingBits()
            return HevcSps(
                nuhLayerId, vpsId, maxSubCoded, nesting, ptl, spsId, updateRep, repIdx, chroma, separate, w, h, conf, cl, cr, ct, cb,
                bdl, bdc, log2PocMinus4, orderingPresent, dpb, reorder, latency, minCb, diffCb, minTb, diffTb, thInter, thIntra,
                slEnabled, infer, slRef, slPresent, slData, amp, sao, pcm, pcmL, pcmC, pcmMin, pcmDiff, pcmLf, sets, ltPresent, ltLsb,
                ltUsed, tmvp, strong, vuiPresent, vui, extPresent, range, multiExt, ext3d, scc, ext4, rangeFlags, ivmv, extData, effMaxSub,
            )
        }
    }
}

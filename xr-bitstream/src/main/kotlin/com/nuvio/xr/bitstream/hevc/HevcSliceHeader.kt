package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitString
import com.nuvio.xr.bitstream.BitWriter
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.Rbsp
import com.nuvio.xr.bitstream.SyntaxIo
import com.nuvio.xr.bitstream.SyntaxReader
import com.nuvio.xr.bitstream.SyntaxWriter
import com.nuvio.xr.bitstream.ceilLog2
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported

/** slice_type values (Table 7-7). */
object HevcSliceType {
    const val B = 0
    const val P = 1
    const val I = 2
}

/**
 * slice_segment_header() (H.265 §7.3.6.1 in the multi-layer form of §F.7.3.6.1), every syntax element. Elements not
 * present keep their inferred value (e.g. [collocatedFromL0] = true, [numRefIdxL0ActiveMinus1] = the PPS default).
 * For a dependent slice segment only the fields after the "if (!dependent_slice_segment_flag)" block are coded.
 * pred_weight_table() and the slice_segment_header_extension bytes are kept verbatim.
 */
data class HevcSliceHeader(
    val firstSliceSegmentInPic: Boolean = true,
    val noOutputOfPriorPics: Boolean = false,
    val ppsId: Int = 0,
    val dependentSliceSegment: Boolean = false,
    val sliceSegmentAddress: Int = 0,
    val discardableFlag: Boolean = false,
    val crossLayerBlaFlag: Boolean = false,
    /** slice_reserved_flag[i] for the extra slice header bits after discardable_flag / cross_layer_bla_flag. */
    val sliceReservedFlags: List<Boolean> = emptyList(),
    val sliceType: Int = HevcSliceType.I,
    val picOutputFlag: Boolean = true,
    val colourPlaneId: Int = 0,
    val slicePicOrderCntLsb: Int = 0,
    val shortTermRefPicSetSpsFlag: Boolean = false,
    /** The slice's own st_ref_pic_set(num_short_term_ref_pic_sets) when [shortTermRefPicSetSpsFlag] is 0. */
    val shortTermRefPicSet: StRefPicSet? = null,
    val shortTermRefPicSetIdx: Int = 0,
    val numLongTermSps: Int = 0,
    val numLongTermPics: Int = 0,
    /** Per long-term entry i < numLongTermSps + numLongTermPics. */
    val ltIdxSps: List<Int> = emptyList(),
    val pocLsbLt: List<Int> = emptyList(),
    val usedByCurrPicLtFlag: List<Boolean> = emptyList(),
    val deltaPocMsbPresent: List<Boolean> = emptyList(),
    val deltaPocMsbCycleLt: List<Int> = emptyList(),
    val sliceTemporalMvpEnabled: Boolean = false,
    val interLayerPredEnabled: Boolean = false,
    val numInterLayerRefPicsMinus1: Int = 0,
    val interLayerPredLayerIdc: List<Int> = emptyList(),
    val saoLuma: Boolean = false,
    val saoChroma: Boolean = false,
    val numRefIdxActiveOverride: Boolean = false,
    val numRefIdxL0ActiveMinus1: Int = 0,
    val numRefIdxL1ActiveMinus1: Int = 0,
    val refPicListModificationFlagL0: Boolean = false,
    val listEntryL0: List<Int> = emptyList(),
    val refPicListModificationFlagL1: Boolean = false,
    val listEntryL1: List<Int> = emptyList(),
    val mvdL1Zero: Boolean = false,
    val cabacInit: Boolean = false,
    val collocatedFromL0: Boolean = true,
    val collocatedRefIdx: Int = 0,
    val predWeightTable: BitString? = null,
    val fiveMinusMaxNumMergeCand: Int = 0,
    val sliceQpDelta: Int = 0,
    val sliceCbQpOffset: Int = 0,
    val sliceCrQpOffset: Int = 0,
    val cuChromaQpOffsetEnabled: Boolean = false,
    val deblockingFilterOverride: Boolean = false,
    val sliceDeblockingFilterDisabled: Boolean = false,
    val sliceBetaOffsetDiv2: Int = 0,
    val sliceTcOffsetDiv2: Int = 0,
    val sliceLoopFilterAcrossSlicesEnabled: Boolean = false,
    val offsetLenMinus1: Int = 0,
    val entryPointOffsetMinus1: List<Long> = emptyList(),
    /** slice_segment_header_extension_data bytes (after slice_segment_header_extension_length), verbatim. */
    val headerExtension: BitString? = null,
    // Derived, for the rewriter (recomputed on every parse / write).
    /** NumActiveRefLayerPics (F.7.4.7.1). */
    val numActiveRefLayerPics: Int = 0,
    /** NumPicTotalCurr (7-55 plus the inter-layer reference pictures). */
    val numPicTotalCurr: Int = 0,
) {
    val numEntryPointOffsets: Int get() = entryPointOffsetMinus1.size
    val isIntra: Boolean get() = sliceType == HevcSliceType.I
    val isB: Boolean get() = sliceType == HevcSliceType.B

    /** The short-term RPS in use (the slice's own or the SPS one it selects); null for IDR pictures. */
    fun activeShortTermRps(nal: HevcNalHeader, sps: HevcSps): StRefPicSet? = when {
        HevcNalType.isIdr(nal.type) -> null
        shortTermRefPicSetSpsFlag -> sps.shortTermRefPicSets[shortTermRefPicSetIdx]
        else -> shortTermRefPicSet
    }

    companion object {
        /**
         * Parses the header from a slice segment RBSP (without the NAL header). Returns the header and the bit length of
         * the header including byte_alignment() — the slice_segment_data() starts at byte [HevcSliceSegment.dataOffset].
         */
        fun parse(rbsp: ByteArray, nal: HevcNalHeader, sets: HevcParameterSets): ParseResult<Pair<HevcSliceHeader, Int>> =
            ParseResult.catching {
                val io = SyntaxReader(BitReader(rbsp))
                val h = syntax(io, null, nal) { ppsId -> sets.sliceContext(ppsId, nal.layerId) }
                h to io.position
            }

        /** Writes the header (through byte_alignment()) with the parameter sets [contextFor] returns. */
        fun write(h: HevcSliceHeader, nal: HevcNalHeader, w: BitWriter, contextFor: (Int) -> HevcSliceContext): HevcSliceHeader =
            syntax(SyntaxWriter(w), h, nal, contextFor)

        fun syntax(io: SyntaxIo, v: HevcSliceHeader?, nal: HevcNalHeader, contextFor: (Int) -> HevcSliceContext): HevcSliceHeader {
            if (!HevcNalType.isSlice(nal.type)) malformed("NAL type ${nal.type} is not a slice segment")
            val c = v ?: HevcSliceHeader()
            val first = io.flag(c.firstSliceSegmentInPic)
            val noOutput = if (HevcNalType.isIrap(nal.type)) io.flag(c.noOutputOfPriorPics) else false
            val ppsId = io.ue(c.ppsId)
            if (ppsId > 63) malformed("slice_pic_parameter_set_id $ppsId > 63")
            val ctx = contextFor(ppsId)
            val pps = ctx.pps
            val sps = ctx.sps
            var dependent = false
            var address = 0
            if (!first) {
                if (pps.dependentSliceSegmentsEnabled) dependent = io.flag(c.dependentSliceSegment)
                address = io.u(ceilLog2(ctx.picSizeInCtbsY), c.sliceSegmentAddress)
                if (address >= ctx.picSizeInCtbsY) malformed("slice_segment_address $address >= PicSizeInCtbsY ${ctx.picSizeInCtbsY}")
            }
            // A dependent slice segment inherits these from the preceding independent one; keep the given values.
            var h = c.copy(firstSliceSegmentInPic = first, noOutputOfPriorPics = noOutput, ppsId = ppsId, dependentSliceSegment = dependent, sliceSegmentAddress = address)
            if (!dependent) h = independentPart(io, c, h, nal, ctx)
            // Entry points.
            var offLen = h.offsetLenMinus1
            var entries: List<Long> = emptyList()
            if (pps.tilesEnabled || pps.entropyCodingSyncEnabled) {
                val num = io.ue(c.entryPointOffsetMinus1.size)
                if (num > ctx.picSizeInCtbsY * 2 + 440) malformed("num_entry_point_offsets $num too large")
                if (num > 0) {
                    offLen = io.ue(c.offsetLenMinus1)
                    if (offLen > 31) malformed("offset_len_minus1 $offLen > 31")
                    // The limit above grows with the picture size, which is only a number in the stream too.
                    if (num > io.bitsLeft) malformed("$num entry points in ${io.bitsLeft} bits")
                    entries = io.list(c.entryPointOffsetMinus1, num, 0L) { _, x -> io.bits(offLen + 1, x) }
                }
            }
            var ext: BitString? = null
            if (pps.sliceSegmentHeaderExtensionPresent) {
                val len = io.ue(((c.headerExtension?.bitLength ?: 0) / 8))
                if (len > 256) malformed("slice_segment_header_extension_length $len > 256")
                ext = io.raw(c.headerExtension) { r -> r.skip(len * 8) }
                if (ext.bitLength != len * 8) malformed("slice header extension length mismatch")
            }
            io.byteAlignment()
            return h.copy(offsetLenMinus1 = offLen, entryPointOffsetMinus1 = entries, headerExtension = ext)
        }

        private fun independentPart(io: SyntaxIo, c: HevcSliceHeader, base: HevcSliceHeader, nal: HevcNalHeader, ctx: HevcSliceContext): HevcSliceHeader {
            val pps = ctx.pps
            val sps = ctx.sps
            val extra = pps.numExtraSliceHeaderBits
            var i = 0
            var discardable = false
            var crossLayerBla = false
            if (extra > i) { i++; discardable = io.flag(c.discardableFlag) }
            if (extra > i) { i++; crossLayerBla = io.flag(c.crossLayerBlaFlag) }
            val reserved = io.list(c.sliceReservedFlags, extra - i, false) { _, f -> io.flag(f) }
            val sliceType = io.ue(c.sliceType)
            if (sliceType > 2) malformed("slice_type $sliceType")
            val picOutput = if (pps.outputFlagPresent) io.flag(c.picOutputFlag) else true
            val colourPlane = if (ctx.format.separateColourPlane) io.u(2, c.colourPlaneId) else 0
            val idr = HevcNalType.isIdr(nal.type)
            val log2Poc = sps.log2MaxPicOrderCntLsb
            var pocLsb = 0
            if ((nal.layerId > 0 && !ctx.pocLsbNotPresent) || !idr) pocLsb = io.u(log2Poc, c.slicePicOrderCntLsb)
            var stSpsFlag = false
            var stRps: StRefPicSet? = null
            var stIdx = 0
            var numLtSps = 0
            var numLtPics = 0
            val ltIdx = ArrayList<Int>(); val ltLsb = ArrayList<Int>(); val ltUsed = ArrayList<Boolean>()
            val msbPresent = ArrayList<Boolean>(); val msbCycle = ArrayList<Int>()
            var tmvp = false
            var numPicTotalCurr = 0
            if (!idr) {
                stSpsFlag = io.flag(c.shortTermRefPicSetSpsFlag)
                val numSt = sps.numShortTermRefPicSets
                if (!stSpsFlag) {
                    stRps = StRefPicSet.syntax(io, c.shortTermRefPicSet, numSt, numSt, sps.shortTermRefPicSets)
                } else {
                    if (numSt == 0) malformed("short_term_ref_pic_set_sps_flag = 1 with no SPS sets")
                    if (numSt > 1) stIdx = io.u(ceilLog2(numSt), c.shortTermRefPicSetIdx)
                    if (stIdx >= numSt) malformed("short_term_ref_pic_set_idx $stIdx >= $numSt")
                }
                val active = if (stSpsFlag) sps.shortTermRefPicSets[stIdx] else stRps!!
                numPicTotalCurr += active.numUsedByCurr
                if (sps.longTermRefPicsPresent) {
                    if (sps.numLongTermRefPicsSps > 0) numLtSps = io.ue(c.numLongTermSps)
                    if (numLtSps > sps.numLongTermRefPicsSps) malformed("num_long_term_sps $numLtSps > num_long_term_ref_pics_sps")
                    numLtPics = io.ue(c.numLongTermPics)
                    if (numLtSps + numLtPics > 32) malformed("${numLtSps + numLtPics} long-term pictures")
                    for (k in 0 until numLtSps + numLtPics) {
                        if (k < numLtSps) {
                            val idx = if (sps.numLongTermRefPicsSps > 1) io.u(ceilLog2(sps.numLongTermRefPicsSps), c.ltIdxSps.getOrElse(k) { 0 }) else 0
                            if (idx >= sps.numLongTermRefPicsSps) malformed("lt_idx_sps $idx out of range")
                            ltIdx += idx; ltLsb += 0; ltUsed += false
                            if (sps.usedByCurrPicLtSps[idx]) numPicTotalCurr++
                        } else {
                            ltIdx += 0
                            ltLsb += io.u(log2Poc, c.pocLsbLt.getOrElse(k) { 0 })
                            val used = io.flag(c.usedByCurrPicLtFlag.getOrElse(k) { false })
                            ltUsed += used
                            if (used) numPicTotalCurr++
                        }
                        val present = io.flag(c.deltaPocMsbPresent.getOrElse(k) { false })
                        msbPresent += present
                        msbCycle += if (present) io.ue(c.deltaPocMsbCycleLt.getOrElse(k) { 0 }) else 0
                    }
                }
                if (sps.temporalMvpEnabled) tmvp = io.flag(c.sliceTemporalMvpEnabled)
            }
            // Inter-layer prediction (F.7.3.6.1).
            var ilpEnabled = false
            var numIlMinus1 = 0
            var ilIdc: List<Int> = emptyList()
            var numActiveRefLayerPics = 0
            val numDirect = ctx.numDirectRefLayers
            if (nal.layerId > 0 && numDirect > 0) {
                if (ctx.defaultRefLayersActive) {
                    numActiveRefLayerPics = ctx.numRefLayerPics(nal.temporalId)
                } else {
                    ilpEnabled = io.flag(c.interLayerPredEnabled)
                    if (ilpEnabled) {
                        // F.7.4.7.1 sets NumActiveRefLayerPics to 0 when NumRefLayerPics is 0 (every direct reference layer is
                        // excluded at this TemporalId); the interplay with the syntax below is not implemented, so refuse.
                        val usable = ctx.numRefLayerPics(nal.temporalId)
                        if (usable != numDirect) {
                            unsupported("inter_layer_pred_enabled_flag = 1 with NumRefLayerPics $usable != NumDirectRefLayers $numDirect at TemporalId ${nal.temporalId}")
                        }
                        if (numDirect > 1) {
                            if (!ctx.maxOneActiveRefLayer) numIlMinus1 = io.u(ceilLog2(numDirect), c.numInterLayerRefPicsMinus1)
                            numActiveRefLayerPics = if (ctx.maxOneActiveRefLayer) 1 else numIlMinus1 + 1
                            if (numActiveRefLayerPics > numDirect) malformed("num_inter_layer_ref_pics_minus1 $numIlMinus1 >= $numDirect")
                            if (numActiveRefLayerPics != numDirect) {
                                ilIdc = io.list(c.interLayerPredLayerIdc, numActiveRefLayerPics, 0) { _, x -> io.u(ceilLog2(numDirect), x) }
                            }
                        } else {
                            numActiveRefLayerPics = 1
                        }
                    }
                }
            }
            numPicTotalCurr += numActiveRefLayerPics
            var saoL = false; var saoC = false
            if (sps.saoEnabled) {
                saoL = io.flag(c.saoLuma)
                if (ctx.chromaArrayType != 0) saoC = io.flag(c.saoChroma)
            }
            var override = false
            var l0 = pps.numRefIdxL0DefaultActiveMinus1
            var l1 = pps.numRefIdxL1DefaultActiveMinus1
            var modL0 = false; var entL0: List<Int> = emptyList(); var modL1 = false; var entL1: List<Int> = emptyList()
            var mvdL1Zero = false; var cabacInit = false; var colL0 = true; var colIdx = 0
            var pwt: BitString? = null
            var fiveMinus = 0
            val isB = sliceType == HevcSliceType.B
            if (sliceType == HevcSliceType.P || isB) {
                override = io.flag(c.numRefIdxActiveOverride)
                if (override) {
                    l0 = io.ue(c.numRefIdxL0ActiveMinus1)
                    if (isB) l1 = io.ue(c.numRefIdxL1ActiveMinus1)
                    if (l0 > 14 || l1 > 14) malformed("num_ref_idx_active_minus1 > 14")
                }
                if (pps.listsModificationPresent && numPicTotalCurr > 1) {
                    val bits = ceilLog2(numPicTotalCurr)
                    modL0 = io.flag(c.refPicListModificationFlagL0)
                    if (modL0) entL0 = io.list(c.listEntryL0, l0 + 1, 0) { _, x -> io.u(bits, x) }
                    if (isB) {
                        modL1 = io.flag(c.refPicListModificationFlagL1)
                        if (modL1) entL1 = io.list(c.listEntryL1, l1 + 1, 0) { _, x -> io.u(bits, x) }
                    }
                }
                if (isB) mvdL1Zero = io.flag(c.mvdL1Zero)
                if (pps.cabacInitPresent) cabacInit = io.flag(c.cabacInit)
                if (tmvp) {
                    if (isB) colL0 = io.flag(c.collocatedFromL0)
                    if ((colL0 && l0 > 0) || (!colL0 && l1 > 0)) {
                        colIdx = io.ue(c.collocatedRefIdx)
                        if (colIdx > (if (colL0) l0 else l1)) malformed("collocated_ref_idx $colIdx out of range")
                    }
                }
                if ((pps.weightedPred && sliceType == HevcSliceType.P) || (pps.weightedBipred && isB)) {
                    pwt = io.raw(c.predWeightTable) { r -> skipPredWeightTable(r, ctx.chromaArrayType, l0, if (isB) l1 else -1) }
                }
                fiveMinus = io.ue(c.fiveMinusMaxNumMergeCand)
                if (fiveMinus > 4) malformed("five_minus_max_num_merge_cand $fiveMinus > 4")
            }
            val qpDelta = io.se(c.sliceQpDelta)
            var cbOff = 0; var crOff = 0
            if (pps.sliceChromaQpOffsetsPresent) { cbOff = io.se(c.sliceCbQpOffset); crOff = io.se(c.sliceCrQpOffset) }
            val cuChroma = if (pps.chromaQpOffsetListEnabled) io.flag(c.cuChromaQpOffsetEnabled) else false
            val dbOverride = if (pps.deblockingFilterOverrideEnabled) io.flag(c.deblockingFilterOverride) else false
            var dbDisabled = pps.deblockingFilterDisabled
            var beta = pps.betaOffsetDiv2
            var tc = pps.tcOffsetDiv2
            if (dbOverride) {
                dbDisabled = io.flag(c.sliceDeblockingFilterDisabled)
                if (!dbDisabled) { beta = io.se(c.sliceBetaOffsetDiv2); tc = io.se(c.sliceTcOffsetDiv2) }
            }
            val lfAcross = if (pps.loopFilterAcrossSlicesEnabled && (saoL || saoC || !dbDisabled)) io.flag(c.sliceLoopFilterAcrossSlicesEnabled)
            else pps.loopFilterAcrossSlicesEnabled
            return base.copy(
                discardableFlag = discardable, crossLayerBlaFlag = crossLayerBla, sliceReservedFlags = reserved, sliceType = sliceType,
                picOutputFlag = picOutput, colourPlaneId = colourPlane, slicePicOrderCntLsb = pocLsb, shortTermRefPicSetSpsFlag = stSpsFlag,
                shortTermRefPicSet = stRps, shortTermRefPicSetIdx = stIdx, numLongTermSps = numLtSps, numLongTermPics = numLtPics,
                ltIdxSps = ltIdx, pocLsbLt = ltLsb, usedByCurrPicLtFlag = ltUsed, deltaPocMsbPresent = msbPresent,
                deltaPocMsbCycleLt = msbCycle, sliceTemporalMvpEnabled = tmvp, interLayerPredEnabled = ilpEnabled,
                numInterLayerRefPicsMinus1 = numIlMinus1, interLayerPredLayerIdc = ilIdc, saoLuma = saoL, saoChroma = saoC,
                numRefIdxActiveOverride = override, numRefIdxL0ActiveMinus1 = l0, numRefIdxL1ActiveMinus1 = l1,
                refPicListModificationFlagL0 = modL0, listEntryL0 = entL0, refPicListModificationFlagL1 = modL1, listEntryL1 = entL1,
                mvdL1Zero = mvdL1Zero, cabacInit = cabacInit, collocatedFromL0 = colL0, collocatedRefIdx = colIdx, predWeightTable = pwt,
                fiveMinusMaxNumMergeCand = fiveMinus, sliceQpDelta = qpDelta, sliceCbQpOffset = cbOff, sliceCrQpOffset = crOff,
                cuChromaQpOffsetEnabled = cuChroma, deblockingFilterOverride = dbOverride, sliceDeblockingFilterDisabled = dbDisabled,
                sliceBetaOffsetDiv2 = beta, sliceTcOffsetDiv2 = tc, sliceLoopFilterAcrossSlicesEnabled = lfAcross,
                numActiveRefLayerPics = numActiveRefLayerPics, numPicTotalCurr = numPicTotalCurr,
            )
        }

        /**
         * Skips pred_weight_table() (§7.3.6.3). The luma/chroma weight flags are present for every entry: the condition
         * excluding the current picture as a reference only matters with SCC (pps_curr_pic_ref_enabled_flag), which is
         * rejected at PPS parsing. [l1] is -1 for P slices.
         */
        private fun skipPredWeightTable(r: BitReader, chromaArrayType: Int, l0: Int, l1: Int) {
            r.readUe()
            if (chromaArrayType != 0) r.readSe()
            for (l in listOf(l0, l1)) {
                if (l < 0) continue
                val luma = List(l + 1) { r.readFlag() }
                val chroma = if (chromaArrayType != 0) List(l + 1) { r.readFlag() } else List(l + 1) { false }
                for (k in 0..l) {
                    if (luma[k]) { r.readSe(); r.readSe() }
                    if (chroma[k]) repeat(2) { r.readSe(); r.readSe() }
                }
            }
        }
    }
}

/**
 * A slice segment NAL unit: its header, the parsed slice segment header, and where slice_segment_data() starts: RBSP byte
 * [dataOffset] (the header ends with byte_alignment()). [toNal] re-serializes the header, possibly changed and with other
 * parameter sets, and copies the slice data unchanged.
 */
class HevcSliceSegment private constructor(
    val nal: HevcNalHeader,
    val header: HevcSliceHeader,
    val dataOffset: Int,
    /** The NAL unit bytes the slice data is copied from, and where it starts in them; null: from [rbsp]. */
    private val source: ByteArray?,
    private val sourceDataOffset: Int,
    rbsp: ByteArray?,
) {
    /** The slice segment's RBSP (without the NAL unit header); made on demand when parsed from NAL unit bytes. */
    val rbsp: ByteArray by lazy(LazyThreadSafetyMode.NONE) { rbsp ?: Rbsp.unescape(source!!, HevcNalHeader.SIZE, source.size) }

    /** NAL unit bytes for [newHeader] under [contextFor] (default: the original header and the same sets). */
    fun toNal(contextFor: (Int) -> HevcSliceContext, newHeader: HevcSliceHeader = header, newNal: HevcNalHeader = nal): ByteArray {
        if (source == null) return HevcNalUnit.toBytes(newNal, toRbsp(contextFor, newHeader, newNal))
        // The slice data keeps its emulation prevention: a slice header ends with byte_alignment(), so its last byte is
        // never zero, in the old header or the new one, and no 0x00 0x00 can reach across the boundary.
        val w = BitWriter(HEADER_CAPACITY)
        HevcSliceHeader.write(newHeader, newNal, w, contextFor)
        val head = Rbsp.escape(newNal.toBytes(), w.toByteArray())
        val out = head.copyOf(head.size + source.size - sourceDataOffset)
        System.arraycopy(source, sourceDataOffset, out, head.size, source.size - sourceDataOffset)
        return out
    }

    fun toRbsp(contextFor: (Int) -> HevcSliceContext, newHeader: HevcSliceHeader = header, newNal: HevcNalHeader = nal): ByteArray {
        val w = BitWriter(rbsp.size + 16)
        HevcSliceHeader.write(newHeader, newNal, w, contextFor)
        w.writeBytes(rbsp, dataOffset, rbsp.size)
        return w.toByteArray()
    }

    companion object {
        private const val HEADER_CAPACITY = 256

        /** Bytes of a NAL unit unescaped for its slice header; a longer one (many entry points) takes the whole NAL unit. */
        private const val HEADER_PROBE = 1024

        fun parse(nal: HevcNalUnit, sets: HevcParameterSets): ParseResult<HevcSliceSegment> = ParseResult.catching {
            val (h, bits) = HevcSliceHeader.parse(nal.rbsp, nal.header, sets).getOrThrow()
            if (bits % 8 != 0) malformed("slice header not byte aligned")
            HevcSliceSegment(nal.header, h, bits / 8, null, 0, nal.rbsp)
        }

        /**
         * [parse] from the NAL unit bytes without unescaping the slice data: 4K slices are 100 KB and more, and the
         * rewriter only changes their first bytes. [nal] is kept, not copied.
         */
        fun parse(nal: ByteArray, header: HevcNalHeader, sets: HevcParameterSets): ParseResult<HevcSliceSegment> = ParseResult.catching {
            val probeEnd = minOf(nal.size, HevcNalHeader.SIZE + HEADER_PROBE)
            var parsed = HevcSliceHeader.parse(Rbsp.unescape(nal, HevcNalHeader.SIZE, probeEnd), header, sets)
            if (parsed is ParseResult.Malformed && probeEnd < nal.size) {
                parsed = HevcSliceHeader.parse(Rbsp.unescape(nal, HevcNalHeader.SIZE, nal.size), header, sets)
            }
            val (h, bits) = parsed.getOrThrow()
            if (bits % 8 != 0) malformed("slice header not byte aligned")
            HevcSliceSegment(header, h, bits / 8, nal, escapedOffset(nal, HevcNalHeader.SIZE, bits / 8), null)
        }

        /** Index in [nal] of RBSP byte [rbspOffset] (the RBSP starts at [from]). */
        private fun escapedOffset(nal: ByteArray, from: Int, rbspOffset: Int): Int {
            var i = from
            var left = rbspOffset
            var zeros = 0
            while (left > 0) {
                val b = nal[i++].toInt()
                if (zeros >= 2 && b == 0x03) {
                    zeros = 0
                    continue
                }
                zeros = if (b == 0) zeros + 1 else 0
                left--
            }
            return i
        }
    }
}

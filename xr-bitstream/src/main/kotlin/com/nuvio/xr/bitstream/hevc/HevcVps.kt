package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitString
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.SyntaxIo
import com.nuvio.xr.bitstream.SyntaxReader
import com.nuvio.xr.bitstream.SyntaxWriter
import com.nuvio.xr.bitstream.UnsupportedBitstreamException
import com.nuvio.xr.bitstream.ceilLog2
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported

/** One hrd_parameters() entry of the VPS timing info, kept verbatim. */
data class VpsHrd(val hrdLayerSetIdx: Int, val cprmsPresent: Boolean, val hrdParameters: BitString)

/**
 * video_parameter_set_rbsp() (H.265 §7.3.2.1). The base part is decoded field by field and re-serialized; the
 * extension (alignment bits, vps_extension(), vps_extension2_flag and extension data) is kept verbatim in
 * [extensionBits] and decoded read-only into [extension] (Annex F, see [VpsExtension]).
 */
data class HevcVps(
    val vpsId: Int = 0,
    val baseLayerInternal: Boolean = true,
    val baseLayerAvailable: Boolean = true,
    val maxLayersMinus1: Int = 0,
    val maxSubLayersMinus1: Int = 0,
    val temporalIdNesting: Boolean = true,
    val reserved0xffff16Bits: Int = 0xFFFF,
    val profileTierLevel: ProfileTierLevel = ProfileTierLevel(true, 0),
    val subLayerOrderingInfoPresent: Boolean = true,
    /** Indexed by sub-layer 0..maxSubLayersMinus1 (entries not signalled are inferred from the highest one). */
    val maxDecPicBufferingMinus1: List<Int> = listOf(0),
    val maxNumReorderPics: List<Int> = listOf(0),
    val maxLatencyIncreasePlus1: List<Long> = listOf(0),
    val maxLayerId: Int = 0,
    val numLayerSetsMinus1: Int = 0,
    /** layer_id_included_flag[i][j] for i in 1..numLayerSetsMinus1 (index i - 1), j in 0..maxLayerId. */
    val layerIdIncludedFlag: List<List<Boolean>> = emptyList(),
    val timingInfoPresent: Boolean = false,
    val numUnitsInTick: Long = 0,
    val timeScale: Long = 0,
    val pocProportionalToTiming: Boolean = false,
    val numTicksPocDiffOneMinus1: Long = 0,
    val hrd: List<VpsHrd> = emptyList(),
    val extensionFlag: Boolean = false,
    /** Everything after vps_extension_flag up to rbsp_trailing_bits(), verbatim (null when extensionFlag is 0). */
    val extensionBits: BitString? = null,
    /** Decoded vps_extension(); null when absent or not decodable (then [extensionIssue] says why). */
    val extension: VpsExtension? = null,
    val extensionIssue: String? = null,
) {
    /** LayerSetLayerIdList for the layer sets of the base VPS (set 0 is {0}). */
    val baseLayerSets: List<List<Int>>
        get() = listOf(listOf(0)) + layerIdIncludedFlag.map { flags -> flags.indices.filter { flags[it] } }

    fun toRbsp(): ByteArray = SyntaxWriter().also { syntax(it, this) }.writer.toByteArray()

    /** The same VPS without the multi-layer extension (vps_extension_flag = 0). */
    /** What followed the parsed syntax instead of a clean end (diagnostics only), or null. */
    var tailNote: String? = null
        internal set

    fun withoutExtension(): HevcVps = copy(extensionFlag = false, extensionBits = null, extension = null, extensionIssue = null)

    companion object {
        fun parse(rbsp: ByteArray): ParseResult<HevcVps> = ParseResult.catching {
            val io = SyntaxReader(BitReader(rbsp), lenientTail = true)
            syntax(io, null).also { it.tailNote = io.tailNote ?: it.extension?.tailNote }
        }

        fun syntax(io: SyntaxIo, v: HevcVps?): HevcVps {
            val c = v ?: HevcVps()
            val vpsId = io.u(4, c.vpsId)
            val baseInternal = io.flag(c.baseLayerInternal)
            val baseAvailable = io.flag(c.baseLayerAvailable)
            val maxLayersMinus1 = io.u(6, c.maxLayersMinus1)
            val maxSub = io.u(3, c.maxSubLayersMinus1)
            if (maxSub > 6) malformed("vps_max_sub_layers_minus1 $maxSub > 6")
            val nesting = io.flag(c.temporalIdNesting)
            val reserved = io.u(16, c.reserved0xffff16Bits)
            val ptl = ProfileTierLevel.syntax(io, v?.profileTierLevel, true, maxSub)
            val orderingPresent = io.flag(c.subLayerOrderingInfoPresent)
            val dpb = MutableList(maxSub + 1) { 0 }
            val reorder = MutableList(maxSub + 1) { 0 }
            val latency = MutableList(maxSub + 1) { 0L }
            for (i in (if (orderingPresent) 0 else maxSub)..maxSub) {
                dpb[i] = io.ue(if (io.reading) 0 else c.maxDecPicBufferingMinus1[i])
                reorder[i] = io.ue(if (io.reading) 0 else c.maxNumReorderPics[i])
                latency[i] = io.ueLong(if (io.reading) 0 else c.maxLatencyIncreasePlus1[i])
            }
            if (!orderingPresent) for (i in 0 until maxSub) { dpb[i] = dpb[maxSub]; reorder[i] = reorder[maxSub]; latency[i] = latency[maxSub] }
            val maxLayerId = io.u(6, c.maxLayerId)
            val numLayerSetsMinus1 = io.ue(c.numLayerSetsMinus1)
            if (numLayerSetsMinus1 > 1023) malformed("vps_num_layer_sets_minus1 $numLayerSetsMinus1 > 1023")
            val included = io.list(c.layerIdIncludedFlag, numLayerSetsMinus1, emptyList()) { _, row ->
                io.list(row, maxLayerId + 1, false) { _, f -> io.flag(f) }
            }
            val timing = io.flag(c.timingInfoPresent)
            var tick = 0L; var scale = 0L; var pocProp = false; var pocDiff = 0L
            var hrd: List<VpsHrd> = emptyList()
            if (timing) {
                tick = io.bits(32, c.numUnitsInTick)
                scale = io.bits(32, c.timeScale)
                pocProp = io.flag(c.pocProportionalToTiming)
                if (pocProp) pocDiff = io.ueLong(c.numTicksPocDiffOneMinus1)
                val numHrd = io.ue(c.hrd.size)
                if (numHrd > numLayerSetsMinus1 + 1) malformed("vps_num_hrd_parameters $numHrd > vps_num_layer_sets_minus1 + 1")
                hrd = io.list(c.hrd, numHrd, VpsHrd(0, true, BitString.EMPTY)) { i, h ->
                    val lsIdx = io.ue(h.hrdLayerSetIdx)
                    val cprms = if (i > 0) io.flag(h.cprmsPresent) else true
                    val bits = io.raw(if (io.reading) null else h.hrdParameters) { r -> skipHrdParameters(r, cprms, maxSub) }
                    VpsHrd(lsIdx, cprms, bits)
                }
            }
            val extFlag = io.flag(c.extensionFlag)
            var extBits: BitString? = null
            var ext: VpsExtension? = c.extension
            var extIssue: String? = c.extensionIssue
            if (extFlag) {
                if (io is SyntaxReader) {
                    val start = io.reader.position
                    val base = HevcVps(
                        vpsId, baseInternal, baseAvailable, maxLayersMinus1, maxSub, nesting, reserved, ptl, orderingPresent,
                        dpb, reorder, latency, maxLayerId, numLayerSetsMinus1, included,
                    )
                    try {
                        ext = VpsExtension.parse(io.reader, base)
                        extIssue = null
                    } catch (e: UnsupportedBitstreamException) {
                        ext = null
                        extIssue = e.message
                    }
                    io.reader.seek(start)
                }
                extBits = io.rawToRbspEnd(c.extensionBits)
            } else {
                ext = null
                extIssue = null
            }
            io.rbspTrailingBits()
            return HevcVps(
                vpsId, baseInternal, baseAvailable, maxLayersMinus1, maxSub, nesting, reserved, ptl, orderingPresent, dpb, reorder,
                latency, maxLayerId, numLayerSetsMinus1, included, timing, tick, scale, pocProp, pocDiff, hrd, extFlag, extBits, ext, extIssue,
            )
        }
    }
}

/** rep_format() (H.265 §F.7.3.2.1.2). Fields not signalled are inferred from the previous rep_format(). */
data class RepFormat(
    val picWidthInLumaSamples: Int,
    val picHeightInLumaSamples: Int,
    val chromaAndBitDepthPresent: Boolean,
    val chromaFormatIdc: Int,
    val separateColourPlane: Boolean,
    val bitDepthLumaMinus8: Int,
    val bitDepthChromaMinus8: Int,
    val conformanceWindow: Boolean,
    val confWinLeftOffset: Int = 0,
    val confWinRightOffset: Int = 0,
    val confWinTopOffset: Int = 0,
    val confWinBottomOffset: Int = 0,
)

/** One output layer set of vps_extension() with its derived variables (F.7.4.3.1.1). */
data class OutputLayerSet(
    val layerSetIdx: Int,
    /** nuh_layer_id of each layer of the layer set (LayerSetLayerIdList), ascending. */
    val layerIds: List<Int>,
    val outputLayerFlag: List<Boolean>,
    val necessaryLayerFlag: List<Boolean>,
    val profileTierLevelIdx: List<Int>,
    val altOutputLayerFlag: Boolean,
    /** DPB sizes (dpb_size()): per sub-layer j, per layer k; null where not signalled. */
    val maxVpsDecPicBufferingMinus1: List<List<Int?>> = emptyList(),
    val maxVpsNumReorderPics: List<Int?> = emptyList(),
    val maxVpsLatencyIncreasePlus1: List<Long?> = emptyList(),
)

/**
 * The decoded vps_extension() (H.265 §F.7.3.2.1.1, semantics §F.7.4.3.1.1), read-only: what MV-HEVC rewriting and
 * multi-layer SPS / slice parsing need. Not supported (parse throws [UnsupportedBitstreamException]): external base
 * layer (vps_base_layer_internal_flag = 0), additional layer sets (num_add_layer_sets > 0). vps_vui() is not
 * decoded ([vuiPresent]); it is the last part of the extension, so nothing this library needs follows it.
 */
data class VpsExtension(
    /** All profile_tier_level() structures: index 0 is the base VPS one, then the extension ones. */
    val profileTierLevels: List<ProfileTierLevel>,
    val splittingFlag: Boolean,
    /** scalability_mask_flag[0..15]; index 1 = multiview. */
    val scalabilityMask: List<Boolean>,
    val dimensionIdLenMinus1: List<Int>,
    /** layer_id_in_nuh[i] for layer index i = 0..MaxLayersMinus1. */
    val layerIdInNuh: List<Int>,
    /** ScalabilityId[i][smIdx]. */
    val scalabilityId: List<List<Int>>,
    val viewIdLen: Int,
    val viewIdVal: List<Int>,
    /** direct_dependency_flag[i][j] by layer index. */
    val directDependencyFlag: List<List<Boolean>>,
    /** DependencyFlag[i][j] (direct or indirect) by layer index. */
    val dependencyFlag: List<List<Boolean>>,
    /** sub_layers_vps_max_minus1[i] by layer index (inferred = vps_max_sub_layers_minus1). */
    val subLayersVpsMaxMinus1: List<Int>,
    /** max_tid_il_ref_pics_plus1[i][j] by layer index (inferred 7). */
    val maxTidIlRefPicsPlus1: List<List<Int>>,
    val defaultRefLayersActive: Boolean,
    val numProfileTierLevelMinus1: Int,
    val numAddOlss: Int,
    val defaultOutputLayerIdc: Int,
    val outputLayerSets: List<OutputLayerSet>,
    val repFormats: List<RepFormat>,
    val repFormatIdxPresent: Boolean,
    /** vps_rep_format_idx[i] by layer index. */
    val vpsRepFormatIdx: List<Int>,
    val maxOneActiveRefLayer: Boolean,
    val pocLsbAligned: Boolean,
    /** poc_lsb_not_present_flag[i] by layer index. */
    val pocLsbNotPresent: List<Boolean>,
    val directDepTypeLenMinus2: Int,
    val directDependencyAllLayers: Boolean,
    val directDependencyAllLayersType: Int,
    /** direct_dependency_type[i][j] by layer index (-1 where there is no dependency). */
    val directDependencyType: List<List<Int>>,
    val nonVuiExtensionData: BitString,
    val vuiPresent: Boolean,
    /** vps_extension2_flag (only known when vps_vui() is absent). */
    val extension2Flag: Boolean?,
) {
    /** What followed the parsed syntax instead of a clean end (diagnostics only), or null. */
    var tailNote: String? = null
        internal set

    val maxLayersMinus1: Int get() = layerIdInNuh.size - 1

    /** LayerIdxInVps[nuhLayerId], or -1 when the layer is not in the VPS. */
    fun layerIdx(nuhLayerId: Int): Int = layerIdInNuh.indexOf(nuhLayerId)

    /** ViewOrderIdx of a layer (ScalabilityId[i][1]). */
    fun viewOrderIdx(nuhLayerId: Int): Int = scalabilityId[requireLayer(nuhLayerId)][1]

    /** ViewId of a layer: view_id_val[ViewOrderIdx] (0 when view_id_len is 0; Malformed when ViewOrderIdx >= NumViews). */
    fun viewId(nuhLayerId: Int): Int {
        if (viewIdLen == 0) return 0
        val idx = viewOrderIdx(nuhLayerId)
        return viewIdVal.getOrNull(idx) ?: malformed("ViewOrderIdx $idx of layer $nuhLayerId >= NumViews ${viewIdVal.size}")
    }

    /** IdDirectRefLayer[nuhLayerId]: the nuh_layer_id of each direct reference layer, in layer index order. */
    fun directRefLayers(nuhLayerId: Int): List<Int> {
        val i = requireLayer(nuhLayerId)
        return (0..maxLayersMinus1).filter { directDependencyFlag[i][it] }.map { layerIdInNuh[it] }
    }

    fun numDirectRefLayers(nuhLayerId: Int): Int = directRefLayers(nuhLayerId).size

    /** RepFormat used by a layer whose SPS does not override it (vps_rep_format_idx). */
    fun repFormatForLayer(nuhLayerId: Int): RepFormat = repFormats[vpsRepFormatIdx[requireLayer(nuhLayerId)]]

    /**
     * numRefLayerPics for default_ref_layers_active_flag (F.7.4.7.1): direct reference layers usable at [temporalId].
     */
    fun numRefLayerPics(nuhLayerId: Int, temporalId: Int): Int {
        val li = requireLayer(nuhLayerId)
        return directRefLayers(nuhLayerId).count { refId ->
            val ri = layerIdx(refId)
            subLayersVpsMaxMinus1[ri] >= temporalId && (temporalId == 0 || maxTidIlRefPicsPlus1[ri][li] > temporalId)
        }
    }

    private fun requireLayer(nuhLayerId: Int): Int =
        layerIdx(nuhLayerId).also { if (it < 0) malformed("nuh_layer_id $nuhLayerId is not in the VPS") }

    companion object {
        /** Reads from just after vps_extension_flag (alignment bits first). [base] is the VPS base part. */
        internal fun parse(r: BitReader, base: HevcVps): VpsExtension {
            while (!r.byteAligned) if (r.readBit() != 1) malformed("vps_extension_alignment_bit_equal_to_one is 0")
            if (!base.baseLayerInternal) unsupported("vps_base_layer_internal_flag = 0 (external base layer)")
            val maxLayersMinus1 = minOf(62, base.maxLayersMinus1)
            val n = maxLayersMinus1 + 1
            val ptls = ArrayList<ProfileTierLevel>()
            ptls += base.profileTierLevel
            if (base.maxLayersMinus1 > 0 && base.baseLayerInternal) {
                ptls += inheritProfile(ProfileTierLevel.syntax(SyntaxReader(r), null, false, base.maxSubLayersMinus1), ptls.last())
            }
            val splitting = r.readFlag()
            val mask = List(16) { r.readFlag() }
            val numScalabilityTypes = mask.count { it }
            val dimLenMinus1 = MutableList(numScalabilityTypes) { 0 }
            for (j in 0 until numScalabilityTypes - (if (splitting) 1 else 0)) dimLenMinus1[j] = r.readBits(3)
            if (splitting && numScalabilityTypes > 0) {
                val sum = (0 until numScalabilityTypes - 1).sumOf { dimLenMinus1[it] + 1 }
                if (sum >= 6) malformed("dimension_id_len sum $sum leaves no bits for the last dimension")
                dimLenMinus1[numScalabilityTypes - 1] = 6 - sum - 1
            }
            val nuhIdPresent = r.readFlag()
            val layerIdInNuh = MutableList(n) { it }
            val dimensionId = MutableList(n) { MutableList(numScalabilityTypes) { 0 } }
            for (i in 1..maxLayersMinus1) {
                if (nuhIdPresent) {
                    layerIdInNuh[i] = r.readBits(6)
                    if (layerIdInNuh[i] <= layerIdInNuh[i - 1]) malformed("layer_id_in_nuh[$i] not increasing")
                }
                if (!splitting) for (j in 0 until numScalabilityTypes) dimensionId[i][j] = r.readBits(dimLenMinus1[j] + 1)
            }
            if (splitting) {
                // F-2: dimension_id from the bits of nuh_layer_id.
                val offsets = IntArray(numScalabilityTypes + 1)
                for (j in 1..numScalabilityTypes) offsets[j] = offsets[j - 1] + dimLenMinus1[j - 1] + 1
                for (i in 0..maxLayersMinus1) for (j in 0 until numScalabilityTypes) {
                    dimensionId[i][j] = (layerIdInNuh[i] and ((1 shl offsets[j + 1]) - 1)) ushr offsets[j]
                }
            }
            // F-3: ScalabilityId, ViewOrderIdx, NumViews.
            val scalabilityId = List(n) { i ->
                var j = 0
                List(16) { sm -> if (mask[sm]) dimensionId[i][j++] else 0 }
            }
            var numViews = 1
            for (i in 1..maxLayersMinus1) {
                if ((0 until i).none { scalabilityId[it][1] == scalabilityId[i][1] }) numViews++
            }
            val viewIdLen = r.readBits(4)
            val viewIdVal = if (viewIdLen > 0) List(numViews) { r.readBits(viewIdLen) } else emptyList()
            val direct = List(n) { MutableList(n) { false } }
            for (i in 1..maxLayersMinus1) for (j in 0 until i) direct[i][j] = r.readFlag()
            // F-4: DependencyFlag.
            val dep = List(n) { i -> MutableList(n) { j -> direct[i][j] } }
            for (i in 0 until n) for (j in 0 until n) for (k in 0 until i) if (direct[i][k] && dep[k][j]) dep[i][j] = true
            val numIndependentLayers = (0 until n).count { i -> (0 until n).none { direct[i][it] } }
            if (numIndependentLayers > 1) {
                val numAddLayerSets = r.readUe()
                if (numAddLayerSets > 0) unsupported("num_add_layer_sets = $numAddLayerSets (additional layer sets)")
            }
            val subLayersPresent = r.readFlag()
            val subLayersMax = List(n) { if (subLayersPresent) r.readBits(3) else base.maxSubLayersMinus1 }
            val maxTidPresent = r.readFlag()
            val maxTid = List(n) { MutableList(n) { 7 } }
            if (maxTidPresent) for (i in 0 until maxLayersMinus1) for (j in i + 1..maxLayersMinus1) {
                if (direct[j][i]) maxTid[i][j] = r.readBits(3)
            }
            val defaultRefLayersActive = r.readFlag()
            val numPtlMinus1 = r.readUe()
            if (numPtlMinus1 > 63) malformed("vps_num_profile_tier_level_minus1 $numPtlMinus1 > 63")
            for (i in (if (base.baseLayerInternal) 2 else 1)..numPtlMinus1) {
                val present = r.readFlag()
                val p = ProfileTierLevel.syntax(SyntaxReader(r), null, present, base.maxSubLayersMinus1)
                ptls += if (present) p else inheritProfile(p, ptls.last())
            }
            // Layer sets (base VPS only; additional layer sets rejected above).
            val layerSets = base.baseLayerSets
            layerSets.forEach { ids ->
                ids.firstOrNull { it != 0 && !layerIdInNuh.contains(it) }?.let {
                    unsupported("layer set contains nuh_layer_id $it, which is not in layer_id_in_nuh (LayerSetLayerIdList would need filtering)")
                }
            }
            val numLayerSets = layerSets.size
            var numAddOlss = 0
            var defaultOutputLayerIdc = 0
            if (numLayerSets > 1) {
                numAddOlss = r.readUe()
                if (numAddOlss > 1023) malformed("num_add_olss $numAddOlss > 1023")
                defaultOutputLayerIdc = r.readBits(2)
            }
            val defaultIdc = minOf(defaultOutputLayerIdc, 2)
            val numOls = numAddOlss + numLayerSets
            val olss = ArrayList<OutputLayerSet>()
            olss += OutputLayerSet(0, listOf(0), listOf(true), listOf(true), listOf(0), false)
            for (i in 1 until numOls) {
                val lsIdx = if (numLayerSets > 2 && i >= numLayerSets) r.readBits(ceilLog2(numLayerSets - 1)) + 1
                else if (i >= numLayerSets) 1 else i
                if (lsIdx >= numLayerSets) malformed("layer_set_idx_for_ols_minus1 points past the layer sets")
                val ids = layerSets[lsIdx]
                val output: List<Boolean> = if (i > base.numLayerSetsMinus1 || defaultIdc == 2) {
                    List(ids.size) { r.readFlag() }
                } else if (defaultIdc == 0) {
                    List(ids.size) { true }
                } else {
                    val highest = ids.max()
                    ids.map { it == highest }
                }
                // F-11: NecessaryLayerFlag.
                val necessary = MutableList(ids.size) { false }
                for (k in ids.indices) if (output[k]) {
                    necessary[k] = true
                    val cur = layerIdInNuh.indexOf(ids[k])
                    for (rr in 0 until k) {
                        val ref = layerIdInNuh.indexOf(ids[rr])
                        if (cur >= 0 && ref >= 0 && dep[cur][ref]) necessary[rr] = true
                    }
                }
                val ptlIdx = ids.indices.map { k ->
                    if (necessary[k] && numPtlMinus1 > 0) r.readBits(ceilLog2(numPtlMinus1 + 1)) else 0
                }
                val numOutput = output.count { it }
                val highestOutput = ids.filterIndexed { k, _ -> output[k] }.maxOrNull()
                val alt = if (numOutput == 1 && highestOutput != null) {
                    val hi = layerIdInNuh.indexOf(highestOutput)
                    if (hi >= 0 && (0 until n).any { direct[hi][it] }) r.readFlag() else false
                } else false
                olss += OutputLayerSet(lsIdx, ids, output, necessary, ptlIdx, alt)
            }
            val numRepMinus1 = r.readUe()
            if (numRepMinus1 > 255) malformed("vps_num_rep_formats_minus1 $numRepMinus1 > 255")
            val reps = ArrayList<RepFormat>()
            for (i in 0..numRepMinus1) reps += readRepFormat(r, reps.lastOrNull())
            val repIdxPresent = if (numRepMinus1 > 0) r.readFlag() else false
            val repIdx = MutableList(n) { minOf(it, numRepMinus1) }
            if (repIdxPresent) for (i in (if (base.baseLayerInternal) 1 else 0)..maxLayersMinus1) {
                repIdx[i] = r.readBits(ceilLog2(numRepMinus1 + 1))
                if (repIdx[i] > numRepMinus1) malformed("vps_rep_format_idx[$i] ${repIdx[i]} > $numRepMinus1")
            }
            val maxOneActive = r.readFlag()
            val pocLsbAligned = r.readFlag()
            val pocLsbNotPresent = MutableList(n) { false }
            for (i in 1..maxLayersMinus1) if ((0 until n).none { direct[i][it] }) pocLsbNotPresent[i] = r.readFlag()
            // dpb_size() (F.7.3.2.1.3).
            for (i in 1 until numOls) {
                val ols = olss[i]
                val maxSubInSet = ols.layerIds.maxOf { id -> subLayersMax[layerIdInNuh.indexOf(id).coerceAtLeast(0)] }
                val subLayerFlagInfoPresent = r.readFlag()
                val dpbBuf = ArrayList<List<Int?>>()
                val dpbReorder = ArrayList<Int?>()
                val dpbLatency = ArrayList<Long?>()
                for (j in 0..maxSubInSet) {
                    val present = if (j > 0 && subLayerFlagInfoPresent) r.readFlag() else j == 0
                    if (present) {
                        dpbBuf += ols.layerIds.indices.map { k ->
                            if (ols.necessaryLayerFlag[k] && (base.baseLayerInternal || ols.layerIds[k] != 0)) r.readUe() else null
                        }
                        dpbReorder += r.readUe()
                        dpbLatency += r.readUeLong()
                    } else {
                        // Inferred equal to the values of sub-layer j - 1.
                        dpbBuf += dpbBuf.last(); dpbReorder += dpbReorder.last(); dpbLatency += dpbLatency.last()
                    }
                }
                olss[i] = ols.copy(maxVpsDecPicBufferingMinus1 = dpbBuf, maxVpsNumReorderPics = dpbReorder, maxVpsLatencyIncreasePlus1 = dpbLatency)
            }
            val depTypeLenMinus2 = r.readUe()
            if (depTypeLenMinus2 > 30) malformed("direct_dep_type_len_minus2 $depTypeLenMinus2 > 30")
            val allLayers = r.readFlag()
            var allType = 0
            val depType = List(n) { MutableList(n) { -1 } }
            if (allLayers) {
                allType = r.readBitsLong(depTypeLenMinus2 + 2).toInt()
                for (i in 0 until n) for (j in 0 until n) if (direct[i][j]) depType[i][j] = allType
            } else {
                for (i in (if (base.baseLayerInternal) 1 else 0)..maxLayersMinus1) {
                    for (j in (if (base.baseLayerInternal) 0 else 1) until i) {
                        if (direct[i][j]) depType[i][j] = r.readBitsLong(depTypeLenMinus2 + 2).toInt()
                    }
                }
            }
            val nonVuiLen = r.readUe()
            if (nonVuiLen > 4096) malformed("vps_non_vui_extension_length $nonVuiLen > 4096")
            val nonVui = r.readBitString(nonVuiLen * 8)
            val vuiPresent = r.readFlag()
            var ext2: Boolean? = null
            var tail: String? = null
            if (!vuiPresent) {
                ext2 = r.readFlag()
                // End check: only extension data (when vps_extension2_flag) may follow, then rbsp_trailing_bits()
                // (noted).
                if (ext2) { while (r.moreRbspData()) r.readBit() }
                val save = r.position
                tail = r.skipRbspTrailingBits()
                r.seek(save)
            }
            return VpsExtension(
                ptls, splitting, mask, dimLenMinus1, layerIdInNuh, scalabilityId, viewIdLen, viewIdVal, direct, dep, subLayersMax,
                maxTid, defaultRefLayersActive, numPtlMinus1, numAddOlss, defaultOutputLayerIdc, olss, reps, repIdxPresent, repIdx,
                maxOneActive, pocLsbAligned, pocLsbNotPresent, depTypeLenMinus2, allLayers, allType, depType, nonVui, vuiPresent, ext2,
            ).also { it.tailNote = tail }
        }

        /** A PTL with profilePresentFlag = 0 takes the profile of the previous one (F.7.4.3.1.1). */
        private fun inheritProfile(p: ProfileTierLevel, prev: ProfileTierLevel) = p.copy(
            generalProfileSpace = prev.generalProfileSpace, generalTierFlag = prev.generalTierFlag,
            generalProfileIdc = prev.generalProfileIdc, generalProfileCompatibilityFlags = prev.generalProfileCompatibilityFlags,
            generalConstraintFlags = prev.generalConstraintFlags,
        )

        private fun readRepFormat(r: BitReader, prev: RepFormat?): RepFormat {
            val w = r.readBits(16)
            val h = r.readBits(16)
            val present = r.readFlag()
            if (!present && prev == null) malformed("first rep_format() without chroma_and_bit_depth_vps_present_flag")
            var chroma = prev?.chromaFormatIdc ?: 1
            var separate = prev?.separateColourPlane ?: false
            var bdl = prev?.bitDepthLumaMinus8 ?: 0
            var bdc = prev?.bitDepthChromaMinus8 ?: 0
            if (present) {
                chroma = r.readBits(2)
                separate = if (chroma == 3) r.readFlag() else false
                bdl = r.readBits(4)
                bdc = r.readBits(4)
            }
            val conf = r.readFlag()
            return if (conf) RepFormat(w, h, present, chroma, separate, bdl, bdc, true, r.readUe(), r.readUe(), r.readUe(), r.readUe())
            else RepFormat(w, h, present, chroma, separate, bdl, bdc, false)
        }
    }
}

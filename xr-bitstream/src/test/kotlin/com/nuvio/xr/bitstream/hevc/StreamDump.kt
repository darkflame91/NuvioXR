package com.nuvio.xr.bitstream.hevc

/** Human-readable summary of an analyzed stream (printed by the tests; used to cross-check with FFmpeg trace_headers). */
object StreamDump {
    fun summary(a: StreamAnalyzer): String = buildString {
        appendLine("== ${a.stream.name}: ${a.nalCount} NAL units, ${a.slices.size} slices, EPBs ${a.emulationPreventionBytes()}")
        appendLine("NAL types by layer: ${a.nalTypesByLayer.toSortedMap()}")
        for (v in a.vpsList.distinctBy { it.toRbsp().contentHashCode() }) {
            val e = v.extension
            appendLine("VPS ${v.vpsId}: maxLayers ${v.maxLayersMinus1 + 1} maxSub ${v.maxSubLayersMinus1 + 1} profile ${v.profileTierLevel.generalProfileIdc} level ${v.profileTierLevel.generalLevelIdc} layerSets ${v.baseLayerSets} timing ${v.timingInfoPresent}")
            if (e != null) {
                appendLine("  ext: layers ${e.layerIdInNuh} viewIds ${e.layerIdInNuh.map { e.viewId(it) }} viewOrder ${e.layerIdInNuh.map { e.viewOrderIdx(it) }} mask ${e.scalabilityMask.indices.filter { e.scalabilityMask[it] }} splitting ${e.splittingFlag}")
                appendLine("  ext: ptls ${e.profileTierLevels.map { "${it.generalProfileIdc}@${it.generalLevelIdc}" }} directRef ${e.layerIdInNuh.map { e.directRefLayers(it) }} defaultRefActive ${e.defaultRefLayersActive} maxOneActive ${e.maxOneActiveRefLayer} pocLsbAligned ${e.pocLsbAligned} pocLsbNotPresent ${e.pocLsbNotPresent}")
                appendLine("  ext: reps ${e.repFormats.map { "${it.picWidthInLumaSamples}x${it.picHeightInLumaSamples} c${it.chromaFormatIdc} b${it.bitDepthLumaMinus8 + 8}" }} repIdx ${e.vpsRepFormatIdx} olss ${e.outputLayerSets.map { "ls${it.layerSetIdx}${it.layerIds} out${it.outputLayerFlag} ptl${it.profileTierLevelIdx} dpb${it.maxVpsDecPicBufferingMinus1} reorder${it.maxVpsNumReorderPics}" }}")
                appendLine("  ext: depType ${e.directDependencyType} vui ${e.vuiPresent} ext2 ${e.extension2Flag} nonVui ${e.nonVuiExtensionData.bitLength / 8}B")
            } else appendLine("  ext: ${v.extensionIssue}")
        }
        for (s in a.spsList.distinctBy { it.toRbsp().contentHashCode() }) {
            appendLine("SPS ${s.spsId} (layer ${s.nuhLayerId}, vps ${s.vpsId}): multiLayer ${s.multiLayerExtSps} profile ${s.profileTierLevel?.generalProfileIdc} ${s.picWidthInLumaSamples}x${s.picHeightInLumaSamples} pocLsb ${s.log2MaxPicOrderCntLsb} ctb ${1 shl s.ctbLog2SizeY} stRps ${s.numShortTermRefPicSets} lt ${s.longTermRefPicsPresent} tmvp ${s.temporalMvpEnabled} sao ${s.saoEnabled} vui ${s.vuiPresent} ext [range ${s.rangeExtensionFlag} multi ${s.multilayerExtensionFlag}] dpb ${s.maxDecPicBufferingMinus1} reorder ${s.maxNumReorderPics} updateRep ${s.updateRepFormat}")
            appendLine("  rps: ${s.shortTermRefPicSets.map { it.deltaPocS0 + it.deltaPocS1 }}")
        }
        for (p in a.ppsList.distinctBy { it.toRbsp().contentHashCode() }) {
            appendLine("PPS ${p.ppsId} (layer ${p.nuhLayerId}, sps ${p.spsId}): extraBits ${p.numExtraSliceHeaderBits} tiles ${p.tilesEnabled} wpp ${p.entropyCodingSyncEnabled} listsMod ${p.listsModificationPresent} wp ${p.weightedPred}/${p.weightedBipred} sshExt ${p.sliceSegmentHeaderExtensionPresent} ext [range ${p.rangeExtensionFlag} multi ${p.multilayerExtensionFlag}] dep ${p.dependentSliceSegmentsEnabled}")
        }
        for (layer in a.slices.map { it.nal.layerId }.distinct().sorted()) {
            val ls = a.slicesOfLayer(layer)
            appendLine("layer $layer: ${ls.size} slices; types ${ls.groupingBy { it.header.sliceType }.eachCount()}; nal ${ls.groupingBy { it.nal.type }.eachCount()}; ilp ${ls.groupingBy { "${it.header.interLayerPredEnabled}/${it.header.numActiveRefLayerPics}" }.eachCount()}; spsRps ${ls.count { it.header.shortTermRefPicSetSpsFlag }}; listMod ${ls.count { it.header.refPicListModificationFlagL0 || it.header.refPicListModificationFlagL1 }}; extraBits ${ls.groupingBy { "${it.header.discardableFlag}/${it.header.crossLayerBlaFlag}" }.eachCount()}")
            appendLine("  first: " + ls.take(12).joinToString(" ") { "${it.header.slicePicOrderCntLsb}${"BPI"[it.header.sliceType]}" })
        }
        if (a.unsupported.isNotEmpty()) appendLine("unsupported (${a.unsupported.size}): ${a.unsupported.distinctBy { it.substringAfter(": ") }.take(5)}")
        if (a.failures.isNotEmpty()) appendLine("FAILURES (${a.failures.size}): ${a.failures.take(10)}")
    }

    /** Base-layer slice fields in FFmpeg trace_headers naming, one line per slice, for diffing against a trace. */
    fun traceLines(a: StreamAnalyzer, layer: Int = 0): List<String> = a.slicesOfLayer(layer).map { s ->
        val h = s.header
        "first_slice_segment_in_pic_flag=${if (h.firstSliceSegmentInPic) 1 else 0} slice_type=${h.sliceType} " +
            "slice_pic_order_cnt_lsb=${h.slicePicOrderCntLsb} short_term_ref_pic_set_sps_flag=${if (h.shortTermRefPicSetSpsFlag) 1 else 0} " +
            "slice_qp_delta=${h.sliceQpDelta} num_entry_point_offsets=${h.numEntryPointOffsets} five_minus_max_num_merge_cand=${h.fiveMinusMaxNumMergeCand}"
    }
}

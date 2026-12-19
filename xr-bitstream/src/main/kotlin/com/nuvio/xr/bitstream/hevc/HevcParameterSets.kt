package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.malformed
import com.nuvio.xr.bitstream.unsupported

/**
 * The parameter sets seen so far, by id (VPS 0..15, SPS 0..15, PPS 0..63; one id space for all layers, a later set
 * with the same id replaces the earlier one, as in decoding). Feed every non-VCL NAL unit through [accept] in
 * decoding order; slice headers are parsed against the sets active at that point.
 */
class HevcParameterSets {
    val vps = HashMap<Int, HevcVps>()
    val sps = HashMap<Int, HevcSps>()
    val pps = HashMap<Int, HevcPps>()

    fun put(v: HevcVps) { vps[v.vpsId] = v }
    fun put(s: HevcSps) { sps[s.spsId] = s }
    fun put(p: HevcPps) { pps[p.ppsId] = p }

    /**
     * Parses and stores a VPS / SPS / PPS NAL unit; returns the result (Ok(null) for other NAL types). A set that
     * fails to parse is not stored.
     */
    fun accept(nal: HevcNalUnit): ParseResult<Any?> = when (nal.header.type) {
        HevcNalType.VPS -> HevcVps.parse(nal.rbsp).also { r -> r.getOrNull()?.let { put(it) } }
        HevcNalType.SPS -> HevcSps.parse(nal.rbsp, nal.header.layerId) { vps[it] }.also { r -> r.getOrNull()?.let { put(it) } }
        HevcNalType.PPS -> HevcPps.parse(nal.rbsp, nal.header.layerId).also { r -> r.getOrNull()?.let { put(it) } }
        else -> ParseResult.Ok(null)
    }

    /** The context for a slice of layer [layerId] that refers to PPS [ppsId]. */
    fun sliceContext(ppsId: Int, layerId: Int): HevcSliceContext {
        val p = pps[ppsId] ?: malformed("slice refers to missing PPS $ppsId")
        val s = sps[p.spsId] ?: malformed("PPS $ppsId refers to missing SPS ${p.spsId}")
        val v = vps[s.vpsId]
        if (layerId > 0 && v?.extension == null) {
            unsupported("slice of layer $layerId needs VPS ${s.vpsId}'s vps_extension(): ${v?.extensionIssue ?: "VPS missing"}")
        }
        return HevcSliceContext(v, s, p, layerId)
    }
}

/** The parameter sets a slice segment header is parsed or written with, and the values derived from them. */
class HevcSliceContext(val vps: HevcVps?, val sps: HevcSps, val pps: HevcPps, val layerId: Int) {
    val format: HevcPicFormat = sps.format(vps, layerId)
    val chromaArrayType: Int get() = format.chromaArrayType
    val picSizeInCtbsY: Int = sps.picSizeInCtbsY(vps, layerId)
    private val ext: VpsExtension? = if (layerId > 0) vps?.extension else null

    /** poc_lsb_not_present_flag of this layer (0 for the base layer). */
    val pocLsbNotPresent: Boolean = ext?.let { it.pocLsbNotPresent[it.layerIdx(layerId)] } ?: false
    val numDirectRefLayers: Int = ext?.numDirectRefLayers(layerId) ?: 0
    val defaultRefLayersActive: Boolean = ext?.defaultRefLayersActive ?: false
    val maxOneActiveRefLayer: Boolean = ext?.maxOneActiveRefLayer ?: false
    fun numRefLayerPics(temporalId: Int): Int = ext?.numRefLayerPics(layerId, temporalId) ?: 0
}

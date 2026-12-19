package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.Rbsp

/** One parsed slice segment and where it came from. */
data class SliceRecord(val index: Int, val nal: HevcNalHeader, val header: HevcSliceHeader, val dataOffset: Int)

/**
 * Walks a stream in decode order: parses every VPS / SPS / PPS and slice segment header, checks NAL <-> RBSP and
 * parse -> write byte equality, and collects failures (as strings) instead of stopping at the first.
 */
class StreamAnalyzer(val stream: TestStream) {
    val sets = HevcParameterSets()
    val vpsList = ArrayList<HevcVps>()
    val spsList = ArrayList<HevcSps>()
    val ppsList = ArrayList<HevcPps>()
    val slices = ArrayList<SliceRecord>()
    val failures = ArrayList<String>()
    val unsupported = ArrayList<String>()
    var nalCount = 0
        private set
    val nalTypesByLayer = HashMap<Int, MutableMap<Int, Int>>()

    fun run(): StreamAnalyzer {
        stream.allNals.forEachIndexed { i, bytes -> analyze(i, bytes) }
        return this
    }

    private fun analyze(i: Int, bytes: ByteArray) {
        nalCount++
        val nal = HevcNalUnit.parse(bytes)
        val where = "${stream.name} NAL #$i type ${nal.header.type} layer ${nal.header.layerId}"
        nalTypesByLayer.getOrPut(nal.header.layerId) { HashMap() }.merge(nal.header.type, 1, Int::plus)
        if (!nal.toBytes().contentEquals(bytes)) failures += "$where: NAL -> RBSP -> NAL differs"
        when (nal.header.type) {
            HevcNalType.VPS, HevcNalType.SPS, HevcNalType.PPS -> {
                when (val r = sets.accept(nal)) {
                    is ParseResult.Ok -> {
                        val rbsp = when (val v = r.value) {
                            is HevcVps -> { vpsList += v; v.toRbsp() }
                            is HevcSps -> { spsList += v; v.toRbsp() }
                            is HevcPps -> { ppsList += v; v.toRbsp() }
                            else -> error("unexpected $v")
                        }
                        if (!rbsp.contentEquals(nal.rbsp)) failures += "$where: parameter set re-serialization differs (${rbsp.size} vs ${nal.rbsp.size} bytes)"
                        (r.value as? HevcVps)?.extensionIssue?.let { unsupported += "$where: vps_extension: $it" }
                    }
                    is ParseResult.Unsupported -> unsupported += "$where: ${r.reason}"
                    is ParseResult.Malformed -> failures += "$where: malformed: ${r.reason}"
                }
            }
            in 0..9, in 16..21 -> when (val r = HevcSliceSegment.parse(nal, sets)) {
                is ParseResult.Ok -> {
                    val seg = r.value
                    slices += SliceRecord(i, nal.header, seg.header, seg.dataOffset)
                    val ctx = { ppsId: Int -> sets.sliceContext(ppsId, nal.header.layerId) }
                    val rbsp = seg.toRbsp(ctx)
                    if (!rbsp.contentEquals(nal.rbsp)) failures += "$where: slice re-serialization differs"
                    if (!seg.toNal(ctx).contentEquals(bytes)) failures += "$where: slice NAL re-serialization differs"
                }
                is ParseResult.Unsupported -> unsupported += "$where: ${r.reason}"
                is ParseResult.Malformed -> failures += "$where: malformed slice: ${r.reason}"
            }
            else -> {}
        }
    }

    fun slicesOfLayer(layerId: Int) = slices.filter { it.nal.layerId == layerId }

    /** Checks every NAL unit round-trips through emulation prevention (also for types not parsed). */
    fun emulationPreventionBytes(): Int = stream.allNals.sumOf { Rbsp.countEmulationPreventionBytes(it, 2) }
}

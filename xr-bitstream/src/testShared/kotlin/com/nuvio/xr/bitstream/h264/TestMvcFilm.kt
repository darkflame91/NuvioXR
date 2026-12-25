package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.BitWriter
import com.nuvio.xr.bitstream.SyntaxWriter

/**
 * A small made-up MVC film (BL18): groups of four pictures, an I picture first, then (but for the first group, which
 * starts with an IDR picture) one leading picture, then trailing ones. Every group has other PPSs, and a slice header read
 * with the PPS of the group before or after is malformed. The slice data is not decodable.
 */
object TestMvcFilm {
    const val GROUP = 4

    /** One access unit; [index]: its place in output order. */
    class Unit(val index: Int, val key: Boolean, val leading: Boolean, val sets: List<ByteArray>, val base: ByteArray, val second: ByteArray) {
        val nals: List<ByteArray> get() = sets + base + second
    }

    private val sps = H264Sps(
        profileIdc = 100, constraintFlags = 0, levelIdc = 30, spsId = 0, log2MaxFrameNumMinus4 = 0, picOrderCntType = 0,
        log2MaxPicOrderCntLsbMinus4 = 2, maxNumRefFrames = 2, picWidthInMbsMinus1 = 3, picHeightInMapUnitsMinus1 = 2,
        vui = H264Vui(timingInfoPresentFlag = true, numUnitsInTick = 1001, timeScale = 48000, fixedFrameRateFlag = true,
            bitstreamRestrictionFlag = true, maxNumReorderFrames = 1, maxDecFrameBuffering = 2),
    )
    private val subset = H264SubsetSps(
        sps.copy(profileIdc = 128, vui = null),
        MvcSpsExtension(
            viewIds = listOf(0, 1),
            anchorRefsL0 = listOf(emptyList(), listOf(0)), anchorRefsL1 = listOf(emptyList(), emptyList()),
            nonAnchorRefsL0 = listOf(emptyList(), listOf(0)), nonAnchorRefsL1 = listOf(emptyList(), emptyList()),
            levelValues = BitWriter().apply {
                writeUe(0); writeBits(30, 8); writeUe(0); writeBits(0, 3); writeUe(0); writeUe(0); writeUe(1)
            }.toBitString(),
        ),
        null, null,
    )

    private fun pps(group: Int, id: Int) = H264Pps(id, 0, false, false, 0, 0, false, 0, group % 20, 0, 0, group % 2 == 1, false, false)

    /** The access units of [groups] groups in decoding order. */
    fun units(groups: Int): List<Unit> {
        val out = ArrayList<Unit>()
        var frameNum = 0
        for (group in 0 until groups) for (n in 0 until GROUP) {
            val leading = group > 0 && n == 1
            val index = group * GROUP + if (group == 0) n else if (n == 0) 1 else if (n == 1) 0 else n
            if (group == 0 && n == 0) frameNum = 0 else if (out.last().let { !it.leading }) frameNum++
            out += unit(group, index, n == 0, leading, frameNum % 16)
        }
        return out
    }

    private fun unit(group: Int, index: Int, key: Boolean, leading: Boolean, frameNum: Int): Unit {
        val idr = key && group == 0
        val refIdc = if (leading) 0 else 2
        val header = H264SliceHeader(0, if (key) 7 else 5, 0, frameNum = frameNum, picOrderCntLsb = index * 2 % 64,
            decRefPicMarking = if (leading) null else DecRefPicMarking())
        val type = if (idr) H264NalType.IDR else H264NalType.SLICE
        val base = slice(H264NalHeader(refIdc, type), header, H264SliceContext(sps, pps(group, 0), type, refIdc, idr))
        val second = slice(H264NalHeader(refIdc, H264NalType.SLICE_EXT, MvcNalExtension(!idr, 0, 1, 0, key, true)),
            header.copy(sliceType = 5, ppsId = 1), H264SliceContext(subset.sps, pps(group, 1), H264NalType.SLICE_EXT, refIdc, idr))
        val sets = if (!key) emptyList() else listOf(
            H264NalUnit.toBytes(H264NalHeader(3, H264NalType.SPS), sps.toRbsp()),
            H264NalUnit.toBytes(H264NalHeader(3, H264NalType.SUBSET_SPS), subset.toRbsp()),
            H264NalUnit.toBytes(H264NalHeader(3, H264NalType.PPS), pps(group, 0).toRbsp(1)),
            H264NalUnit.toBytes(H264NalHeader(3, H264NalType.PPS), pps(group, 1).toRbsp(1)),
        )
        return Unit(index, key, leading, sets, base, second)
    }

    /** The "slice data" reads as disable_deblocking_filter_idc 7 where the PPS promises that syntax element wrongly. */
    private fun slice(nal: H264NalHeader, header: H264SliceHeader, context: H264SliceContext): ByteArray {
        val writer = SyntaxWriter(BitWriter())
        header.syntax(writer, context)
        writer.writer.writeBits(0b0001000_1011L, 11)
        writer.writer.writeRbspTrailingBits()
        return H264NalUnit.toBytes(nal, writer.writer.toByteArray())
    }
}

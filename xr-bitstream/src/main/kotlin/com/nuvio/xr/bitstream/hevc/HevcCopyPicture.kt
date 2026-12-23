package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitWriter

/**
 * A coded P picture whose decoded samples equal its only reference picture: one slice, every coding unit skipped
 * (cu_skip_flag = 1) with MaxNumMergeCand = 1, so the merge candidate is the zero vector into reference index 0
 * (TMVP off, all spatial neighbours zero); no residual, SAO off, deblocking disabled. The MV-HEVC rewrite uses it as
 * the long-term stand-in for the inter-layer reference picture (see [MvHevcRewriter]).
 *
 * Slice data written with CABAC (H.265 §9.3; arithmetic coder as in the informative H.264 §9.3.4 encoder, which
 * H.265 decodes identically): split_cu_flag (Table 9-11), cu_skip_flag (Table 9-12), end_of_slice_segment_flag.
 */
object HevcCopyPicture {
    /** pps_pic_parameter_set_id of the copy pictures' PPS (an input stream using it is not supported). */
    const val PPS_ID = 63

    fun pps(spsId: Int): HevcPps = HevcPps(
        nuhLayerId = 0, ppsId = PPS_ID, spsId = spsId, outputFlagPresent = true, numRefIdxL0DefaultActiveMinus1 = 0,
        numRefIdxL1DefaultActiveMinus1 = 0, deblockingFilterControlPresent = true, deblockingFilterOverrideEnabled = false,
        deblockingFilterDisabled = true,
    )

    /**
     * The slice NAL unit of a copy picture. [ctx] is the context for [PPS_ID] under the output SPS; [rps] must use
     * exactly one picture (the one to copy). [output] sets pic_output_flag. [data]: [sliceData] for the same [ctx]; it takes
     * a CABAC pass over every coding tree block (2040 in a 4K picture), so a caller writing many pictures keeps it.
     */
    fun sliceNal(
        ctx: HevcSliceContext, nal: HevcNalHeader, pocLsb: Int, rps: StRefPicSet, output: Boolean = false, data: ByteArray = sliceData(ctx),
    ): ByteArray {
        require(rps.numUsedByCurr == 1) { "copy picture needs exactly one reference picture" }
        val header = HevcSliceHeader(
            firstSliceSegmentInPic = true, ppsId = PPS_ID, sliceType = HevcSliceType.P, picOutputFlag = output,
            slicePicOrderCntLsb = pocLsb, shortTermRefPicSetSpsFlag = false, shortTermRefPicSet = rps,
            sliceTemporalMvpEnabled = false, saoLuma = false, saoChroma = false, numRefIdxActiveOverride = false,
            numRefIdxL0ActiveMinus1 = 0, fiveMinusMaxNumMergeCand = 4, sliceQpDelta = 0,
            sliceDeblockingFilterDisabled = true,
        )
        val w = BitWriter(256)
        HevcSliceHeader.write(header, nal, w) { ctx }
        w.writeBytes(data)
        return HevcNalUnit.toBytes(nal, w.toByteArray())
    }

    /** slice_segment_data() and the trailing bits of a copy picture (RBSP; byte aligned, like the end of the slice header). */
    fun sliceData(ctx: HevcSliceContext): ByteArray {
        val w = BitWriter(256)
        writeSkipData(w, ctx.sps, ctx.format.picWidthInLumaSamples, ctx.format.picHeightInLumaSamples, sliceQpY = 26 + ctx.pps.initQpMinus26)
        return w.toByteArray()
    }

    private fun writeSkipData(w: BitWriter, sps: HevcSps, width: Int, height: Int, sliceQpY: Int) {
        val enc = CabacEncoder(w)
        // initType 1: P slice, cabac_init_flag 0.
        val split = intArrayOf(107, 139, 126).map { enc.context(it, sliceQpY) }
        val skip = intArrayOf(197, 185, 201).map { enc.context(it, sliceQpY) }
        val minCbLog2 = sps.log2MinLumaCodingBlockSizeMinus3 + 3
        val ctbLog2 = sps.ctbLog2SizeY
        val gridW = (width + (1 shl minCbLog2) - 1) shr minCbLog2
        val depth = IntArray(gridW * ((height + (1 shl minCbLog2) - 1) shr minCbLog2))
        fun depthAt(x: Int, y: Int) = depth[(y shr minCbLog2) * gridW + (x shr minCbLog2)]

        fun quadtree(x0: Int, y0: Int, log2: Int, d: Int) {
            val size = 1 shl log2
            val splitCu = if (x0 + size <= width && y0 + size <= height && log2 > minCbLog2) {
                val inc = (if (x0 > 0 && depthAt(x0 - 1, y0) > d) 1 else 0) + (if (y0 > 0 && depthAt(x0, y0 - 1) > d) 1 else 0)
                enc.decision(split[inc], 0)
                false
            } else {
                log2 > minCbLog2
            }
            if (splitCu) {
                val half = size shr 1
                for ((dx, dy) in listOf(0 to 0, half to 0, 0 to half, half to half)) {
                    if (x0 + dx < width && y0 + dy < height) quadtree(x0 + dx, y0 + dy, log2 - 1, d + 1)
                }
                return
            }
            // coding_unit(): cu_skip_flag = 1; prediction_unit() codes nothing with MaxNumMergeCand = 1.
            enc.decision(skip[(if (x0 > 0) 1 else 0) + (if (y0 > 0) 1 else 0)], 1)
            for (y in y0 until minOf(y0 + size, height) step (1 shl minCbLog2)) {
                for (x in x0 until minOf(x0 + size, width) step (1 shl minCbLog2)) depth[(y shr minCbLog2) * gridW + (x shr minCbLog2)] = d
            }
        }

        val ctbSize = 1 shl ctbLog2
        val ctbsX = (width + ctbSize - 1) / ctbSize
        val ctbsY = (height + ctbSize - 1) / ctbSize
        for (cy in 0 until ctbsY) for (cx in 0 until ctbsX) {
            quadtree(cx * ctbSize, cy * ctbSize, ctbLog2, 0)
            enc.terminate(if (cx == ctbsX - 1 && cy == ctbsY - 1) 1 else 0)
        }
        // The flush wrote the rbsp_stop_one_bit; rbsp_slice_segment_trailing_bits() ends with alignment zeros.
        while (!w.byteAligned) w.writeBit(0)
    }
}

/** CABAC arithmetic encoder (binary arithmetic coding with the H.264 / H.265 state machine; 9-bit range, 10-bit low). */
internal class CabacEncoder(private val w: BitWriter) {
    class Context(var state: Int, var mps: Int)

    private var low = 0
    private var range = 510
    private var outstanding = 0
    private var firstBit = true

    /** Context initialization (9.3.2.2) from an initValue at SliceQpY. */
    fun context(initValue: Int, qp: Int): Context {
        val m = (initValue shr 4) * 5 - 45
        val n = ((initValue and 15) shl 3) - 16
        val pre = (((m * qp.coerceIn(0, 51)) shr 4) + n).coerceIn(1, 126)
        return if (pre <= 63) Context(63 - pre, 0) else Context(pre - 64, 1)
    }

    fun decision(c: Context, bin: Int) {
        val lps = RANGE_TAB_LPS[c.state][(range shr 6) and 3]
        range -= lps
        if (bin != c.mps) {
            low += range
            range = lps
            if (c.state == 0) c.mps = 1 - c.mps
            c.state = TRANS_IDX_LPS[c.state]
        } else if (c.state < 62) {
            c.state++
        }
        renormalize()
    }

    fun terminate(bin: Int) {
        range -= 2
        if (bin != 0) {
            low += range
            range = 2
            renormalize()
            putBit((low shr 9) and 1)
            w.writeBits(((low shr 7) and 3) or 1, 2)
        } else {
            renormalize()
        }
    }

    private fun renormalize() {
        while (range < 256) {
            when {
                low < 256 -> putBit(0)
                low >= 512 -> { low -= 512; putBit(1) }
                else -> { low -= 256; outstanding++ }
            }
            range = range shl 1
            low = low shl 1
        }
    }

    private fun putBit(b: Int) {
        if (firstBit) firstBit = false else w.writeBit(b)
        while (outstanding > 0) {
            w.writeBit(1 - b)
            outstanding--
        }
    }

    companion object {
        /** rangeTabLps[pStateIdx][qRangeIdx] (Table 9-52). */
        val RANGE_TAB_LPS: Array<IntArray> = arrayOf(
            intArrayOf(128, 176, 208, 240), intArrayOf(128, 167, 197, 227), intArrayOf(128, 158, 187, 216), intArrayOf(123, 150, 178, 205),
            intArrayOf(116, 142, 169, 195), intArrayOf(111, 135, 160, 185), intArrayOf(105, 128, 152, 175), intArrayOf(100, 122, 144, 166),
            intArrayOf(95, 116, 137, 158), intArrayOf(90, 110, 130, 150), intArrayOf(85, 104, 123, 142), intArrayOf(81, 99, 117, 135),
            intArrayOf(77, 94, 111, 128), intArrayOf(73, 89, 105, 122), intArrayOf(69, 85, 100, 116), intArrayOf(66, 80, 95, 110),
            intArrayOf(62, 76, 90, 104), intArrayOf(59, 72, 86, 99), intArrayOf(56, 69, 81, 94), intArrayOf(53, 65, 77, 89),
            intArrayOf(51, 62, 73, 85), intArrayOf(48, 59, 69, 80), intArrayOf(46, 56, 66, 76), intArrayOf(43, 53, 63, 72),
            intArrayOf(41, 50, 59, 69), intArrayOf(39, 48, 56, 65), intArrayOf(37, 45, 54, 62), intArrayOf(35, 43, 51, 59),
            intArrayOf(33, 41, 48, 56), intArrayOf(32, 39, 46, 53), intArrayOf(30, 37, 43, 50), intArrayOf(29, 35, 41, 48),
            intArrayOf(27, 33, 39, 45), intArrayOf(26, 31, 37, 43), intArrayOf(24, 30, 35, 41), intArrayOf(23, 28, 33, 39),
            intArrayOf(22, 27, 32, 37), intArrayOf(21, 26, 30, 35), intArrayOf(20, 24, 29, 33), intArrayOf(19, 23, 27, 31),
            intArrayOf(18, 22, 26, 30), intArrayOf(17, 21, 25, 28), intArrayOf(16, 20, 23, 27), intArrayOf(15, 19, 22, 25),
            intArrayOf(14, 18, 21, 24), intArrayOf(14, 17, 20, 23), intArrayOf(13, 16, 19, 22), intArrayOf(12, 15, 18, 21),
            intArrayOf(12, 14, 17, 20), intArrayOf(11, 14, 16, 19), intArrayOf(11, 13, 15, 18), intArrayOf(10, 12, 15, 17),
            intArrayOf(10, 12, 14, 16), intArrayOf(9, 11, 13, 15), intArrayOf(9, 11, 12, 14), intArrayOf(8, 10, 12, 14),
            intArrayOf(8, 9, 11, 13), intArrayOf(7, 9, 11, 12), intArrayOf(7, 9, 10, 12), intArrayOf(7, 8, 10, 11),
            intArrayOf(6, 8, 9, 11), intArrayOf(6, 7, 9, 10), intArrayOf(6, 7, 8, 9), intArrayOf(2, 2, 2, 2),
        )

        /** transIdxLps[pStateIdx] (Table 9-53); transIdxMps is min(pStateIdx + 1, 62). */
        val TRANS_IDX_LPS: IntArray = intArrayOf(
            0, 0, 1, 2, 2, 4, 4, 5, 6, 7, 8, 9, 9, 11, 11, 12, 13, 13, 15, 15, 16, 16, 18, 18, 19, 19, 21, 21, 22, 22, 23, 24,
            24, 25, 26, 26, 27, 27, 28, 29, 29, 30, 30, 30, 31, 32, 32, 33, 33, 33, 34, 34, 35, 35, 35, 36, 36, 36, 37, 37, 37, 38, 38, 63,
        )
    }
}

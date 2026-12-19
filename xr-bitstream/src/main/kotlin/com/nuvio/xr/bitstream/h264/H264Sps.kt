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

/** Profiles whose seq_parameter_set_data() carries chroma_format_idc, bit depths and scaling matrices (§7.3.2.1.1). */
internal fun isHighSyntaxProfile(p: Int) = p in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

/** scaling_list() (§7.3.2.1.1.1), read only to find its end. */
internal fun skipScalingList(r: BitReader, size: Int) {
    var last = 8
    var next = 8
    for (j in 0 until size) {
        if (next != 0) {
            val delta = r.readSe()
            if (delta !in -128..127) malformed("delta_scale $delta out of range")
            next = (last + delta + 256) % 256
        }
        last = if (next == 0) last else next
    }
}

/** hrd_parameters() (Annex E.1.2), read only to find its end. */
internal fun skipHrd(r: BitReader) {
    val cpbCnt = r.readUe() + 1
    if (cpbCnt > 32) malformed("cpb_cnt_minus1 ${cpbCnt - 1} out of range")
    r.readBits(8) // bit_rate_scale, cpb_size_scale
    repeat(cpbCnt) {
        r.readUeLong()
        r.readUeLong()
        r.readBit()
    }
    r.readBits(20) // four 5-bit lengths
}

/**
 * vui_parameters() (Annex E.1.1). The part before the timing info (aspect ratio, overscan, video signal type, chroma
 * location) is kept verbatim; HRD parameters are kept verbatim (the MVC rewrite drops them).
 */
data class H264Vui(
    val head: BitString = BitString(ByteArray(1), 4),
    val timingInfoPresentFlag: Boolean = false,
    val numUnitsInTick: Long = 0,
    val timeScale: Long = 0,
    val fixedFrameRateFlag: Boolean = false,
    val nalHrd: BitString? = null,
    val vclHrd: BitString? = null,
    val lowDelayHrdFlag: Boolean = false,
    val picStructPresentFlag: Boolean = false,
    val bitstreamRestrictionFlag: Boolean = false,
    val motionVectorsOverPicBoundariesFlag: Boolean = true,
    val maxBytesPerPicDenom: Int = 2,
    val maxBitsPerMbDenom: Int = 1,
    val log2MaxMvLengthHorizontal: Int = 15,
    val log2MaxMvLengthVertical: Int = 15,
    val maxNumReorderFrames: Int = 0,
    val maxDecFrameBuffering: Int = 0,
) {
    fun syntax(io: SyntaxIo): H264Vui {
        val head = io.raw(head) { r ->
            if (r.readFlag() && r.readBits(8) == 255) r.readBits(32) // aspect_ratio_info, idc, sar_width/height
            if (r.readFlag()) r.readBit() // overscan_info_present_flag, overscan_appropriate_flag
            if (r.readFlag()) { // video_signal_type_present_flag
                r.readBits(4) // video_format, video_full_range_flag
                if (r.readFlag()) r.readBits(24) // colour_description_present_flag, primaries, transfer, matrix
            }
            if (r.readFlag()) { r.readUe(); r.readUe() } // chroma_loc_info_present_flag
        }
        val timing = io.flag(timingInfoPresentFlag)
        var tick = numUnitsInTick
        var scale = timeScale
        var fixed = fixedFrameRateFlag
        if (timing) {
            tick = io.bits(32, tick)
            scale = io.bits(32, scale)
            fixed = io.flag(fixed)
        }
        val nal = if (io.flag(nalHrd != null)) io.raw(nalHrd, ::skipHrd) else null
        val vcl = if (io.flag(vclHrd != null)) io.raw(vclHrd, ::skipHrd) else null
        val lowDelay = if (nal != null || vcl != null) io.flag(lowDelayHrdFlag) else false
        val picStruct = io.flag(picStructPresentFlag)
        val restriction = io.flag(bitstreamRestrictionFlag)
        if (!restriction) return H264Vui(head, timing, tick, scale, fixed, nal, vcl, lowDelay, picStruct, false)
        return H264Vui(
            head, timing, tick, scale, fixed, nal, vcl, lowDelay, picStruct, true,
            motionVectorsOverPicBoundariesFlag = io.flag(motionVectorsOverPicBoundariesFlag),
            maxBytesPerPicDenom = io.ue(maxBytesPerPicDenom),
            maxBitsPerMbDenom = io.ue(maxBitsPerMbDenom),
            log2MaxMvLengthHorizontal = io.ue(log2MaxMvLengthHorizontal),
            log2MaxMvLengthVertical = io.ue(log2MaxMvLengthVertical),
            maxNumReorderFrames = io.ue(maxNumReorderFrames),
            maxDecFrameBuffering = io.ue(maxDecFrameBuffering),
        )
    }
}

/** seq_parameter_set_data() (H.264 §7.3.2.1.1). Field coding fields are parsed; the scaling matrices are kept verbatim. */
data class H264Sps(
    val profileIdc: Int,
    /** constraint_set0..5_flag and reserved_zero_2bits, as one byte. */
    val constraintFlags: Int,
    val levelIdc: Int,
    val spsId: Int,
    val chromaFormatIdc: Int = 1,
    val separateColourPlaneFlag: Boolean = false,
    val bitDepthLumaMinus8: Int = 0,
    val bitDepthChromaMinus8: Int = 0,
    val qpprimeYZeroTransformBypassFlag: Boolean = false,
    /** seq_scaling_matrix_present_flag = 1: the scaling list flags and lists, verbatim. */
    val seqScalingMatrix: BitString? = null,
    val log2MaxFrameNumMinus4: Int,
    val picOrderCntType: Int,
    val log2MaxPicOrderCntLsbMinus4: Int = 0,
    val deltaPicOrderAlwaysZeroFlag: Boolean = false,
    val offsetForNonRefPic: Int = 0,
    val offsetForTopToBottomField: Int = 0,
    val offsetForRefFrame: List<Int> = emptyList(),
    val maxNumRefFrames: Int,
    val gapsInFrameNumValueAllowedFlag: Boolean = false,
    val picWidthInMbsMinus1: Int,
    val picHeightInMapUnitsMinus1: Int,
    val frameMbsOnlyFlag: Boolean = true,
    val mbAdaptiveFrameFieldFlag: Boolean = false,
    val direct8x8InferenceFlag: Boolean = true,
    val frameCropping: List<Int>? = null,
    val vui: H264Vui? = null,
) {
    val maxFrameNum: Int get() = 1 shl (log2MaxFrameNumMinus4 + 4)
    val maxPicOrderCntLsb: Int get() = 1 shl (log2MaxPicOrderCntLsbMinus4 + 4)
    val chromaArrayType: Int get() = if (separateColourPlaneFlag) 0 else chromaFormatIdc
    val picWidthInMbs: Int get() = picWidthInMbsMinus1 + 1
    val frameHeightInMbs: Int get() = (2 - (if (frameMbsOnlyFlag) 1 else 0)) * (picHeightInMapUnitsMinus1 + 1)
    val frameSizeInMbs: Int get() = picWidthInMbs * frameHeightInMbs

    fun syntax(io: SyntaxIo): H264Sps {
        val profile = io.u(8, profileIdc)
        val constraints = io.u(8, constraintFlags)
        val level = io.u(8, levelIdc)
        val id = io.ue(spsId)
        if (id > 31) malformed("seq_parameter_set_id $id")
        var chroma = 1
        var sep = false
        var bdl = 0
        var bdc = 0
        var bypass = false
        var scaling: BitString? = null
        if (isHighSyntaxProfile(profile)) {
            chroma = io.ue(chromaFormatIdc)
            if (chroma > 3) malformed("chroma_format_idc $chroma")
            if (chroma == 3) sep = io.flag(separateColourPlaneFlag)
            bdl = io.ue(bitDepthLumaMinus8)
            bdc = io.ue(bitDepthChromaMinus8)
            if (bdl > 6 || bdc > 6) malformed("bit depth")
            bypass = io.flag(qpprimeYZeroTransformBypassFlag)
            if (io.flag(seqScalingMatrix != null)) {
                val n = if (chroma != 3) 8 else 12
                scaling = io.raw(seqScalingMatrix) { r ->
                    for (i in 0 until n) if (r.readFlag()) skipScalingList(r, if (i < 6) 16 else 64)
                }
            }
        }
        val log2Fn = io.ue(log2MaxFrameNumMinus4)
        if (log2Fn > 12) malformed("log2_max_frame_num_minus4 $log2Fn")
        val pocType = io.ue(picOrderCntType)
        var log2Poc = 0
        var alwaysZero = false
        var offNonRef = 0
        var offTopBottom = 0
        var offRef: List<Int> = emptyList()
        when (pocType) {
            0 -> {
                log2Poc = io.ue(log2MaxPicOrderCntLsbMinus4)
                if (log2Poc > 12) malformed("log2_max_pic_order_cnt_lsb_minus4 $log2Poc")
            }
            1 -> {
                alwaysZero = io.flag(deltaPicOrderAlwaysZeroFlag)
                offNonRef = io.se(offsetForNonRefPic)
                offTopBottom = io.se(offsetForTopToBottomField)
                val n = io.ue(offsetForRefFrame.size)
                if (n > 255) malformed("num_ref_frames_in_pic_order_cnt_cycle $n")
                offRef = io.list(offsetForRefFrame, n, 0) { _, v -> io.se(v) }
            }
            2 -> {}
            else -> malformed("pic_order_cnt_type $pocType")
        }
        val refs = io.ue(maxNumRefFrames)
        if (refs > 16) malformed("max_num_ref_frames $refs")
        val gaps = io.flag(gapsInFrameNumValueAllowedFlag)
        val w = io.ue(picWidthInMbsMinus1)
        val h = io.ue(picHeightInMapUnitsMinus1)
        val frameOnly = io.flag(frameMbsOnlyFlag)
        val mbaff = if (!frameOnly) io.flag(mbAdaptiveFrameFieldFlag) else false
        val d8 = io.flag(direct8x8InferenceFlag)
        val crop = if (io.flag(frameCropping != null)) io.list(frameCropping, 4, 0) { _, v -> io.ue(v) } else null
        val vui = if (io.flag(vui != null)) (vui ?: H264Vui()).syntax(io) else null
        return H264Sps(
            profile, constraints, level, id, chroma, sep, bdl, bdc, bypass, scaling, log2Fn, pocType, log2Poc, alwaysZero,
            offNonRef, offTopBottom, offRef, refs, gaps, w, h, frameOnly, mbaff, d8, crop, vui,
        )
    }

    /** seq_parameter_set_rbsp() (NAL type 7). */
    fun toRbsp(): ByteArray {
        val w = SyntaxWriter(BitWriter())
        syntax(w)
        w.rbspTrailingBits()
        return w.writer.toByteArray()
    }

    companion object {
        fun parse(rbsp: ByteArray): ParseResult<H264Sps> = ParseResult.catching {
            val r = SyntaxReader(BitReader(rbsp))
            val sps = placeholder.syntax(r)
            r.rbspTrailingBits()
            sps
        }

        internal val placeholder = H264Sps(
            profileIdc = 0, constraintFlags = 0, levelIdc = 0, spsId = 0, log2MaxFrameNumMinus4 = 0, picOrderCntType = 0,
            maxNumRefFrames = 0, picWidthInMbsMinus1 = 0, picHeightInMapUnitsMinus1 = 0,
        )
    }
}

/** seq_parameter_set_mvc_extension() (H.264 G.7.3.2.1.4) for profiles 118 / 128; the level part is kept verbatim. */
data class MvcSpsExtension(
    val viewIds: List<Int>,
    /** Indexed by view order index (entry 0 is empty): view ids of the inter-view references. */
    val anchorRefsL0: List<List<Int>>,
    val anchorRefsL1: List<List<Int>>,
    val nonAnchorRefsL0: List<List<Int>>,
    val nonAnchorRefsL1: List<List<Int>>,
    val levelValues: BitString,
) {
    val numViews: Int get() = viewIds.size

    fun syntax(io: SyntaxIo): MvcSpsExtension {
        val n = io.ue(viewIds.size - 1) + 1
        if (n > 1024) malformed("num_views_minus1 ${n - 1}")
        val ids = io.list(viewIds, n, 0) { _, v -> io.ue(v) }
        fun refList(value: List<Int>?): List<Int> {
            val k = io.ue(value?.size ?: 0)
            if (k > 15) malformed("num inter-view refs $k")
            return io.list(value, k, 0) { _, v -> io.ue(v) }
        }
        val a0 = ArrayList<List<Int>>(listOf(emptyList()))
        val a1 = ArrayList<List<Int>>(listOf(emptyList()))
        for (i in 1 until n) {
            a0 += refList(if (io.reading) null else anchorRefsL0[i])
            a1 += refList(if (io.reading) null else anchorRefsL1[i])
        }
        val n0 = ArrayList<List<Int>>(listOf(emptyList()))
        val n1 = ArrayList<List<Int>>(listOf(emptyList()))
        for (i in 1 until n) {
            n0 += refList(if (io.reading) null else nonAnchorRefsL0[i])
            n1 += refList(if (io.reading) null else nonAnchorRefsL1[i])
        }
        val levels = io.raw(levelValues) { r ->
            val nl = r.readUe() + 1
            repeat(nl) {
                r.readBits(8)
                val ops = r.readUe() + 1
                repeat(ops) {
                    r.readBits(3)
                    val tv = r.readUe() + 1
                    repeat(tv) { r.readUe() }
                    r.readUe()
                }
            }
        }
        return MvcSpsExtension(ids, a0, a1, n0, n1, levels)
    }
}

/** mvc_vui_parameters_extension() (H.264 G.14.1), read only to find its end. */
internal fun skipMvcVui(r: BitReader) {
    val ops = r.readUe() + 1
    repeat(ops) {
        r.readBits(3)
        val views = r.readUe() + 1
        repeat(views) { r.readUe() }
        if (r.readFlag()) { r.readBitsLong(32); r.readBitsLong(32); r.readBit() }
        val nal = r.readFlag()
        if (nal) skipHrd(r)
        val vcl = r.readFlag()
        if (vcl) skipHrd(r)
        if (nal || vcl) r.readBit()
        r.readBit()
    }
}

/** subset_seq_parameter_set_rbsp() (H.264 §7.3.2.1.3, NAL type 15) for the MVC profiles 118 and 128. */
data class H264SubsetSps(
    val sps: H264Sps,
    val mvc: MvcSpsExtension,
    /** mvc_vui_parameters_present_flag = 1: the MVC VUI, additional_extension2_flag and its data, verbatim. */
    val mvcVui: BitString?,
    /** additional_extension2_flag = 1 (without MVC VUI): the extension data, verbatim. */
    val extension2: BitString?,
) {
    fun toRbsp(): ByteArray {
        val w = SyntaxWriter(BitWriter())
        syntax(w)
        w.rbspTrailingBits()
        return w.writer.toByteArray()
    }

    fun syntax(io: SyntaxIo): H264SubsetSps {
        val s = sps.syntax(io)
        when (s.profileIdc) {
            118, 128 -> {}
            83, 86 -> unsupported("subset SPS for SVC (profile ${s.profileIdc})")
            134 -> unsupported("MFC subset SPS (profile 134, frame-compatible enhancement)")
            135, 138, 139 -> unsupported("MVCD / 3D-AVC subset SPS (profile ${s.profileIdc})")
            else -> unsupported("subset SPS with profile ${s.profileIdc}")
        }
        if (io.bits(1, 1) != 1L) malformed("bit_equal_to_one is 0")
        val ext = mvc.syntax(io)
        // mvc_vui_parameters_extension() and additional_extension2 are not used: kept verbatim up to the trailing bits
        // (not length-checked: the Blu-ray 3D trailer sample has 2 bits more there than the G.14.1 syntax gives).
        val vui = if (io.flag(mvcVui != null)) io.rawToRbspEnd(mvcVui) else null
        val e2 = if (vui == null && io.flag(extension2 != null)) io.rawToRbspEnd(extension2) else null
        return H264SubsetSps(s, ext, vui, e2)
    }

    companion object {
        fun parse(rbsp: ByteArray): ParseResult<H264SubsetSps> = ParseResult.catching {
            val r = SyntaxReader(BitReader(rbsp))
            val empty = MvcSpsExtension(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), BitString.EMPTY)
            val s = H264SubsetSps(H264Sps.placeholder, empty, null, null).syntax(r)
            r.rbspTrailingBits()
            s
        }
    }
}

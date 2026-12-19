package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitString
import com.nuvio.xr.bitstream.SyntaxIo
import com.nuvio.xr.bitstream.malformed

/**
 * profile_tier_level(profilePresentFlag, maxNumSubLayersMinus1) (H.265 §7.3.3). The general profile fields are
 * decoded; the 48 bits from general_progressive_source_flag to general_inbld_flag are kept as one value, and the
 * sub-layer part is kept verbatim.
 */
data class ProfileTierLevel(
    val profilePresent: Boolean,
    val maxNumSubLayersMinus1: Int,
    val generalProfileSpace: Int = 0,
    val generalTierFlag: Boolean = false,
    val generalProfileIdc: Int = 0,
    /** general_profile_compatibility_flag[0..31], flag j at bit (31 - j). */
    val generalProfileCompatibilityFlags: Long = 0,
    /** general_progressive_source_flag (bit 47) .. general_inbld_flag / reserved (bit 0): 48 bits. */
    val generalConstraintFlags: Long = 0,
    val generalLevelIdc: Int = 0,
    /** sub_layer_*_present_flags, reserved_zero_2bits and the sub-layer profile/level fields. */
    val subLayerBits: BitString = BitString.EMPTY,
) {
    val progressiveSource: Boolean get() = (generalConstraintFlags ushr 47) and 1L == 1L
    val interlacedSource: Boolean get() = (generalConstraintFlags ushr 46) and 1L == 1L
    fun compatibleWith(profileIdc: Int): Boolean = (generalProfileCompatibilityFlags ushr (31 - profileIdc)) and 1L == 1L

    companion object {
        fun syntax(io: SyntaxIo, v: ProfileTierLevel?, profilePresent: Boolean, maxNumSubLayersMinus1: Int): ProfileTierLevel {
            val c = v ?: ProfileTierLevel(profilePresent, maxNumSubLayersMinus1)
            var space = c.generalProfileSpace
            var tier = c.generalTierFlag
            var idc = c.generalProfileIdc
            var compat = c.generalProfileCompatibilityFlags
            var constraints = c.generalConstraintFlags
            if (profilePresent) {
                space = io.u(2, space)
                tier = io.flag(tier)
                idc = io.u(5, idc)
                compat = io.bits(32, compat)
                constraints = io.bits(48, constraints)
            }
            val level = io.u(8, c.generalLevelIdc)
            val sub = io.raw(c.subLayerBits) { r -> skipSubLayers(r, maxNumSubLayersMinus1) }
            return ProfileTierLevel(profilePresent, maxNumSubLayersMinus1, space, tier, idc, compat, constraints, level, sub)
        }

        private fun skipSubLayers(r: BitReader, maxNumSubLayersMinus1: Int) {
            val profilePresent = BooleanArray(maxNumSubLayersMinus1)
            val levelPresent = BooleanArray(maxNumSubLayersMinus1)
            for (i in 0 until maxNumSubLayersMinus1) {
                profilePresent[i] = r.readFlag()
                levelPresent[i] = r.readFlag()
            }
            if (maxNumSubLayersMinus1 > 0) for (i in maxNumSubLayersMinus1 until 8) r.skip(2)
            for (i in 0 until maxNumSubLayersMinus1) {
                if (profilePresent[i]) r.skip(88)
                if (levelPresent[i]) r.skip(8)
            }
        }
    }
}

/** Skips hrd_parameters(commonInfPresentFlag, maxNumSubLayersMinus1) (H.265 §E.2.2); callers keep the bits raw. */
internal fun skipHrdParameters(r: BitReader, commonInfPresent: Boolean, maxNumSubLayersMinus1: Int) {
    var nal = false
    var vcl = false
    var subPic = false
    if (commonInfPresent) {
        nal = r.readFlag()
        vcl = r.readFlag()
        if (nal || vcl) {
            subPic = r.readFlag()
            if (subPic) r.skip(8 + 5 + 1 + 5)
            r.skip(4 + 4)
            if (subPic) r.skip(4)
            r.skip(5 + 5 + 5)
        }
    }
    for (i in 0..maxNumSubLayersMinus1) {
        val fixedGeneral = r.readFlag()
        val fixedWithinCvs = if (!fixedGeneral) r.readFlag() else true
        var lowDelay = false
        if (fixedWithinCvs) r.readUeLong() else lowDelay = r.readFlag()
        val cpbCnt = if (!lowDelay) r.readUe() + 1 else 1
        if (cpbCnt > 32) malformed("cpb_cnt_minus1 ${cpbCnt - 1} > 31")
        repeat((if (nal) 1 else 0) + (if (vcl) 1 else 0)) {
            repeat(cpbCnt) {
                r.readUeLong(); r.readUeLong()
                if (subPic) { r.readUeLong(); r.readUeLong() }
                r.skip(1)
            }
        }
    }
}

/** Skips scaling_list_data() (H.265 §7.3.4); callers keep the bits raw. */
internal fun skipScalingListData(r: BitReader) {
    for (sizeId in 0 until 4) {
        var matrixId = 0
        while (matrixId < 6) {
            if (!r.readFlag()) {
                r.readUe() // scaling_list_pred_matrix_id_delta
            } else {
                val coefNum = minOf(64, 1 shl (4 + (sizeId shl 1)))
                if (sizeId > 1) r.readSe()
                repeat(coefNum) { r.readSe() }
            }
            matrixId += if (sizeId == 3) 3 else 1
        }
    }
}

/**
 * st_ref_pic_set(stRpsIdx) (H.265 §7.3.7, semantics §7.4.8) with the derived DeltaPocS0/S1 and UsedByCurrPicS0/S1.
 * To build a new explicit set (for a rewrite) use [explicit].
 */
data class StRefPicSet(
    val interRefPicSetPrediction: Boolean = false,
    /** Only in a slice header (stRpsIdx == num_short_term_ref_pic_sets). */
    val deltaIdxMinus1: Int = 0,
    val deltaRpsSign: Boolean = false,
    val absDeltaRpsMinus1: Int = 0,
    val usedByCurrPicFlag: List<Boolean> = emptyList(),
    val useDeltaFlag: List<Boolean> = emptyList(),
    val deltaPocS0Minus1: List<Int> = emptyList(),
    val usedByCurrPicS0Flag: List<Boolean> = emptyList(),
    val deltaPocS1Minus1: List<Int> = emptyList(),
    val usedByCurrPicS1Flag: List<Boolean> = emptyList(),
    // Derived (§7.4.8); recomputed by syntax(), so they always match the syntax fields above.
    val deltaPocS0: List<Int> = emptyList(),
    val usedByCurrPicS0: List<Boolean> = emptyList(),
    val deltaPocS1: List<Int> = emptyList(),
    val usedByCurrPicS1: List<Boolean> = emptyList(),
) {
    val numNegativePics: Int get() = deltaPocS0.size
    val numPositivePics: Int get() = deltaPocS1.size
    val numDeltaPocs: Int get() = numNegativePics + numPositivePics
    /** Pictures of this set used by the current picture (the RPS part of NumPicTotalCurr). */
    val numUsedByCurr: Int get() = usedByCurrPicS0.count { it } + usedByCurrPicS1.count { it }

    companion object {
        /** An explicitly coded set (inter_ref_pic_set_prediction_flag = 0); deltas strictly decreasing (S0, < 0) / increasing (S1, > 0). */
        fun explicit(deltaPocS0: List<Int>, usedS0: List<Boolean>, deltaPocS1: List<Int>, usedS1: List<Boolean>): StRefPicSet {
            require(deltaPocS0.size == usedS0.size && deltaPocS1.size == usedS1.size)
            val m0 = deltaPocS0.mapIndexed { i, d ->
                val prev = if (i == 0) 0 else deltaPocS0[i - 1]
                require(d < prev) { "DeltaPocS0 must decrease below 0: $deltaPocS0" }
                prev - d - 1
            }
            val m1 = deltaPocS1.mapIndexed { i, d ->
                val prev = if (i == 0) 0 else deltaPocS1[i - 1]
                require(d > prev) { "DeltaPocS1 must increase above 0: $deltaPocS1" }
                d - prev - 1
            }
            return StRefPicSet(
                deltaPocS0Minus1 = m0, usedByCurrPicS0Flag = usedS0, deltaPocS1Minus1 = m1, usedByCurrPicS1Flag = usedS1,
                deltaPocS0 = deltaPocS0, usedByCurrPicS0 = usedS0, deltaPocS1 = deltaPocS1, usedByCurrPicS1 = usedS1,
            )
        }

        /**
         * [idx] is stRpsIdx; [numInSps] is num_short_term_ref_pic_sets; [spsSets] are the sets 0..idx-1 of the SPS
         * (for a slice header: all of them).
         */
        fun syntax(io: SyntaxIo, v: StRefPicSet?, idx: Int, numInSps: Int, spsSets: List<StRefPicSet>): StRefPicSet {
            val c = v ?: StRefPicSet()
            val interPred = if (idx != 0) io.flag(c.interRefPicSetPrediction) else false
            if (interPred) {
                val deltaIdxMinus1 = if (idx == numInSps) io.ue(c.deltaIdxMinus1) else 0
                val refIdx = idx - (deltaIdxMinus1 + 1)
                if (refIdx < 0 || refIdx >= spsSets.size) malformed("st_ref_pic_set: RefRpsIdx $refIdx out of range")
                val ref = spsSets[refIdx]
                val sign = io.flag(c.deltaRpsSign)
                val absMinus1 = io.ue(c.absDeltaRpsMinus1)
                if (absMinus1 > 32767) malformed("abs_delta_rps_minus1 $absMinus1 > 2^15 - 1")
                val used = ArrayList<Boolean>()
                val useDelta = ArrayList<Boolean>()
                for (j in 0..ref.numDeltaPocs) {
                    val u = io.flag(if (io.reading) false else c.usedByCurrPicFlag[j])
                    used += u
                    useDelta += if (!u) io.flag(if (io.reading) true else c.useDeltaFlag[j]) else true
                }
                return derivePredicted(ref, sign, absMinus1, deltaIdxMinus1, used, useDelta)
            }
            val numNeg = io.ue(c.deltaPocS0Minus1.size)
            val numPos = io.ue(c.deltaPocS1Minus1.size)
            if (numNeg > 16 || numPos > 16 || numNeg + numPos > 16) malformed("st_ref_pic_set with $numNeg + $numPos pictures")
            val m0 = ArrayList<Int>(); val u0 = ArrayList<Boolean>()
            for (i in 0 until numNeg) {
                m0 += io.ue(if (io.reading) 0 else c.deltaPocS0Minus1[i])
                u0 += io.flag(if (io.reading) false else c.usedByCurrPicS0Flag[i])
            }
            val m1 = ArrayList<Int>(); val u1 = ArrayList<Boolean>()
            for (i in 0 until numPos) {
                m1 += io.ue(if (io.reading) 0 else c.deltaPocS1Minus1[i])
                u1 += io.flag(if (io.reading) false else c.usedByCurrPicS1Flag[i])
            }
            val d0 = ArrayList<Int>()
            for (i in 0 until numNeg) d0 += (if (i == 0) 0 else d0[i - 1]) - (m0[i] + 1)
            val d1 = ArrayList<Int>()
            for (i in 0 until numPos) d1 += (if (i == 0) 0 else d1[i - 1]) + (m1[i] + 1)
            return StRefPicSet(
                deltaPocS0Minus1 = m0, usedByCurrPicS0Flag = u0, deltaPocS1Minus1 = m1, usedByCurrPicS1Flag = u1,
                deltaPocS0 = d0, usedByCurrPicS0 = u0, deltaPocS1 = d1, usedByCurrPicS1 = u1,
            )
        }

        /** Equations 7-61 and 7-62. */
        private fun derivePredicted(
            ref: StRefPicSet, sign: Boolean, absMinus1: Int, deltaIdxMinus1: Int, used: List<Boolean>, useDelta: List<Boolean>,
        ): StRefPicSet {
            val deltaRps = (if (sign) -1 else 1) * (absMinus1 + 1)
            val nNeg = ref.numNegativePics
            val nPos = ref.numPositivePics
            val d0 = ArrayList<Int>(); val u0 = ArrayList<Boolean>()
            for (j in nPos - 1 downTo 0) {
                val dPoc = ref.deltaPocS1[j] + deltaRps
                if (dPoc < 0 && useDelta[nNeg + j]) { d0 += dPoc; u0 += used[nNeg + j] }
            }
            if (deltaRps < 0 && useDelta[ref.numDeltaPocs]) { d0 += deltaRps; u0 += used[ref.numDeltaPocs] }
            for (j in 0 until nNeg) {
                val dPoc = ref.deltaPocS0[j] + deltaRps
                if (dPoc < 0 && useDelta[j]) { d0 += dPoc; u0 += used[j] }
            }
            val d1 = ArrayList<Int>(); val u1 = ArrayList<Boolean>()
            for (j in nNeg - 1 downTo 0) {
                val dPoc = ref.deltaPocS0[j] + deltaRps
                if (dPoc > 0 && useDelta[j]) { d1 += dPoc; u1 += used[j] }
            }
            if (deltaRps > 0 && useDelta[ref.numDeltaPocs]) { d1 += deltaRps; u1 += used[ref.numDeltaPocs] }
            for (j in 0 until nPos) {
                val dPoc = ref.deltaPocS1[j] + deltaRps
                if (dPoc > 0 && useDelta[nNeg + j]) { d1 += dPoc; u1 += used[nNeg + j] }
            }
            if (d0.size + d1.size > 16) malformed("predicted st_ref_pic_set with ${d0.size + d1.size} pictures")
            return StRefPicSet(
                interRefPicSetPrediction = true, deltaIdxMinus1 = deltaIdxMinus1, deltaRpsSign = sign,
                absDeltaRpsMinus1 = absMinus1, usedByCurrPicFlag = used, useDeltaFlag = useDelta,
                deltaPocS0 = d0, usedByCurrPicS0 = u0, deltaPocS1 = d1, usedByCurrPicS1 = u1,
            )
        }
    }
}

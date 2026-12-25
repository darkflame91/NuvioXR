package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.malformed

/** H.264 level limits (Table A-1) used to pick the output level of the double-rate MVC rewrite. */
object H264Levels {
    data class Level(val idc: Int, val maxMbps: Long, val maxFs: Int, val maxDpbMbs: Int)

    val levels = listOf(
        Level(10, 1_485, 99, 396), Level(11, 3_000, 396, 900), Level(12, 6_000, 396, 2_376), Level(13, 11_880, 396, 2_376),
        Level(20, 11_880, 396, 2_376), Level(21, 19_800, 792, 4_752), Level(22, 20_250, 1_620, 8_100),
        Level(30, 40_500, 1_620, 8_100), Level(31, 108_000, 3_600, 18_000), Level(32, 216_000, 5_120, 20_480),
        Level(40, 245_760, 8_192, 32_768), Level(41, 245_760, 8_192, 32_768), Level(42, 522_240, 8_704, 34_816),
        Level(50, 589_824, 22_080, 110_400), Level(51, 983_040, 36_864, 184_320), Level(52, 2_073_600, 36_864, 184_320),
        Level(60, 4_177_920, 139_264, 696_320), Level(61, 8_355_840, 139_264, 696_320), Level(62, 16_711_680, 139_264, 696_320),
    )

    /** level_idc 9 (level 1b in the High profiles) is treated as level 1.1 for the limits. */
    fun byIdc(idc: Int): Level? = levels.firstOrNull { it.idc == (if (idc == 9) 11 else idc) }

    /** MaxDpbFrames = Min(MaxDpbMbs / (PicWidthInMbs * FrameHeightInMbs), 16) (A.3.1 f). */
    fun maxDpbFrames(level: Level, frameSizeInMbs: Int): Int = minOf(level.maxDpbMbs / frameSizeInMbs, 16)

    /**
     * The lowest level at or above [inputIdc] for frames of [frameSizeInMbs] macroblocks, [dpbFrames] frames in the DPB
     * and [mbps] macroblocks per second (null: twice the input level's MaxMBPS). When no level fits, the highest.
     */
    fun outputLevel(inputIdc: Int, frameSizeInMbs: Int, dpbFrames: Int, mbps: Long?): Int {
        val input = byIdc(inputIdc)
        val rate = mbps ?: (2 * (input?.maxMbps ?: 0L))
        return levels.firstOrNull {
            it.idc >= (input?.idc ?: 0) && it.maxFs >= frameSizeInMbs && it.maxMbps >= rate && maxDpbFrames(it, frameSizeInMbs) >= dpbFrames
        }?.idc ?: levels.last().idc
    }
}

/** Access unit splitting for H.264 / MVC byte streams (§7.4.1.2.3, G.7.4.1.2.3). */
object H264AccessUnits {
    private fun type(nal: ByteArray) = nal[0].toInt() and 0x1F

    /** Non-VCL NAL units that start a new access unit when they follow a VCL NAL unit (§7.4.1.2.3). */
    private fun startsAu(t: Int) = t == H264NalType.AUD || t == H264NalType.SPS || t == H264NalType.PPS || t == H264NalType.SEI ||
        t in 13..18 || t == H264NalType.BD_DEPENDENT_DELIMITER

    /**
     * Splits the NAL units of a byte stream into access units. A new access unit starts at the first VCL NAL unit of
     * a base-view picture (type 1 or 5 with first_mb_in_slice 0, or with no VCL NAL of that kind yet in the access
     * unit); the run of non-VCL NAL units in front of it (AUD, SEI, parameter sets, prefix NAL units) moves with it,
     * end of sequence / stream stay with the previous access unit. PPS / SEI / subset SPS between the base view and
     * a non-base view stay in their access unit (they precede a type 20 NAL unit, not a base-view one), unless an SPS
     * leads them: that never lies within an access unit. mkvmerge writes a key picture's parameter sets there (BL18).
     */
    fun split(nals: List<ByteArray>): List<List<ByteArray>> {
        val out = ArrayList<List<ByteArray>>()
        var cur = ArrayList<ByteArray>()
        var hasBaseVcl = false
        var pending = ArrayList<ByteArray>()
        val nextSets = ArrayList<ByteArray>()
        for (n in nals) {
            if (n.isEmpty()) continue
            val t = type(n)
            if (t == 1 || t == 5) {
                if (hasBaseVcl && H264Slice.firstMbInSlice(n) == 0) {
                    out += cur
                    cur = ArrayList()
                    hasBaseVcl = false
                }
                cur.addAll(nextSets)
                nextSets.clear()
                cur.addAll(pending)
                pending = ArrayList()
                cur += n
                hasBaseVcl = true
            } else if (H264NalType.isVcl(t)) {
                if (hasBaseVcl && pending.firstOrNull()?.let(::type) == H264NalType.SPS) {
                    val sets = pending.takeWhile { type(it).let { p -> p == H264NalType.SPS || p == H264NalType.PPS || p == H264NalType.SUBSET_SPS } }
                    nextSets += sets
                    pending.subList(0, sets.size).clear()
                }
                cur.addAll(pending)
                pending = ArrayList()
                cur += n
            } else if (startsAu(t) && hasBaseVcl) {
                pending += n
            } else {
                // Before the first base VCL NAL unit of the access unit, or EOS / EOB / filler: stays where it is.
                cur.addAll(pending)
                pending = ArrayList()
                cur += n
            }
        }
        cur.addAll(pending)
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /**
     * Splits a separate non-base view stream (Blu-ray / AVCHD: PID 0x1012, starting each access unit with a NAL unit of
     * type 24 or an AUD) into access units: a new one starts at a type 24 / AUD, or at a type 20 slice with
     * first_mb_in_slice 0 after a type 20 slice.
     */
    fun splitDependent(nals: List<ByteArray>): List<List<ByteArray>> {
        val out = ArrayList<List<ByteArray>>()
        var cur = ArrayList<ByteArray>()
        var hasVcl = false
        var pending = ArrayList<ByteArray>()
        for (n in nals) {
            if (n.isEmpty()) continue
            val t = type(n)
            if (t == H264NalType.BD_DEPENDENT_DELIMITER || t == H264NalType.AUD) {
                if (cur.isNotEmpty() || pending.isNotEmpty()) { cur.addAll(pending); out += cur }
                cur = arrayListOf(n)
                pending = ArrayList()
                hasVcl = false
            } else if (H264NalType.isVcl(t)) {
                if (hasVcl && H264Slice.firstMbInSlice(n) == 0) {
                    out += cur
                    cur = ArrayList()
                }
                cur.addAll(pending)
                pending = ArrayList()
                cur += n
                hasVcl = true
            } else if (hasVcl && startsAu(t)) {
                pending += n
            } else {
                cur.addAll(pending)
                pending = ArrayList()
                cur += n
            }
        }
        cur.addAll(pending)
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /** Joins a base-view access unit list and a non-base one (same count, decoding order) into MVC access units. */
    fun merge(base: List<List<ByteArray>>, dependent: List<List<ByteArray>>): List<List<ByteArray>> {
        if (base.size != dependent.size) malformed("${base.size} base-view access units but ${dependent.size} non-base ones")
        return base.indices.map { i ->
            base[i] + dependent[i].filter { val t = type(it); t != H264NalType.BD_DEPENDENT_DELIMITER && t != H264NalType.AUD }
        }
    }
}

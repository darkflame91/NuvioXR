package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.BitReader
import com.nuvio.xr.bitstream.BitWriter
import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.malformed

/** One NAL unit array of an hvcC / lhvC record. */
data class NalArray(val arrayCompleteness: Boolean, val reserved: Int, val nalUnitType: Int, val nalUnits: List<ByteArray>) {
    override fun equals(other: Any?): Boolean = other is NalArray && other.arrayCompleteness == arrayCompleteness &&
        other.reserved == reserved && other.nalUnitType == nalUnitType && other.nalUnits.size == nalUnits.size &&
        other.nalUnits.indices.all { other.nalUnits[it].contentEquals(nalUnits[it]) }

    override fun hashCode(): Int = nalUnitType * 31 + nalUnits.sumOf { it.contentHashCode() }
}

/**
 * HEVCDecoderConfigurationRecord (hvcC, ISO/IEC 14496-15 §8.3.3.1) and LHEVCDecoderConfigurationRecord (lhvC,
 * §9.6.3; the MV-HEVC layer-1 parameter sets of an MP4 / MOV track). [isLayered] selects the lhvC layout, which has
 * no profile, chroma, bit depth or frame rate fields. Reserved bits are kept so [toBytes] round-trips.
 */
data class HevcConfigRecord(
    val isLayered: Boolean,
    val configurationVersion: Int,
    val generalProfileSpace: Int = 0,
    val generalTierFlag: Boolean = false,
    val generalProfileIdc: Int = 0,
    val generalProfileCompatibilityFlags: Long = 0,
    val generalConstraintIndicatorFlags: Long = 0,
    val generalLevelIdc: Int = 0,
    val reserved1: Int = 0xF,
    val minSpatialSegmentationIdc: Int = 0,
    val reserved2: Int = 0x3F,
    val parallelismType: Int = 0,
    val reserved3: Int = 0x3F,
    val chromaFormatIdc: Int = 0,
    val reserved4: Int = 0x1F,
    val bitDepthLumaMinus8: Int = 0,
    val reserved5: Int = 0x1F,
    val bitDepthChromaMinus8: Int = 0,
    val avgFrameRate: Int = 0,
    val constantFrameRate: Int = 0,
    /** lhvC only: the 2 reserved bits before numTemporalLayers. */
    val reserved6: Int = 0x3,
    val numTemporalLayers: Int = 0,
    val temporalIdNested: Boolean = false,
    val lengthSizeMinusOne: Int = 3,
    val arrays: List<NalArray> = emptyList(),
) {
    val nalLengthSize: Int get() = lengthSizeMinusOne + 1

    /** All NAL units of all arrays in record order (VPS, SPS, PPS, SEI as stored). */
    val nalUnits: List<ByteArray> get() = arrays.flatMap { it.nalUnits }

    fun toBytes(): ByteArray {
        val w = BitWriter()
        w.writeBits(configurationVersion, 8)
        if (!isLayered) {
            w.writeBits(generalProfileSpace, 2); w.writeFlag(generalTierFlag); w.writeBits(generalProfileIdc, 5)
            w.writeBits(generalProfileCompatibilityFlags, 32)
            w.writeBits(generalConstraintIndicatorFlags, 48)
            w.writeBits(generalLevelIdc, 8)
        }
        w.writeBits(reserved1, 4); w.writeBits(minSpatialSegmentationIdc, 12)
        w.writeBits(reserved2, 6); w.writeBits(parallelismType, 2)
        if (!isLayered) {
            w.writeBits(reserved3, 6); w.writeBits(chromaFormatIdc, 2)
            w.writeBits(reserved4, 5); w.writeBits(bitDepthLumaMinus8, 3)
            w.writeBits(reserved5, 5); w.writeBits(bitDepthChromaMinus8, 3)
            w.writeBits(avgFrameRate, 16)
            w.writeBits(constantFrameRate, 2)
        } else {
            w.writeBits(reserved6, 2)
        }
        w.writeBits(numTemporalLayers, 3); w.writeFlag(temporalIdNested); w.writeBits(lengthSizeMinusOne, 2)
        w.writeBits(arrays.size, 8)
        for (a in arrays) {
            w.writeFlag(a.arrayCompleteness); w.writeBits(a.reserved, 1); w.writeBits(a.nalUnitType, 6)
            w.writeBits(a.nalUnits.size, 16)
            for (n in a.nalUnits) { w.writeBits(n.size, 16); w.writeBytes(n) }
        }
        return w.toByteArray()
    }

    companion object {
        /** Parses the box payload (without the 8-byte box header) of an hvcC ([isLayered] = false) or lhvC box. */
        fun parse(payload: ByteArray, isLayered: Boolean): ParseResult<HevcConfigRecord> = ParseResult.catching {
            val r = BitReader(payload)
            val version = r.readBits(8)
            if (version != 1) malformed("configurationVersion $version")
            var space = 0; var tier = false; var idc = 0; var compat = 0L; var constraint = 0L; var level = 0
            if (!isLayered) {
                space = r.readBits(2); tier = r.readFlag(); idc = r.readBits(5)
                compat = r.readBitsLong(32); constraint = r.readBitsLong(48); level = r.readBits(8)
            }
            val res1 = r.readBits(4); val minSeg = r.readBits(12)
            val res2 = r.readBits(6); val par = r.readBits(2)
            var res3 = 0x3F; var chroma = 0; var res4 = 0x1F; var bdl = 0; var res5 = 0x1F; var bdc = 0
            var fps = 0; var cfr = 0; var res6 = 0x3
            if (!isLayered) {
                res3 = r.readBits(6); chroma = r.readBits(2)
                res4 = r.readBits(5); bdl = r.readBits(3)
                res5 = r.readBits(5); bdc = r.readBits(3)
                fps = r.readBits(16); cfr = r.readBits(2)
            } else {
                res6 = r.readBits(2)
            }
            val ntl = r.readBits(3); val nested = r.readFlag(); val lsm1 = r.readBits(2)
            if (lsm1 == 2) malformed("lengthSizeMinusOne 2")
            val numArrays = r.readBits(8)
            val arrays = List(numArrays) {
                val complete = r.readFlag(); val res = r.readBits(1); val type = r.readBits(6)
                val num = r.readBits(16)
                NalArray(complete, res, type, List(num) {
                    val len = r.readBits(16)
                    if (len * 8 > r.bitsLeft) malformed("NAL unit of $len bytes past the end of the record")
                    val start = r.position / 8
                    r.skip(len * 8)
                    payload.copyOfRange(start, start + len)
                })
            }
            HevcConfigRecord(isLayered, version, space, tier, idc, compat, constraint, level, res1, minSeg, res2, par, res3, chroma,
                res4, bdl, res5, bdc, fps, cfr, res6, ntl, nested, lsm1, arrays)
        }
    }
}

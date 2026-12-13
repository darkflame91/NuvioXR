package com.nuvio.xr.runtime.color

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class XrVideoColorTest {

    @Test
    fun dataSpaceMapping() {
        // android.hardware.DataSpace fields: standard << 16 (BT709 1, BT2020 6), transfer << 22 (SMPTE_170M 3,
        // ST2084 7, HLG 8), range << 27 (FULL 1, LIMITED 2). DATASPACE_BT2020_PQ = 0x09c60000 (full range).
        fun ds(standard: Int, transfer: Int, range: Int) = (standard shl 16) or (transfer shl 22) or (range shl 27)
        assertEquals(0x09c60000, ds(6, 7, 1))
        val pq = XrVideoColor.fromDataSpace(ds(6, 7, 2))!!
        assertEquals(XrVideoColor.Transfer.PQ, pq.transfer)
        assertEquals(XrVideoColor.Primaries.BT2020, pq.primaries)
        assertEquals(XrVideoColor.Range.LIMITED, pq.range)
        assertEquals(10, pq.bitDepth)
        assertEquals(XrVideoColor.Source.DATASPACE, pq.source)
        assertEquals(XrVideoColor.Range.FULL, XrVideoColor.fromDataSpace(0x09c60000)!!.range)
        assertEquals(XrVideoColor.Transfer.HLG, XrVideoColor.fromDataSpace(ds(6, 8, 2))!!.transfer)
        val bt709 = XrVideoColor.fromDataSpace(ds(1, 3, 2))!!
        assertEquals(XrVideoColor.Transfer.SDR, bt709.transfer)
        assertEquals(XrVideoColor.Primaries.BT709, bt709.primaries)
        assertNull(XrVideoColor.fromDataSpace(0))
    }

    @Test
    fun hdrStaticInfoParsing() {
        // Media3 layout: type 0, 8 x uint16 chromaticities, max mastering 1000, min 50 (0.005), MaxCLL 800, MaxFALL 300.
        val blob = ByteArray(25)
        fun put(offset: Int, value: Int) {
            blob[offset] = (value and 0xff).toByte()
            blob[offset + 1] = (value shr 8).toByte()
        }
        put(17, 1000); put(19, 50); put(21, 800); put(23, 300)
        val color = XrVideoColor(XrVideoColor.Transfer.PQ).withHdrStaticInfo(blob)
        assertEquals(1000, color.masteringMaxNits)
        assertEquals(800, color.maxCllNits)
        assertEquals(300, color.maxFallNits)
        assertEquals(800.0, ColorMath.sourcePeakNits(color))
        assertEquals(color, color.withHdrStaticInfo(ByteArray(3)))
    }

    @Test
    fun parsers() {
        assertEquals(XrToneMapping.Operator.OFF, XrToneMapping.parseOperator("off"))
        assertEquals(XrToneMapping.Operator.BT2390, XrToneMapping.parseOperator("BT2390"))
        assertEquals(XrToneMapping.Operator.HABLE, XrToneMapping.parseOperator("hable"))
        assertNull(XrToneMapping.parseOperator("aces"))
        assertEquals(XrToneMapping.Gamut.HARD, XrToneMapping.parseGamut("hard"))
        assertEquals(XrToneMapping.YuvSampling.YUV_TARGET, XrToneMapping.parseYuv("ext"))
        assertEquals(XrColorSpace.REC709, XrColorSpace.parse("rec709"))
        assertEquals(XrColorSpace.REC709, XrColorSpace.fromNative(2))
        assertNull(XrColorSpace.parse("bogus"))
    }
}

package com.nuvio.tv.xr.video

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import com.nuvio.xr.runtime.color.XrVideoColor
import kotlin.test.Test
import kotlin.test.assertEquals

class Media3VideoColorTest {

    @Test
    fun hdr10WithStaticInfo() {
        val blob = ByteArray(25).also {
            it[21] = (1000 and 0xff).toByte(); it[22] = (1000 shr 8).toByte()  // MaxCLL 1000
        }
        val info = ColorInfo.Builder()
            .setColorSpace(C.COLOR_SPACE_BT2020)
            .setColorRange(C.COLOR_RANGE_LIMITED)
            .setColorTransfer(C.COLOR_TRANSFER_ST2084)
            .setHdrStaticInfo(blob)
            .setLumaBitdepth(10)
            .setChromaBitdepth(10)
            .build()
        val color = Media3VideoColor.from(info)
        assertEquals(XrVideoColor.Transfer.PQ, color.transfer)
        assertEquals(XrVideoColor.Primaries.BT2020, color.primaries)
        assertEquals(XrVideoColor.Range.LIMITED, color.range)
        assertEquals(10, color.bitDepth)
        assertEquals(1000, color.maxCllNits)
        assertEquals(XrVideoColor.Source.PLAYER, color.source)
    }

    @Test
    fun hlgAndSdrDefaults() {
        val hlg = Media3VideoColor.from(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_HLG).build())
        assertEquals(XrVideoColor.Transfer.HLG, hlg.transfer)
        assertEquals(XrVideoColor.Primaries.BT2020, hlg.primaries, "HDR without primaries: BT.2020")
        assertEquals(10, hlg.bitDepth)
        val sdr = Media3VideoColor.from(ColorInfo.SDR_BT709_LIMITED)
        assertEquals(XrVideoColor.SDR_DEFAULT.copy(source = XrVideoColor.Source.PLAYER), sdr)
        val full = Media3VideoColor.from(ColorInfo.Builder().setColorRange(C.COLOR_RANGE_FULL).build())
        assertEquals(XrVideoColor.Range.FULL, full.range)
    }
}

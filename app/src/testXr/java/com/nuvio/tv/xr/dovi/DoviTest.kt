package com.nuvio.tv.xr.dovi

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import com.nuvio.tv.xr.player.XrMediaHooks
import com.nuvio.xr.bitstream.dovi.DoviRpu
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** HF10: Dolby Vision labels, the RPU search and the tone numbers; the shader itself is checked on the headset. */
class DoviTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private val sc = b(0, 0, 0, 1)

    @Test fun rpuIsFoundAtTheEndOfAnAccessUnit() {
        val slice = sc + b(0x02, 0x01) + ByteArray(5000) { 0x55 }
        val rpu = b(0x7C, 0x01, 0x19, 8, 9, 0x80)
        assertContentEquals(rpu, DoviRpuFinder.find(slice + sc + rpu))
        assertContentEquals(rpu, DoviRpuFinder.find(slice + sc + rpu + sc + b(0x48, 0x01)), "an EOS may follow")
        assertContentEquals(rpu, DoviRpuFinder.find(slice + b(0, 0, 1) + rpu + b(0, 0)), "trailing zeros")
        assertNull(DoviRpuFinder.find(slice))
        assertNull(DoviRpuFinder.find(b(0, 0)))
    }

    @Test fun profile5BecomesPlainHevcAndKeepsItsParameterSets() {
        val csd = sc + b(0x40, 1, 2, 3, 4)
        val config = b(1, 0, 5 shl 1, (6 shl 3) or 5, 0) + ByteArray(19)
        val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvh1.05.06")
            .setInitializationData(listOf(csd, config)).build()
        val out = DoviFormats.normalise(format)
        assertEquals(MimeTypes.VIDEO_H265, out.sampleMimeType)
        assertEquals("hvc1.2.4.L153.B0", out.codecs)
        assertContentEquals(csd, out.initializationData.single())
        val track = DoviFormats.inspect(format)
        assertEquals(listOf(5, 6, 0), listOf(track.profile, track.level, track.compatibility))
        val twoLayers = format.buildUpon().setInitializationData(listOf(csd + sc + b(0x42, 0x09, 5))).build()
        assertEquals(MimeTypes.VIDEO_MV_HEVC, DoviFormats.normalise(twoLayers).sampleMimeType)
    }

    @Test fun otherTracksAreLeftAlone() {
        for (f in listOf(
            Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setCodecs("avc1.640028").build(),
            Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dav1.10.06").build(),
            Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build(),
        )) assertSame(f, DoviFormats.normalise(f))
    }

    @Test fun onlyIptProfilesKeepTheirRpu() {
        for (c in listOf("dvhe.05.06", "dvh1.05.09", "DVH1.20.06")) assertTrue(XrMediaHooks.keepsDvRpu(c), c)
        for (c in listOf("dvhe.07.06", "dvh1.08.06", "hvc1.2.4.L153.B0", null)) assertFalse(XrMediaHooks.keepsDvRpu(c), "$c")
    }

    private fun dm(maxPq: Int, l1Max: Int = -1) = DoviRpu.Dm(
        doubleArrayOf(8192.0, 799.0, 1681.0, 8192.0, -933.0, 1091.0, 8192.0, 267.0, -5545.0).map { it / 8192 }.toDoubleArray(),
        doubleArrayOf(0.0, 0.5, 0.5),
        doubleArrayOf(17081.0, -349.0, -349.0, -349.0, 17081.0, -349.0, -349.0, -349.0, 17081.0).map { it / 16384 }.toDoubleArray(),
        IntArray(9), LongArray(3), IntArray(9), 2, 7, maxPq, 0, 0, 0, l1Max, 0, 0, 0, 0,
    )

    @Test fun whiteLevelFollowsTheGrade() {
        val film3d = DoviShader.tone(dm(2081))
        assertEquals(100.0, film3d.whiteNits, 0.5)
        assertFalse(film3d.compress)
        val hdr = DoviShader.tone(dm(3079, l1Max = 3000))
        assertEquals(203.0, hdr.whiteNits, 0.0)
        assertTrue(hdr.compress)
        assertFalse(DoviShader.tone(dm(3079, l1Max = 1500)).compress, "a dark scene needs no compression")
    }

    /** The shader's matrix chain in doubles: an IPT grey (no P, T) stays grey, and 100 nits of a 100 nit grade is white. */
    @Test fun iptGreyBecomesGrey() {
        val d = dm(2081)
        fun mul(m: DoubleArray, v: DoubleArray) = DoubleArray(3) { m[it * 3] * v[0] + m[it * 3 + 1] * v[1] + m[it * 3 + 2] * v[2] }
        for (nits in listOf(1.0, 18.0, 100.0)) {
            val i = DoviShader.pqOetf(nits / 10000)
            val lms = mul(d.rgbToLms, mul(d.yccToRgb, doubleArrayOf(i, 0.0, 0.0)).map(DoviShader::pqEotf).toDoubleArray())
            val rgb = mul(DoviShader.mul(DoviShader.BT2020_TO_709, DoviShader.LMS_TO_2020), lms)
            for (c in rgb) assertTrue(abs((c * 10000 / DoviShader.tone(d).whiteNits).pow(1 / 2.4) - (nits / 100).pow(1 / 2.4)) < 0.01, "$nits: ${rgb.toList()}")
        }
    }
}

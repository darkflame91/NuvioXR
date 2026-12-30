package com.nuvio.tv.xr.av1

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.xr.video.Media3VideoColor
import com.nuvio.xr.runtime.av1.Av1Native
import com.nuvio.xr.runtime.color.ColorMath
import com.nuvio.xr.runtime.color.XrToneMapping
import com.nuvio.xr.runtime.color.XrVideoColor
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class Av1StreamTest {
    private val unspecified = Av1Stream.Codes(2, 2, 2, fullRange = false)

    @Test
    fun `HDR10 from the stream alone`() {
        val c = Av1Stream.colour(null, Av1Stream.Codes(9, 16, 9, false), bits = 10, height = 2160)
        assertEquals(C.COLOR_TRANSFER_ST2084, c.color.colorTransfer)
        assertEquals(C.COLOR_SPACE_BT2020, c.color.colorSpace)
        assertEquals(10, c.color.lumaBitdepth)
        assertEquals(9, c.matrix)
        assertEquals(163971072, c.dataSpace) // DataSpace.DATASPACE_BT2020_PQ
        assertEquals(Av1Native.TONE_KEEP, c.tone)
        val window = Av1Stream.colour(null, Av1Stream.Codes(9, 16, 9, false), bits = 10, height = 2160, convertHdr = true)
        assertEquals(142999552, window.dataSpace) // BT.2020, sRGB, full
        assertEquals(Av1Native.TONE_PQ, window.tone)
        val color = Media3VideoColor.from(c.color)
        assertEquals(XrVideoColor.Transfer.PQ, color.transfer)
        assertEquals(XrVideoColor.Primaries.BT2020, color.primaries)
    }

    @Test
    fun `the container's words win, its HDR metadata stays`() {
        val hdr = ByteArray(25) { it.toByte() }
        val stated = ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_HLG).setHdrStaticInfo(hdr).build()
        val c = Av1Stream.colour(stated, unspecified, bits = 10, height = 1080)
        assertEquals(C.COLOR_TRANSFER_HLG, c.color.colorTransfer)
        assertEquals(C.COLOR_SPACE_BT2020, c.color.colorSpace)
        assertContentEquals(hdr, c.color.hdrStaticInfo)
        assertEquals(9, c.matrix)
    }

    @Test
    fun `SDR without any description goes by its height`() {
        assertEquals(1, Av1Stream.colour(null, unspecified, 8, 1080).matrix)
        assertEquals(6, Av1Stream.colour(null, unspecified, 8, 480).matrix)
        assertEquals(1, Av1Stream.colour(null, Av1Stream.Codes(1, 1, 1, false), 8, 480).matrix)
        assertEquals(C.COLOR_RANGE_FULL, Av1Stream.colour(null, unspecified.copy(fullRange = true), 8, 1080).color.colorRange)
    }

    @Test
    fun `sequence header without the fields of av1C`() {
        val obu = byteArrayOf(0x0A, 0x0B, 0, 0, 0)
        assertContentEquals(obu, Av1Stream.sequenceHeader(listOf(byteArrayOf(0x81.toByte(), 8, 12, 0) + obu)))
        assertContentEquals(obu, Av1Stream.sequenceHeader(listOf(obu)))
        assertNull(Av1Stream.sequenceHeader(listOf(byteArrayOf(0x81.toByte(), 8, 12, 0))))
        assertNull(Av1Stream.sequenceHeader(emptyList()))
    }

    @Test
    fun `frames in advance by their size`() {
        assertEquals(12, Av1Stream.framesAhead(1920, 1080, 10))
        assertEquals(8, Av1Stream.framesAhead(3840, 2160, 10))
        assertEquals(4, Av1Stream.framesAhead(7680, 4320, 10))
        assertEquals(12, Av1Stream.framesAhead(0, 0, 8))
    }

    @Test
    fun `any decoder of the platform goes first`() {
        val av1 = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_AV1).build()
        assertTrue(Av1Renderer.takes(C.FORMAT_UNSUPPORTED_SUBTYPE, av1))
        for (support in listOf(C.FORMAT_HANDLED, C.FORMAT_EXCEEDS_CAPABILITIES)) assertFalse(Av1Renderer.takes(support, av1))
        assertFalse(Av1Renderer.takes(C.FORMAT_UNSUPPORTED_SUBTYPE, av1.buildUpon().setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build()))
        val dolby = av1.buildUpon().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dav1.10.06").build()
        assertFalse(Av1Renderer.takes(C.FORMAT_UNSUPPORTED_SUBTYPE, dolby))
    }

    @Test
    fun `the theater never samples our frames as YUV`() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_AV1)
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build()).build()
        fun yuv(rgb: Boolean) = ColorMath.uniforms(Media3VideoColor.ofFrame(format, converted = false, rgbBuffers = rgb)!!, XrToneMapping.DEFAULT)[3]
        assertEquals(1f, yuv(false))
        assertEquals(0f, yuv(true))
    }
}

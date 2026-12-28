package com.nuvio.tv.xr.video

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.TrackOutput
import com.nuvio.tv.core.player.DolbyVisionConversionStats
import com.nuvio.tv.xr.dovi.DoviFormats
import com.nuvio.tv.xr.mvstereo.MvStereoTrackOutput
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** D126: colours the container left out. The SPSs are those of x265 clips (4K, 10-bit), the 3D ones of a VideoToolbox clip. */
class TrackColourTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun nal(s: String) = hex("00000001$s")
    private fun x265(colours: String) = nal("420101022000000300900000030000030096a001e020021c4d96565924caf016a${colours}80000003008000000c04")

    private val pq = x265("1220120")
    private val hlg = x265("1224120")
    private val sdr = x265("0202020")
    private val unspecified = x265("0404040")

    private val base3d = nal("40010c11ffff022000000300b0000003000003009915c15b99200028245970602000000bd800000300000998d0f000870a44c52bf70858101010008080") +
        nal("420101022000000300b00000030000030099a001e020021c4d8815ee45954dc080808020") + nal("4401c02cbc14c9")
    private val second3d = nal("42090e822e458aa00501") + nal("44094802cbc14da805")

    private fun dvConfig(profile: Int, compatibility: Int) =
        byteArrayOf(1, 0, (profile shl 1).toByte(), 0x35, (compatibility shl 4).toByte()) + ByteArray(19)

    private fun track(vararg csd: ByteArray, colour: ColorInfo? = null, mime: String = MimeTypes.VIDEO_H265) =
        Format.Builder().setSampleMimeType(mime).setInitializationData(csd.toList()).setColorInfo(colour).build()

    private fun colour(transfer: Int = Format.NO_VALUE, space: Int = Format.NO_VALUE, range: Int = Format.NO_VALUE, static: ByteArray? = null) =
        ColorInfo.Builder().setColorTransfer(transfer).setColorSpace(space).setColorRange(range).setHdrStaticInfo(static).build()

    private fun assertColour(transfer: Int, space: Int, range: Int, format: Format) {
        val info = assertNotNull(format.colorInfo)
        assertEquals(listOf(transfer, space, range), listOf(info.colorTransfer, info.colorSpace, info.colorRange))
    }

    @AfterTest fun forgetCompatibility() {
        DolbyVisionConversionStats.reset()
    }

    @Test fun untaggedTrackTakesTheSpsColours() {
        for ((sps, transfer, space) in listOf(
            Triple(pq, C.COLOR_TRANSFER_ST2084, C.COLOR_SPACE_BT2020),
            Triple(hlg, C.COLOR_TRANSFER_HLG, C.COLOR_SPACE_BT2020),
            Triple(sdr, C.COLOR_TRANSFER_SDR, C.COLOR_SPACE_BT709),
        )) {
            val out = DoviFormats.normalise(track(sps))
            assertColour(transfer, space, C.COLOR_RANGE_LIMITED, out)
            assertEquals(10, out.colorInfo?.lumaBitdepth)
            assertEquals(out, DoviFormats.normalise(track(sps)), "same track, same format: no new decoder")
            assertSame(out, DoviFormats.normalise(out))
        }
    }

    @Test fun halfTaggedTrackKeepsItsBrightnessData() {
        val static = ByteArray(25) { it.toByte() }
        val out = DoviFormats.normalise(track(pq, colour = colour(static = static)))
        assertColour(C.COLOR_TRANSFER_ST2084, C.COLOR_SPACE_BT2020, C.COLOR_RANGE_LIMITED, out)
        assertContentEquals(static, out.colorInfo?.hdrStaticInfo)
    }

    @Test fun statedValuesStay() {
        val full = colour(C.COLOR_TRANSFER_HLG, C.COLOR_SPACE_BT709, C.COLOR_RANGE_FULL)
        val stated = track(pq, dvConfig(8, 1), colour = full)
        assertSame(stated, DoviFormats.normalise(stated))
        assertColour(C.COLOR_TRANSFER_SDR, C.COLOR_SPACE_BT2020, C.COLOR_RANGE_LIMITED,
            DoviFormats.normalise(track(pq, colour = colour(C.COLOR_TRANSFER_SDR))))
        val sdrOnly = track(unspecified, dvConfig(8, 1), colour = colour(C.COLOR_TRANSFER_SDR))
        assertColour(C.COLOR_TRANSFER_SDR, Format.NO_VALUE, C.COLOR_RANGE_LIMITED, DoviFormats.normalise(sdrOnly))
    }

    @Test fun compatibilityIdIsTheLastResort() {
        for (id in listOf(1, 6)) assertColour(C.COLOR_TRANSFER_ST2084, C.COLOR_SPACE_BT2020, C.COLOR_RANGE_LIMITED,
            DoviFormats.normalise(track(unspecified, dvConfig(8, id))))
        assertColour(C.COLOR_TRANSFER_HLG, C.COLOR_SPACE_BT2020, C.COLOR_RANGE_LIMITED, DoviFormats.normalise(track(unspecified, dvConfig(8, 4))))
        assertColour(C.COLOR_TRANSFER_HLG, C.COLOR_SPACE_BT2020, C.COLOR_RANGE_LIMITED, DoviFormats.normalise(track(hlg, dvConfig(8, 1))))
        for (id in listOf(0, 2)) assertNull(DoviFormats.normalise(track(unspecified, dvConfig(8, id))).colorInfo, "$id")
    }

    /** The MKV extractor notes the ID beside the format; it must not reach tracks of other containers. */
    @Test fun matroskaCompatibilityId() {
        DolbyVisionConversionStats.reset()
        DolbyVisionConversionStats.recordBlSignalCompatibilityId(1)
        val mkv = track(unspecified).buildUpon().setContainerMimeType(MimeTypes.VIDEO_MATROSKA).build()
        assertColour(C.COLOR_TRANSFER_ST2084, C.COLOR_SPACE_BT2020, C.COLOR_RANGE_LIMITED, DoviFormats.normalise(mkv))
        val mp4 = track(unspecified)
        assertSame(mp4, DoviFormats.normalise(mp4))
        DolbyVisionConversionStats.reset()
        assertSame(mkv, DoviFormats.normalise(mkv))
    }

    @Test fun nothingKnownChangesNothing() {
        val halfSps = pq.copyOf(20)
        val secondLayerOnly = pq.copyOf().also { it[5] = 0x09 }  // nuh_layer_id 1
        for (f in listOf(
            track(unspecified), track(unspecified, colour = colour(range = C.COLOR_RANGE_LIMITED)), track(halfSps), track(secondLayerOnly), track(),
            track(pq, mime = MimeTypes.VIDEO_H264), track(pq, mime = MimeTypes.VIDEO_AV1),
        )) assertSame(f, DoviFormats.normalise(f))
    }

    @Test fun profile8In3dIsRewritten() {
        val sink = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TrackOutput::class.java)) { _, _, _ -> null } as TrackOutput
        fun rewrites(format: Format) = MvStereoTrackOutput(sink, 1).also { it.format(format) }.rewriting
        val out = DoviFormats.normalise(track(base3d + second3d, dvConfig(8, 1)))
        assertEquals(MimeTypes.VIDEO_MV_HEVC, out.sampleMimeType)
        assertContentEquals(base3d + second3d, out.initializationData.single())
        assertColour(C.COLOR_TRANSFER_ST2084, C.COLOR_SPACE_BT2020, C.COLOR_RANGE_FULL, out)
        assertTrue(rewrites(track(base3d + second3d, dvConfig(8, 1))))
        for (flat in listOf(track(base3d, dvConfig(8, 1)), track(base3d + second3d), track(base3d + second3d, dvConfig(7, 6)))) {
            assertEquals(MimeTypes.VIDEO_H265, DoviFormats.normalise(flat).sampleMimeType)
            assertFalse(rewrites(flat))
        }
    }
}

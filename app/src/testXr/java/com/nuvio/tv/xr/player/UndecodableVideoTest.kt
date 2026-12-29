package com.nuvio.tv.xr.player

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import com.nuvio.tv.ui.screens.player.Vc1VideoFormatHeuristics
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class UndecodableVideoTest {
    private fun video(type: String, codecs: String? = null, edit: Format.Builder.() -> Unit = {}) =
        Format.Builder().setSampleMimeType(type).setCodecs(codecs).apply(edit).build()

    private fun claim(format: Format) = UndecodableVideoRenderer.claim(C.FORMAT_UNSUPPORTED_SUBTYPE, format)

    @Test
    fun `takes what nothing decodes and leaves the rest`() {
        for (type in listOf(MimeTypes.VIDEO_VC1, MimeTypes.VIDEO_DOLBY_VISION, "video/x-unknown")) {
            assertEquals(C.FORMAT_EXCEEDS_CAPABILITIES, claim(video(type)))
        }
        for (support in listOf(C.FORMAT_HANDLED, C.FORMAT_EXCEEDS_CAPABILITIES, C.FORMAT_UNSUPPORTED_DRM, C.FORMAT_UNSUPPORTED_TYPE)) {
            assertEquals(C.FORMAT_UNSUPPORTED_TYPE, UndecodableVideoRenderer.claim(support, video(MimeTypes.VIDEO_AV1, "av01.0.08M.10")))
        }
    }

    @Test
    fun `AV1 is left to the software decoder unless it has more than 8 bits`() {
        val av1 = MimeTypes.VIDEO_AV1
        fun config(flags: Int) = listOf(byteArrayOf(0x81.toByte(), 8, flags.toByte(), 0))
        val high = listOf(
            video(av1, "av01.0.08M.10"),
            video(av1) { setInitializationData(config(0x4C)) },
            video(av1) { setColorInfo(ColorInfo.Builder().setLumaBitdepth(10).setChromaBitdepth(10).build()) },
            video(av1) { setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build()) },
        )
        val low = listOf(video(av1), video(av1, "av01.0.08M.08"), video(av1) { setInitializationData(config(0x0C)) })
        assertEquals(List(4) { C.FORMAT_HANDLED }, high.map(::claim))
        assertEquals(List(3) { C.FORMAT_UNSUPPORTED_TYPE }, low.map(::claim))
    }

    @Test
    fun `names for the message`() {
        val names = listOf(video(MimeTypes.VIDEO_VC1), video(MimeTypes.VIDEO_AV1), video(MimeTypes.VIDEO_DOLBY_VISION, "dav1.10.09"), video("video/x-unknown"))
        assertEquals(listOf("VC-1", "10-bit AV1", "Dolby Vision AV1", null), names.map(UndecodableVideoRenderer::nameOf))
        assertTrue(Vc1VideoFormatHeuristics.isLikelyVc1(codecs = "This headset can't decode VC-1 video."))
    }
}

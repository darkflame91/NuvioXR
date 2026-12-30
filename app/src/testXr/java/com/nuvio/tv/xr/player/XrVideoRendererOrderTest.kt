package com.nuvio.tv.xr.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.MappingTrackSelector
import com.nuvio.tv.xr.av1.Av1Renderer
import kotlin.test.assertEquals
import org.junit.Test

/** Which renderer the player's track selector gives a video track group to, with the renderers in the xr build's order. */
@androidx.annotation.OptIn(UnstableApi::class)
class XrVideoRendererOrderTest {
    private class Fake(private val id: String, private val answer: (Format) -> Int) : BaseRenderer(C.TRACK_TYPE_VIDEO) {
        override fun getName() = id
        override fun isReady() = false
        override fun isEnded() = false
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit
        override fun supportsFormat(format: Format) = answer(format)
    }

    private class Mapped(val renderer: Int) : RuntimeException()

    /** The real mapping of groups to renderers; the selection after it needs Android classes, so it ends here. */
    private fun renderer(renderers: List<Renderer>, vararg formats: Format): String {
        val selector = object : MappingTrackSelector() {
            override fun selectTracks(
                mapped: MappedTrackInfo, supports: Array<Array<IntArray>>, adaptation: IntArray,
                periodId: MediaSource.MediaPeriodId, timeline: Timeline,
            ) = throw Mapped((0 until mapped.rendererCount).single { mapped.getTrackGroups(it).length > 0 })
        }
        return try {
            selector.selectTracks(renderers.map { it.capabilities }.toTypedArray(), TrackGroupArray(TrackGroup(*formats)),
                MediaSource.MediaPeriodId(Any()), Timeline.EMPTY)
            error("no mapping")
        } catch (mapped: Mapped) {
            renderers[mapped.renderer].name
        }
    }

    private fun answer(support: Int) = RendererCapabilities.create(support)

    private fun video(type: String, codecs: String) = Format.Builder().setSampleMimeType(type).setCodecs(codecs).build()

    private val hevc = video(MimeTypes.VIDEO_H265, "hvc1.1.6.L120.90")
    private val av1 = video(MimeTypes.VIDEO_AV1, "av01.0.08M.08")
    private val av1TenBit = video(MimeTypes.VIDEO_AV1, "av01.0.08M.10")

    private enum class Mode { OFF, ON, PREFER }

    /** As the factory and hook H28 build them. [hardwareAv1]: the device has a decoder for AV1. */
    private fun renderers(mode: Mode, hardwareAv1: Boolean, softwareAv1: Boolean = true): List<Renderer> {
        val extension = Fake("extension") { answer(if (it.sampleMimeType == MimeTypes.VIDEO_AV1) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE) }
        val out = mutableListOf<Renderer>()
        if (mode == Mode.PREFER) out.add(extension)  // the factory puts a preferred one in before the hook runs
        val platform = Fake("platform") {
            val support = if (hardwareAv1 || it.sampleMimeType != MimeTypes.VIDEO_AV1) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE
            answer(support)
        }
        val own = Fake("av1") {
            val support = RendererCapabilities.getFormatSupport(platform.capabilities.supportsFormat(it))
            answer(if (softwareAv1 && Av1Renderer.takes(support, it)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        XrVideoRenderer.place(out, platform, own, UndecodableVideoRenderer(platform.capabilities))
        if (mode == Mode.ON) out.add(extension)
        return out
    }

    @Test
    fun `a group with HEVC and AV1 goes to the platform renderer`() {
        for (mode in Mode.entries) for (other in listOf(av1, av1TenBit)) {
            assertEquals("platform", renderer(renderers(mode, hardwareAv1 = false), other, hevc), "$mode ${other.codecs}")
        }
    }

    @Test
    fun `AV1 alone goes to our software decoder, without it to the message, never to the extension`() {
        for (mode in Mode.entries) for (track in listOf(av1, av1TenBit)) {
            assertEquals("av1", renderer(renderers(mode, hardwareAv1 = false), track), "$mode ${track.codecs}")
            assertEquals("UndecodableVideo", renderer(renderers(mode, hardwareAv1 = false, softwareAv1 = false), track), "$mode ${track.codecs}")
            assertEquals("platform", renderer(renderers(mode, hardwareAv1 = true), track), "$mode ${track.codecs}")
        }
    }
}

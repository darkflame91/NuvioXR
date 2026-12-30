package com.nuvio.tv.xr.player

import android.media.MediaCrypto
import android.os.Handler
import android.view.Surface
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.ui.screens.player.HardwareFirstVideoRenderer
import java.nio.ByteBuffer

/**
 * NuvioXR hook H28: upstream's video renderer with what the xr build adds to it. Only the xr build creates one ([add]);
 * `full` and `playstore` keep upstream's class.
 *
 * - The second view of frame-sequential stereo is skipped in the 2D window ([XrMediaHooks.skipsOutputFrame]).
 * - An optional picture stage between decoder and surface ([XrVideoStage], Dolby Vision to SDR).
 * - No released frame may be replaced in the SurfaceTexture queue ([XrMediaHooks.configureVideoCodec]).
 * - Both eyes of a late 3D picture are shown or dropped together ([XrMediaHooks.LateFrames]).
 * - The second view of a 3D film the decoder is too slow for is left out before the decoder.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class XrVideoRenderer private constructor(
    builder: MediaCodecVideoRenderer.Builder,
    isInBackgroundProvider: () -> Boolean,
) : HardwareFirstVideoRenderer(builder, isInBackgroundProvider) {
    /** Null unless the xr flavor registered a factory. */
    private val stage = XrMediaHooks.newVideoStage()

    /** Kept for [released], which renders without upstream's own path. */
    private var frameListener: VideoFrameMetadataListener? = null

    /** The frame in question is the last one ([XrMediaHooks.isLastFrame]); upstream's own flag goes on to upstream's code. */
    private var isLastFrame = false

    override fun processOutputBuffer(
        positionUs: Long,
        elapsedRealtimeUs: Long,
        codec: MediaCodecAdapter?,
        buffer: ByteBuffer?,
        bufferIndex: Int,
        bufferFlags: Int,
        sampleCount: Int,
        bufferPresentationTimeUs: Long,
        isDecodeOnlyBuffer: Boolean,
        isLastBuffer: Boolean,
        format: Format,
    ): Boolean {
        val lastUs = lastBufferInStreamPresentationTimeUs
        isLastFrame = XrMediaHooks.isLastFrame(isLastBuffer, lastUs, bufferPresentationTimeUs)
        if (codec != null && !isLastFrame && XrMediaHooks.skipsOutputFrame(format, bufferPresentationTimeUs - outputStreamOffsetUs)) {
            skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs)
            return true
        }
        XrMediaHooks.lateFrames?.onOutputFrame(format, bufferPresentationTimeUs - outputStreamOffsetUs)
        if (codec != null) {
            val frame = XrMediaHooks.LateFrames.Frame(
                playing = state == STATE_STARTED, isLast = isLastFrame, decodeOnly = isDecodeOnlyBuffer,
                toLastUs = if (lastUs == C.TIME_UNSET) C.TIME_UNSET else lastUs - bufferPresentationTimeUs,
            )
            if (released(codec, bufferIndex, bufferPresentationTimeUs - outputStreamOffsetUs, frame, format)) return true
        }
        return super.processOutputBuffer(
            positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags, sampleCount,
            bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format,
        )
    }

    /** A pause, a seek or the end of the film never leaves one eye of a 3D picture alone; false: upstream's rules. */
    private fun released(codec: MediaCodecAdapter, index: Int, timeUs: Long, frame: XrMediaHooks.LateFrames.Frame, format: Format): Boolean {
        val hook = XrMediaHooks.lateFrames ?: return false
        val releaseNs = hook.releaseTime(frame)
        if (releaseNs == XrMediaHooks.LateFrames.USUAL_RULES) return false
        if (releaseNs == XrMediaHooks.LateFrames.SKIP) {
            skipOutputBuffer(codec, index, timeUs)
            return true
        }
        frameListener?.onVideoFrameAboutToBeRendered(timeUs, releaseNs, format, codecOutputMediaFormat)
        renderOutputBufferV21(codec, index, timeUs, releaseNs)
        return true
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean) {
        XrMediaHooks.lateFrames?.onSeek()
        super.onPositionReset(positionUs, joining)
    }

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType == Renderer.MSG_SET_VIDEO_FRAME_METADATA_LISTENER) {
            frameListener = message as VideoFrameMetadataListener?
        }
        super.handleMessage(messageType, message)
    }

    override fun shouldDropOutputBuffer(earlyUs: Long, elapsedRealtimeUs: Long, isLastBuffer: Boolean): Boolean =
        XrMediaHooks.lateFrames?.drops(earlyUs, elapsedRealtimeUs, isLastFrame)
            ?: super.shouldDropOutputBuffer(earlyUs, elapsedRealtimeUs, isLastBuffer)

    override fun shouldForceRenderOutputBuffer(earlyUs: Long, elapsedSinceLastRenderUs: Long): Boolean =
        XrMediaHooks.lateFrames?.forces(earlyUs, elapsedSinceLastRenderUs)
            ?: super.shouldForceRenderOutputBuffer(earlyUs, elapsedSinceLastRenderUs)

    override fun getMediaCodecConfiguration(
        codecInfo: MediaCodecInfo,
        format: Format,
        crypto: MediaCrypto?,
        codecOperatingRate: Float,
    ): MediaCodecAdapter.Configuration =
        super.getMediaCodecConfiguration(codecInfo, format, crypto, codecOperatingRate)
            .also { XrMediaHooks.configureVideoCodec(it.mediaFormat) }
            .let { withStage(it) }

    private fun withStage(c: MediaCodecAdapter.Configuration): MediaCodecAdapter.Configuration {
        val stage = stage ?: return c
        stage.onConfigure(c.mediaFormat, c.format)
        val input = stage.codecSurface ?: return c
        stage.setOutput(surface)
        return MediaCodecAdapter.Configuration.createForVideoDecoding(c.codecInfo, c.mediaFormat, c.format, input, c.crypto)
    }

    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        codec?.let { stage?.onQueueInput(it, buffer, surface) }
        super.onQueueInputBuffer(buffer)
    }

    override fun setOutputSurfaceV23(codec: MediaCodecAdapter, surface: Surface) {
        if (stage?.codecSurface == null) return super.setOutputSurfaceV23(codec, surface)
        stage.setOutput(surface.takeIf { it === this.surface })
    }

    override fun detachOutputSurfaceV35(codec: MediaCodecAdapter) {
        if (stage?.codecSurface == null) super.detachOutputSurfaceV35(codec) else stage.setOutput(null)
    }

    override fun renderOutputBufferV21(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long, releaseTimeNs: Long) {
        stage?.onRelease(presentationTimeUs + outputStreamOffsetUs, releaseTimeNs)
        XrMediaHooks.lateFrames?.onReleased(presentationTimeUs, releaseTimeNs)
        super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs)
    }

    override fun shouldDiscardDecoderInputBuffer(buffer: DecoderInputBuffer): Boolean {
        if (stage?.discardsInput(buffer) == true) {
            buffer.clear()
            decoderCounters.skippedInputBufferCount++
            return true
        }
        return super.shouldDiscardDecoderInputBuffer(buffer)
    }

    override fun onReset() {
        try {
            super.onReset()
        } finally {
            stage?.release()
        }
    }

    /** Makes the renderer that decodes AV1 in software, or null; it gets what the platform's decoders can do. */
    fun interface SoftwareAv1 {
        fun create(platform: RendererCapabilities, handler: Handler, listener: VideoRendererEventListener, allowedJoiningTimeMs: Long): Renderer?
    }

    companion object {
        /** Set once by the xr flavor; null everywhere else. */
        @Volatile
        var softwareAv1: SoftwareAv1? = null

        /** Adds the xr build's renderers to [out] in place of upstream's; false (nothing added) in the other builds. */
        @JvmStatic
        fun add(
            out: MutableList<Renderer>,
            builder: MediaCodecVideoRenderer.Builder,
            isInBackgroundProvider: () -> Boolean,
            eventHandler: Handler,
            eventListener: VideoRendererEventListener,
            allowedJoiningTimeMs: Long,
        ): Boolean {
            if (!BuildConfig.IS_XR_BUILD) return false
            val video = XrVideoRenderer(builder, isInBackgroundProvider)
            val av1 = softwareAv1?.create(video.capabilities, eventHandler, eventListener, allowedJoiningTimeMs)
            place(out, video, av1, UndecodableVideoRenderer(video.capabilities))
            return true
        }

        /**
         * [video], then [av1], then [undecodable], then the extension renderers: of the renderers that play a track of a
         * group equally well, the player takes the first. [out] holds the extension renderers that are preferred; the
         * factory appends the others later.
         */
        @VisibleForTesting
        fun place(out: MutableList<Renderer>, video: Renderer, av1: Renderer?, undecodable: Renderer) {
            out.addAll(0, listOfNotNull(video, av1, undecodable))
        }
    }
}

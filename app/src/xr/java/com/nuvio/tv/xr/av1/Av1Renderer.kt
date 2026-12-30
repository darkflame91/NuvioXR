package com.nuvio.tv.xr.av1

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.exoplayer.video.VideoFrameReleaseHelper
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.nuvio.tv.xr.dovi.DoviGlStage
import com.nuvio.tv.xr.player.XrMediaHooks
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.av1.Av1Native

/**
 * AV1 for headsets without a decoder for it: dav1d in software ([Av1SoftwareDecoder]), shown through [Av1Output].
 *
 * Media3's base class decides which frame to show, but shows it up to 30 ms early without saying so. Here each
 * frame gets the release time MediaCodec's renderer would give it, for the surface and for the frame listener, so that
 * the theater paces both alike.
 */
@UnstableApi
internal class Av1Renderer(
    context: Context,
    private val platform: RendererCapabilities,
    eventHandler: Handler,
    eventListener: VideoRendererEventListener,
    allowedJoiningTimeMs: Long,
) : DecoderVideoRenderer(allowedJoiningTimeMs, eventHandler, eventListener, MAX_DROPPED_TO_NOTIFY) {
    private val releaseTimes = VideoFrameReleaseHelper(context)
    private var output: Av1Output? = null
    private var decoder: Av1SoftwareDecoder? = null
    private var surface: Surface? = null
    private var listener: VideoFrameMetadataListener? = null

    private var positionUs = 0L
    private var renderStartUs = 0L
    private var speed = 1f
    private var leadUs = LEAD_US
    private var releaseNs = 0L
    private var frameRate = Format.NO_VALUE.toFloat()

    /** The film's format with the colours filled in, for the listener; made anew when one of its sources changes. */
    private var shownFormat: Format? = null
    private var shownSource: Format? = null
    private var shownCodes: Av1Stream.Codes? = null
    private var shownInWindow = false
    private var colour: Av1Stream.Colour? = null

    private var statsAtMs = 0L
    private var statsShown = 0
    private var statsDropped = 0

    override fun getName() = "Av1Software"

    override fun supportsFormat(format: Format): Int = when {
        format.sampleMimeType != MimeTypes.VIDEO_AV1 -> RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        !takes(RendererCapabilities.getFormatSupport(platform.supportsFormat(format)), format) || !Av1Native.available ->
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        else -> RendererCapabilities.create(C.FORMAT_HANDLED, ADAPTIVE_SEAMLESS, TUNNELING_NOT_SUPPORTED)
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Decoder<DecoderInputBuffer, out VideoDecoderOutputBuffer, out DecoderException> {
        val threads = Runtime.getRuntime().availableProcessors()
        XrLog.i("av1", "software decoder", "video" to "${format.width}x${format.height}", "codecs" to format.codecs, "threads" to threads)
        return Av1SoftwareDecoder(threads).also { decoder = it }
    }

    override fun releaseDecoder() {
        super.releaseDecoder()
        decoder = null
        heavy = false
    }

    override fun canReuseDecoder(decoderName: String, oldFormat: Format, newFormat: Format): DecoderReuseEvaluation {
        val same = oldFormat.sampleMimeType == newFormat.sampleMimeType
        return DecoderReuseEvaluation(decoderName, oldFormat, newFormat,
            if (same) DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION else DecoderReuseEvaluation.REUSE_RESULT_NO,
            if (same) 0 else DecoderReuseEvaluation.DISCARD_REASON_MIME_TYPE_CHANGED)
    }

    override fun setDecoderOutputMode(outputMode: Int) = Unit // frames are made for a surface, whatever it is

    override fun handleMessage(messageType: Int, message: Any?) {
        when (messageType) {
            Renderer.MSG_SET_VIDEO_OUTPUT -> {
                val next = message as? Surface
                if (next !== surface) {
                    output?.detach()
                    surface = next
                    releaseTimes.onSurfaceChanged(next)
                }
            }
            Renderer.MSG_SET_VIDEO_FRAME_METADATA_LISTENER -> {
                val next = message as VideoFrameMetadataListener?
                listener = next
                val own = next?.let {
                    VideoFrameMetadataListener { timeUs, _, format, _ -> it.onVideoFrameAboutToBeRendered(timeUs, releaseNs, shownFormat ?: format, null) }
                }
                return super.handleMessage(messageType, own)
            }
        }
        super.handleMessage(messageType, message)
    }

    /**
     * The base class takes a frame 30 ms before its time. Drawing and the theater's queue need more, so it is told a later
     * position; the rules for late frames below take that off again.
     */
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        this.positionUs = positionUs
        renderStartUs = elapsedRealtimeUs
        super.render(positionUs + leadUs, elapsedRealtimeUs)
        report()
    }

    /** Whether the film is one that takes more than the headset's resting clock: above 1080p or 30 pictures per second; and how long drawing takes. */
    private fun updateHeavy(width: Int, height: Int) {
        val large = width * height > 1920 * 1200
        heavy = large || frameRate > 31f
        leadUs = if (large) LEAD_LARGE_US else LEAD_US
    }

    override fun setPlaybackSpeed(currentPlaybackSpeed: Float, targetPlaybackSpeed: Float) {
        super.setPlaybackSpeed(currentPlaybackSpeed, targetPlaybackSpeed)
        speed = currentPlaybackSpeed
        releaseTimes.onPlaybackSpeed(currentPlaybackSpeed)
    }

    /** A late frame is only worth dropping when a newer one is there: showing it does not delay the decoder. */
    override fun shouldDropOutputBuffer(earlyUs: Long, elapsedRealtimeUs: Long): Boolean =
        super.shouldDropOutputBuffer(earlyUs + leadUs, elapsedRealtimeUs) && (decoder?.readyFrames ?: 0) > 0

    override fun shouldDropBuffersToKeyframe(earlyUs: Long, elapsedRealtimeUs: Long): Boolean =
        super.shouldDropBuffersToKeyframe(earlyUs + leadUs, elapsedRealtimeUs)

    override fun shouldForceRenderOutputBuffer(earlyUs: Long, elapsedSinceLastRenderUs: Long): Boolean =
        super.shouldForceRenderOutputBuffer(earlyUs + leadUs, elapsedSinceLastRenderUs)

    override fun dropOutputBuffer(outputBuffer: VideoDecoderOutputBuffer) {
        releaseTimes.onNextFrame(outputBuffer.timeUs)
        statsDropped++
        super.dropOutputBuffer(outputBuffer)
    }

    override fun renderOutputBuffer(outputBuffer: VideoDecoderOutputBuffer, presentationTimeUs: Long, outputFormat: Format) {
        if (XrMediaHooks.skipsOutputFrame(outputFormat, presentationTimeUs)) return skipOutputBuffer(outputBuffer)
        if (outputFormat.frameRate != frameRate) {
            frameRate = outputFormat.frameRate
            releaseTimes.onFormatChanged(frameRate)
        }
        releaseTimes.onNextFrame(outputBuffer.timeUs)
        val nowNs = System.nanoTime()
        val sinceUs = SystemClock.elapsedRealtime() * 1000 - renderStartUs
        val earlyUs = ((outputBuffer.timeUs - positionUs) / speed.toDouble()).toLong() - sinceUs
        val dueNs = if (state == Renderer.STATE_STARTED && earlyUs > 0) releaseTimes.adjustReleaseTime(nowNs + earlyUs * 1000) else nowNs
        // Never the same time twice: the theater knows frames by it.
        releaseNs = maxOf(dueNs, nowNs, releaseNs + 1)
        fillColours(outputBuffer as Av1Frame, outputFormat)
        updateHeavy(outputBuffer.width, outputBuffer.height)
        super.renderOutputBuffer(outputBuffer, presentationTimeUs, outputFormat)
    }

    private fun fillColours(frame: Av1Frame, format: Format) {
        val window = surface !== DoviGlStage.theaterSurface
        if (format === shownSource && frame.codes == shownCodes && window == shownInWindow) return
        val filled = Av1Stream.colour(format.colorInfo, frame.codes, frame.bits, frame.height, convertHdr = window)
        shownInWindow = window
        colour = filled
        shownFormat = format.buildUpon().setColorInfo(filled.color).build()
        shownSource = format
        shownCodes = frame.codes
    }

    override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        val out = output ?: Av1Output().also { output = it }
        out.show(outputBuffer as Av1Frame, surface, releaseNs, colour ?: return outputBuffer.release(), shownInWindow)
        statsShown++
    }

    override fun onStarted() {
        super.onStarted()
        releaseTimes.onStarted()
        statsAtMs = 0
    }

    override fun onStopped() {
        releaseTimes.onStopped()
        super.onStopped()
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean) {
        output?.dropWaiting()
        super.onPositionReset(positionUs, joining)
        releaseTimes.onPositionReset()
    }

    override fun onDisabled() {
        try {
            super.onDisabled()
        } finally {
            output?.release()
            output = null
        }
    }

    /** Frames the surface did not take count as dropped; every ten seconds a line for the log. */
    private fun report() {
        if (state != Renderer.STATE_STARTED) return
        val now = SystemClock.elapsedRealtime()
        if (statsAtMs == 0L) {
            statsAtMs = now
            statsShown = 0
            statsDropped = 0
            output?.takeCounts()
            return
        }
        if (now - statsAtMs < STATS_MS) return
        val counts = output?.takeCounts()
        if (counts != null && counts.lost > 0) updateDroppedBufferCounters(0, counts.lost)
        XrLog.i("av1", "keeping up",
            "shownFps" to "%.1f".format(statsShown * 1000f / (now - statsAtMs)), "dropped" to statsDropped, "lost" to (counts?.lost ?: 0),
            "ahead" to (decoder?.readyFrames ?: 0),
            "drawMs" to "%.1f".format(if (counts == null || counts.drawn == 0) 0f else counts.drawNs / 1e6f / counts.drawn))
        statsAtMs = now
        statsShown = 0
        statsDropped = 0
    }

    companion object {
        private const val MAX_DROPPED_TO_NOTIFY = 50
        private const val STATS_MS = 10_000L
        private const val LEAD_US = 30_000L
        private const val LEAD_LARGE_US = 55_000L

        /** While true the theater asks for a higher CPU clock. */
        @Volatile
        var heavy = false
            private set(value) {
                if (field == value) return
                field = value
                onHeavyChanged?.invoke()
            }

        /** Set by the theater while it is open; called on the playback thread. */
        @Volatile
        var onHeavyChanged: (() -> Unit)? = null

        /** Whether a frame announced to a frame listener came from here; its buffer is R'G'B'. */
        fun isOwnFrame(format: Format, mediaFormat: MediaFormat?): Boolean = mediaFormat == null && format.sampleMimeType == MimeTypes.VIDEO_AV1

        /** Any decoder of the platform goes first, also one that says the film is too much for it. */
        @VisibleForTesting
        fun takes(platformSupport: Int, format: Format): Boolean =
            format.sampleMimeType == MimeTypes.VIDEO_AV1 && format.cryptoType == C.CRYPTO_TYPE_NONE &&
                (platformSupport == C.FORMAT_UNSUPPORTED_SUBTYPE || platformSupport == C.FORMAT_UNSUPPORTED_TYPE)
    }
}

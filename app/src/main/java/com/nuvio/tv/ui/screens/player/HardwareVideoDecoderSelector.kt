package com.nuvio.tv.ui.screens.player

import android.media.MediaCodecList
import android.os.Build
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer

private val HARDWARE_FIRST_VIDEO_TYPES = setOf(
    MimeTypes.VIDEO_H264,
    MimeTypes.VIDEO_H265,
    MimeTypes.VIDEO_VP9,
    MimeTypes.VIDEO_AV1,
    MimeTypes.VIDEO_DOLBY_VISION,
)

private val SOFTWARE_DECODER_PREFIXES = listOf("omx.google.", "c2.android.", "c2.google.", "omx.ffmpeg.")
private const val MTK_CODEC2_DECODER_PREFIX = "c2.mtk."

/**
 * Android's software decoders are left out only when a hardware decoder supports this exact format
 * (profile, level, size), so a stream beyond the hardware still plays in software.
 */
internal fun <T> hardwareFirstVideoDecoders(
    mimeType: String?,
    decoders: List<T>,
    isSoftware: (T) -> Boolean,
    supportsFormat: (T) -> Boolean,
): List<T> {
    if (mimeType !in HARDWARE_FIRST_VIDEO_TYPES) return decoders
    val hardware = decoders.filterNot(isSoftware)
    return if (hardware.any(supportsFormat)) hardware else decoders
}

internal fun hardwareFirstVideoDecoders(format: Format, decoders: List<MediaCodecInfo>): List<MediaCodecInfo> =
    hardwareFirstVideoDecoders(format.sampleMimeType, decoders, ::isSoftwareDecoder) {
        runCatching { it.isFormatSupported(format) }.getOrDefault(false)
    }

/**
 * MediaTek Codec2 TV video decoders (`c2.mtk.*`) can stay off the hardware display/PQ pipeline if
 * initially configured on an off-display surface (placeholder or API 35+ detached surface) and
 * moved to the real `SurfaceView` later. Other decoders keep upstream Media3 surface behavior.
 */
internal fun requiresRealSurfaceForInitialCodec(codecName: String): Boolean =
    codecName.startsWith(MTK_CODEC2_DECODER_PREFIX, ignoreCase = true)

/**
 * Startup gate for [HardwareFirstVideoRenderer], applied only to decoders matching
 * [requiresRealSurfaceForInitialCodec] (`c2.mtk.*`).
 *
 * Keeps new non-tunneled `c2.mtk.*` codec creation off Media3's placeholder and detached surfaces
 * until a real output surface is attached, and suppresses Media3's `getCodec() == null` readiness
 * shortcut only while [isAwaitingRealSurface] is true before a codec has been initialized since
 * the last renderer reset (or transition from tunneled to non-tunneled playback). Non-`c2.mtk.*`
 * decoders never engage this gate and pass straight through to upstream Media3.
 *
 * Once a codec exists, Media3's own `VideoFrameReleaseControl` gates readiness on first-frame
 * release (and resets across seeks, surface changes, and stream changes); parking an existing live
 * codec on its placeholder/detached surface across surface loss keeps upstream Media3 behavior,
 * and if Media3 releases the codec mid-session (e.g. flush-release on disable or background
 * reclamation), [hasInitializedCodec] stays true across re-enable (and [isAwaitingRealSurface]
 * stays false) so a paused player does not enter `STATE_BUFFERING`.
 *
 * If the gate blocks in the foreground without a surface for [surfaceWaitTimeoutMs], it drops for
 * this renderer until [onReset] (falling back to upstream Media3 placeholder/readiness behavior)
 * so a missing surface cannot leave playback stuck in `STATE_BUFFERING`. The timer pauses and
 * resets while backgrounded so leaving the app during startup does not initialize a codec on a
 * placeholder surface. `VIDEO_EFFECT` (`VideoSink`) is unaffected.
 */
internal class HardwareVideoStartupGate(
    private val surfaceWaitTimeoutMs: Long = DEFAULT_SURFACE_WAIT_TIMEOUT_MS,
    private val onSurfaceWaitTimeout: (waitedMs: Long) -> Unit = {},
) {
    companion object {
        const val DEFAULT_SURFACE_WAIT_TIMEOUT_MS = 2_000L
        private const val UNSET_MS = Long.MIN_VALUE
    }

    var hasInitializedCodec: Boolean = false
        private set

    var isAwaitingRealSurface: Boolean = false
        private set

    var timedOutWaitingForSurface: Boolean = false
        private set

    private var wasTunneled: Boolean = false
    private var foregroundWaitStartedAtMs: Long = UNSET_MS

    fun onEnabled(hasCodec: Boolean, tunneling: Boolean) {
        foregroundWaitStartedAtMs = UNSET_MS
        isAwaitingRealSurface = false
        if (hasCodec) {
            hasInitializedCodec = true
        } else if (wasTunneled && !tunneling) {
            // MediaCodecVideoRenderer.onEnabled() releases a retained tunneled codec when switching
            // to non-tunneled playback; re-arm the gate for the new non-tunneled codec.
            hasInitializedCodec = false
            timedOutWaitingForSurface = false
        }
        wasTunneled = tunneling
    }

    fun onCodecInitialized() {
        hasInitializedCodec = true
        isAwaitingRealSurface = false
        foregroundWaitStartedAtMs = UNSET_MS
    }

    fun onReset() {
        hasInitializedCodec = false
        isAwaitingRealSurface = false
        wasTunneled = false
        foregroundWaitStartedAtMs = UNSET_MS
        timedOutWaitingForSurface = false
    }

    fun shouldAllowOffDisplaySurface(
        hasCodec: Boolean,
        superAllowed: Boolean,
        tunneling: Boolean = false,
        nowMs: Long = 0L,
        isInBackground: Boolean = false,
    ): Boolean {
        if (!superAllowed) return false
        if (hasCodec || tunneling || timedOutWaitingForSurface) return true
        val timedOut = checkForegroundWaitTimeout(nowMs = nowMs, isInBackground = isInBackground)
        if (!timedOut && !hasInitializedCodec) {
            isAwaitingRealSurface = true
        }
        return timedOut
    }

    fun isReady(
        superReady: Boolean,
        tunneling: Boolean,
        hasCodec: Boolean,
        nowMs: Long = 0L,
        isInBackground: Boolean = false,
    ): Boolean {
        if (!superReady) return false
        if (!isAwaitingRealSurface || tunneling || hasCodec || hasInitializedCodec || timedOutWaitingForSurface) {
            return true
        }
        return checkForegroundWaitTimeout(nowMs = nowMs, isInBackground = isInBackground)
    }

    private fun checkForegroundWaitTimeout(nowMs: Long, isInBackground: Boolean): Boolean {
        if (isInBackground) {
            foregroundWaitStartedAtMs = UNSET_MS
            return false
        }
        if (foregroundWaitStartedAtMs == UNSET_MS) {
            foregroundWaitStartedAtMs = nowMs
            return false
        }
        val waitedMs = nowMs - foregroundWaitStartedAtMs
        if (waitedMs >= surfaceWaitTimeoutMs) {
            timedOutWaitingForSurface = true
            isAwaitingRealSurface = false
            onSurfaceWaitTimeout(waitedMs)
            return true
        }
        return false
    }
}

/**
 * The platform video renderer with [hardwareFirstVideoDecoders] applied to its decoder list
 * and [HardwareVideoStartupGate] keeping new non-tunneled `c2.mtk.*` codec creation on the real
 * surface.
 */
internal class HardwareFirstVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val isInBackgroundProvider: () -> Boolean = { false },
) : MediaCodecVideoRenderer(builder) {
    private val startupGate = HardwareVideoStartupGate(
        onSurfaceWaitTimeout = { waitedMs ->
            Log.w(
                PlayerRuntimeController.TAG,
                "VIDEO_STARTUP_GATE: no video surface after ${waitedMs}ms in foreground; " +
                    "falling back to default Media3 surface behavior",
            )
        },
    )

    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): List<MediaCodecInfo> =
        hardwareFirstVideoDecoders(format, super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder))

    // NuvioXR H28: the xr build skips the second view of frame-sequential stereo in the 2D window; no-op elsewhere.
    override fun processOutputBuffer(
        positionUs: Long,
        elapsedRealtimeUs: Long,
        codec: MediaCodecAdapter?,
        buffer: java.nio.ByteBuffer?,
        bufferIndex: Int,
        bufferFlags: Int,
        sampleCount: Int,
        bufferPresentationTimeUs: Long,
        isDecodeOnlyBuffer: Boolean,
        isLastBuffer: Boolean,
        format: Format,
    ): Boolean {
        if (codec != null && !isLastBuffer &&
            com.nuvio.tv.xr.player.XrMediaHooks.skipsOutputFrame(format, bufferPresentationTimeUs)
        ) {
            skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs)
            return true
        }
        com.nuvio.tv.xr.player.XrMediaHooks.lateFrames?.onOutputFrame(format, bufferPresentationTimeUs - outputStreamOffsetUs) // NuvioXR H43
        if (codec != null && !isDecodeOnlyBuffer &&
            xrReleased(codec, bufferIndex, bufferPresentationTimeUs - outputStreamOffsetUs, isLastBuffer, format)
        ) {
            return true
        }
        return super.processOutputBuffer(
            positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags, sampleCount,
            bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format,
        )
    }

    // NuvioXR H43: a pause between the eyes of a 3D picture still shows the second one; false (upstream's rules) elsewhere.
    private var xrFrameListener: androidx.media3.exoplayer.video.VideoFrameMetadataListener? = null

    private fun xrReleased(codec: MediaCodecAdapter, index: Int, timeUs: Long, isLast: Boolean, format: Format): Boolean {
        val hook = com.nuvio.tv.xr.player.XrMediaHooks.lateFrames ?: return false
        val releaseNs = hook.releaseTime(playing = state == STATE_STARTED, isLast = isLast)
        if (releaseNs == com.nuvio.tv.xr.player.XrMediaHooks.LateFrames.USUAL_RULES) return false
        if (releaseNs == com.nuvio.tv.xr.player.XrMediaHooks.LateFrames.SKIP) {
            skipOutputBuffer(codec, index, timeUs)
            return true
        }
        xrFrameListener?.onVideoFrameAboutToBeRendered(timeUs, releaseNs, format, codecOutputMediaFormat)
        renderOutputBufferV21(codec, index, timeUs, releaseNs)
        return true
    }

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType == androidx.media3.exoplayer.Renderer.MSG_SET_VIDEO_FRAME_METADATA_LISTENER) {
            xrFrameListener = message as androidx.media3.exoplayer.video.VideoFrameMetadataListener?
        }
        super.handleMessage(messageType, message)
    }

    // NuvioXR H43: the xr build shows or drops both eyes of a late 3D picture together; upstream's rules elsewhere.
    override fun shouldDropOutputBuffer(earlyUs: Long, elapsedRealtimeUs: Long, isLastBuffer: Boolean): Boolean =
        com.nuvio.tv.xr.player.XrMediaHooks.lateFrames?.drops(earlyUs, elapsedRealtimeUs, isLastBuffer)
            ?: super.shouldDropOutputBuffer(earlyUs, elapsedRealtimeUs, isLastBuffer)

    override fun shouldForceRenderOutputBuffer(earlyUs: Long, elapsedSinceLastRenderUs: Long): Boolean =
        com.nuvio.tv.xr.player.XrMediaHooks.lateFrames?.forces(earlyUs, elapsedSinceLastRenderUs)
            ?: super.shouldForceRenderOutputBuffer(earlyUs, elapsedSinceLastRenderUs)

    // NuvioXR H33: the xr build lets no released frame be replaced in the SurfaceTexture queue; no-op elsewhere.
    override fun getMediaCodecConfiguration(
        codecInfo: MediaCodecInfo,
        format: Format,
        crypto: android.media.MediaCrypto?,
        codecOperatingRate: Float,
    ): MediaCodecAdapter.Configuration =
        super.getMediaCodecConfiguration(codecInfo, format, crypto, codecOperatingRate)
            .also { com.nuvio.tv.xr.player.XrMediaHooks.configureVideoCodec(it.mediaFormat) }
            .let { xrStageConfiguration(it) }

    // NuvioXR H29: the xr build can put a picture stage between decoder and surface (Dolby Vision to SDR); null elsewhere.
    private val xrStage = com.nuvio.tv.xr.player.XrMediaHooks.newVideoStage()

    private fun xrStageConfiguration(c: MediaCodecAdapter.Configuration): MediaCodecAdapter.Configuration {
        val stage = xrStage ?: return c
        stage.onConfigure(c.mediaFormat, c.format)
        val input = stage.codecSurface ?: return c
        stage.setOutput(surface)
        return MediaCodecAdapter.Configuration.createForVideoDecoding(c.codecInfo, c.mediaFormat, c.format, input, c.crypto)
    }

    override fun onQueueInputBuffer(buffer: androidx.media3.decoder.DecoderInputBuffer) {
        codec?.let { xrStage?.onQueueInput(it, buffer, surface) }
        super.onQueueInputBuffer(buffer)
    }

    override fun setOutputSurfaceV23(codec: MediaCodecAdapter, surface: android.view.Surface) {
        if (xrStage?.codecSurface == null) return super.setOutputSurfaceV23(codec, surface)
        xrStage.setOutput(surface.takeIf { it === this.surface })
    }

    override fun detachOutputSurfaceV35(codec: MediaCodecAdapter) {
        if (xrStage?.codecSurface == null) super.detachOutputSurfaceV35(codec) else xrStage.setOutput(null)
    }

    override fun renderOutputBufferV21(codec: MediaCodecAdapter, index: Int, presentationTimeUs: Long, releaseTimeNs: Long) {
        xrStage?.onRelease(presentationTimeUs + outputStreamOffsetUs, releaseTimeNs)
        com.nuvio.tv.xr.player.XrMediaHooks.lateFrames?.onReleased(presentationTimeUs, releaseTimeNs) // NuvioXR H43
        super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs)
    }

    override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
        super.onEnabled(joining, mayRenderStartOfStream)
        // Check after super.onEnabled(), which releases a retained codec when tunneling changes.
        startupGate.onEnabled(hasCodec = codec != null, tunneling = configuration.tunneling)
    }

    override fun onCodecInitialized(
        name: String,
        codecConfiguration: MediaCodecAdapter.Configuration,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        super.onCodecInitialized(name, codecConfiguration, initializedTimestampMs, initializationDurationMs)
        startupGate.onCodecInitialized()
    }

    override fun shouldDiscardDecoderInputBuffer(buffer: DecoderInputBuffer): Boolean {
        // NuvioXR H44: the xr build can leave out the second view of a 3D film the decoder is too slow for; no-op elsewhere.
        if (xrStage?.discardsInput(buffer) == true) {
            buffer.clear()
            decoderCounters.skippedInputBufferCount++
            return true
        }
        if (super.shouldDiscardDecoderInputBuffer(buffer)) return true
        val dv = codec as? OmxDvPrimingAdapter ?: return false
        if (dv.shouldDiscard(buffer, codecInputFormat, lastResetPositionUs > streamOffsetUs, configuration.tunneling)) {
            buffer.clear()
            return true
        }
        return false
    }

    override fun onReset() {
        try {
            super.onReset()
        } finally {
            startupGate.onReset()
            xrStage?.release() // NuvioXR H29
        }
    }

    /**
     * Create a new `c2.mtk.*` video codec on the real output surface only (unless the foreground
     * wait timeout elapses). Once a codec exists, Media3 may park that live codec on its
     * placeholder surface across a surface loss as it does by default. Non-`c2.mtk.*` decoders
     * keep upstream Media3 behavior untouched.
     *
     * Observed on a MediaTek MT5896 TV: a `c2.mtk.*` codec configured on Media3's
     * `PlaceholderSurface` and moved to the `SurfaceView` later stays off the TV's hardware video
     * pipeline (no HDR picture mode and ~80 ms A/V offset shift).
     */
    override fun shouldUsePlaceholderSurface(codecInfo: MediaCodecInfo): Boolean {
        if (!requiresRealSurfaceForInitialCodec(codecInfo.name)) {
            return super.shouldUsePlaceholderSurface(codecInfo)
        }
        return startupGate.shouldAllowOffDisplaySurface(
            hasCodec = codec != null,
            superAllowed = super.shouldUsePlaceholderSurface(codecInfo),
            tunneling = configuration.tunneling,
            nowMs = clock.elapsedRealtime(),
            isInBackground = isInBackgroundProvider(),
        )
    }

    /** Same `c2.mtk.*` real-surface rule for API 35+ detached-surface codecs. */
    override fun shouldUseDetachedSurface(codecInfo: MediaCodecInfo): Boolean {
        if (!requiresRealSurfaceForInitialCodec(codecInfo.name)) {
            return super.shouldUseDetachedSurface(codecInfo)
        }
        return startupGate.shouldAllowOffDisplaySurface(
            hasCodec = codec != null,
            superAllowed = super.shouldUseDetachedSurface(codecInfo),
            tunneling = configuration.tunneling,
            nowMs = clock.elapsedRealtime(),
            isInBackground = isInBackgroundProvider(),
        )
    }

    override fun isReady(): Boolean {
        if (!startupGate.isAwaitingRealSurface) {
            return super.isReady()
        }
        return startupGate.isReady(
            superReady = super.isReady(),
            tunneling = configuration.tunneling,
            hasCodec = codec != null,
            nowMs = clock.elapsedRealtime(),
            isInBackground = isInBackgroundProvider(),
        )
    }
}

internal fun isSoftwareDecoder(info: MediaCodecInfo): Boolean =
    info.softwareOnly || hasSoftwareDecoderName(info.name)

internal fun hasSoftwareDecoderName(name: String): Boolean {
    val lower = name.lowercase()
    return SOFTWARE_DECODER_PREFIXES.any { lower.startsWith(it) }
}

/** Extension decoders (libdav1d, libgav1, ffmpeg) are always software. */
internal fun isSoftwareVideoDecoderName(name: String, softwareOnlyNames: Set<String>): Boolean {
    val lower = name.lowercase()
    return lower in softwareOnlyNames ||
        hasSoftwareDecoderName(lower) ||
        lower.startsWith("lib") ||
        lower.startsWith("ffmpeg")
}

internal val softwareOnlyDecoderNames: Set<String> by lazy {
    if (Build.VERSION.SDK_INT < 29) return@lazy emptySet()
    runCatching {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { !it.isEncoder && it.isSoftwareOnly }
            .map { it.name.lowercase() }
            .toSet()
    }.getOrDefault(emptySet())
}

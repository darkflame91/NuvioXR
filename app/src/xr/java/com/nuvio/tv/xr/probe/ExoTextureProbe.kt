package com.nuvio.tv.xr.probe

import android.content.Context
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.nuvio.tv.xr.video.Media3VideoColor
import com.nuvio.xr.runtime.LatchPacer
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.diag.FrameStatsAggregator
import com.nuvio.xr.runtime.diag.ProbeRecorder
import com.nuvio.xr.runtime.diag.ProbeStatus
import com.nuvio.xr.runtime.diag.VideoLatchStats
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.Vec3
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * Probe b (PROBE-ONLY): a plain Media3 ExoPlayer renders into an external texture (SurfaceTexture →
 * GL_TEXTURE_EXTERNAL_OES) drawn on a quad. Per item: time to first frame, decoder counters, frames shown per second,
 * buffers never shown, A/V offset estimate. Items: `url` extra, else 1080p H.264 and 4K HEVC from the test server.
 * P2.2: the texture uses VIDEO latch pacing (`--es latch immediate` for A/B) and gets each frame's Media3 colour info
 * (HDR10 / HLG are tone mapped per the session's `toneMap*` extras); the report adds the colour, latch counters and
 * the YUV-conversion diagnostic per item.
 * The app's own player integration is P2.6.
 */
class ExoTextureProbe(host: ProbeHost) : BaseImmersiveProbe(host, "b", "ExoPlayer → SurfaceTexture → quad") {

    private var player: ExoPlayer? = null

    override suspend fun run(): String {
        val urls = host.request.url?.let(::listOf) ?: listOf(XrProbes.DEFAULT_1080P_H264, XrProbes.DEFAULT_2160P_HEVC)
        val seconds = host.request.durationS ?: 18
        val texture = createTexture() ?: run {
            recorder.check("external texture", ProbeStatus.FAIL, "texture not created")
            return "no external texture"
        }
        recorder.check("external texture", ProbeStatus.PASS, "id ${texture.id}")
        texture.pacing = host.request.latch ?: LatchPacer.Pacing.VIDEO
        val summaries = urls.mapIndexed { index, url -> playItem(index, url, seconds, texture) }
        session.removeQuad(QUAD_ID)
        return summaries.joinToString("; ")
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun playItem(index: Int, url: String, seconds: Int, texture: XrExternalTexture): String {
        val name = url.substringAfterLast('/')
        recorder.event("item", url)
        val startNs = System.nanoTime()
        val stats = VideoLatchStats(startNs)
        val refreshMatcher = com.nuvio.xr.runtime.RefreshRateMatcher(session) // P2.9
        val exo = ProbePlayers.create(host.activity, recorder, "item$index")
        player = exo
        texture.videoColor = null
        exo.setVideoFrameMetadataListener { _, releaseTimeNs, format, _ ->
            stats.onRelease(releaseTimeNs)
            refreshMatcher.onContentFps(format.frameRate.takeIf { it > 0f })
            val color = Media3VideoColor.from(format)
            if (color != null && color != texture.videoColor) texture.videoColor = color
        }
        exo.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    session.setQuad(videoQuad(texture, aspect, videoSize.width, videoSize.height))
                }
            }
        })
        session.setQuad(videoQuad(texture, 16f / 9f))
        session.frameListener = XrImmersiveSession.FrameListener { frame ->
            frame.latches.forEach { l ->
                if (l.textureId == texture.id) stats.onLatch(l.timestampNs, l.arrivalNs, l.latchNs, l.displayNs, l.framesConsumed)
            }
        }
        exo.setVideoSurface(texture.surface)
        exo.setMediaItem(MediaItem.fromUri(url))
        exo.repeatMode = Player.REPEAT_MODE_ONE
        exo.prepare()
        exo.playWhenReady = true
        drainFrames()
        val copiesBefore = layerCopies()
        val latchedBefore = texture.framesLatched
        val latchBefore = texture.latchStats()
        delay(seconds * 1_000L)
        val frames = FrameStatsAggregator.summarize(drainFrames())
        val layers = layerMetrics()
        val copies = layerCopies() - copiesBefore
        val latched = texture.framesLatched - latchedBefore
        val latchAfter = texture.latchStats()
        fun delta(key: String) = ((latchAfter[key] as? Long) ?: 0L) - ((latchBefore[key] as? Long) ?: 0L)
        val shown = delta("framesShown")
        val duplicates = delta("duplicateLatches")
        val skipped = delta("skippedBuffers")
        val yuvCheck = session.yuvConversionCheck(texture)
        val color = texture.effectiveColor
        val counters = ProbePlayers.counters(exo)
        val format = exo.videoFormat
        val error = exo.playerError
        session.frameListener = null
        exo.clearVideoSurface(texture.surface)
        exo.release()
        player = null

        val s = stats.summary()
        val contentFps = format?.frameRate?.takeIf { it > 0 }?.toDouble()
        recorder.metric("item$index", linkedMapOf(
            "url" to url,
            "video" to format?.let { "${it.sampleMimeType} ${it.width}x${it.height} ${it.frameRate}fps ${it.codecs ?: ""}".trim() },
            "contentFps" to contentFps,
            "decoder" to counters,
            "texture" to stats.summaryMap(),
            "xrFrames" to frames,
            "layers" to layers,
            "layerCopies" to copies,
            "framesLatched" to latched,
            // P2.2: colour handling and latch pacing (counters for this item's measuring window).
            "color" to color.describe(),
            "toneMapping" to if (color.isHdr) session.toneMapping.describe() else "n/a (SDR)",
            "latch" to latchAfter + mapOf("framesShownInWindow" to shown, "duplicatesInWindow" to duplicates,
                "skippedInWindow" to skipped),
            "yuvConversion" to yuvCheck?.toMap(),
            "playerError" to error?.let { "${it.errorCodeName}: ${it.message}" },
        ))
        if (session.renderPath == XrImmersiveSession.RenderPath.COMPOSITOR_LAYERS) {
            // At most one copy pass per latch (a latch may consume several queued buffers); +2 for the placeholder
            // fill and the swapchain re-creation on a resolution change, which copy without a new frame.
            // One copy pass per frame released for display; +3 for the placeholder fill, a swapchain re-creation on a
            // resolution change and the re-copy when the colour info arrives, which copy without a new frame.
            recorder.check("$name: compositor layer, one copy per new frame",
                layers.isNotEmpty() && copies in 1..(shown + 3),
                "copies $copies, frames shown $shown, buffers latched $latched, layers ${layers.joinToString { "${it["swapchain"]} ${it["texelsPerEyePx"]} texels/px" }}")
        }
        recorder.check("$name: no duplicate or skipped latches (${texture.pacing})", duplicates == 0L && skipped == 0L,
            "duplicates $duplicates, skipped $skipped, held ${delta("heldFrames")}, max hold ${latchAfter["maxHoldMs"]} ms")
        recorder.check("$name: colour info reached the renderer",
            color.source == com.nuvio.xr.runtime.color.XrVideoColor.Source.PLAYER,
            "${color.describe()}; yuv ${yuvCheck?.let { "implicit=${it.best} expected=${it.expected} ambiguous=${it.ambiguous}" } ?: "no diagnostic"}")
        val rendered = (counters["renderedOutputBufferCount"] as? Int) ?: 0
        val dropped = (counters["droppedBufferCount"] as? Int) ?: 0
        val ttff = s.firstFrameDisplayMs
        recorder.check("$name: playing", error == null && rendered > 0,
            "rendered=$rendered error=${error?.errorCodeName ?: "none"}")
        recorder.check("$name: first frame < 5 s", ttff != null && ttff < 5_000, "first frame displayed at ${ttff?.let { "%.0f ms".format(it) }}")
        recorder.check("$name: shown fps ≥ 95% of content", s.shownFps != null && contentFps != null && s.shownFps!! >= 0.95 * contentFps,
            "shown ${s.shownFps?.let { "%.2f".format(it) }} fps, content $contentFps fps, never shown ${s.buffersNeverShown}")
        recorder.check("$name: decoder drops ≤ 1%", rendered > 0 && dropped <= rendered / 100,
            "dropped=$dropped of rendered=$rendered (max consecutive ${counters["maxConsecutiveDroppedBufferCount"]})")
        val offset = s.avOffsetMs
        recorder.check("$name: |A/V offset p50| ≤ 45 ms", offset != null && abs(offset.p50) <= 45.0,
            offset?.let { "p50 %.1f ms (min %.1f, p95 %.1f, max %.1f); timestamp match %.2f".format(it.p50, it.min, it.p95, it.max, s.timestampMatchRatio ?: -1.0) } ?: "no data")
        recorder.check("$name: XR loop missed frames < 1%", frames != null && frames.missedPercent < 1.0,
            frames?.let { "%.1f fps, %.2f%% missed".format(it.measuredFps, it.missedPercent) } ?: "no samples")
        return "$name: ttff ${ttff?.let { "%.0f".format(it) }} ms, shown ${s.shownFps?.let { "%.1f".format(it) }}/${contentFps} fps, " +
            "dropped $dropped, A/V p50 ${offset?.let { "%.1f".format(it.p50) }} ms"
    }

    private fun videoQuad(texture: XrExternalTexture, aspect: Float, widthPx: Int = 0, heightPx: Int = 0): XrQuad {
        val width = 2.4f
        val quad = XrQuad(
            QUAD_ID, Pose(Vec3(0f, 0f, -2.5f)), width, width / aspect, XrQuad.Content.EXTERNAL_TEXTURE, texture.id,
            contentWidthPx = widthPx, contentHeightPx = heightPx, layerFilter = contentFilter,
        )
        // P2.3 screen-rig extras: the video fills a screen of its own aspect placed by the rig.
        val rig = host.request.screenRig ?: return quad
        return quad.onSurface(ScreenRig(rig.copy(aspect = aspect)).screen)
    }

    private fun layerCopies(): Long = session.layerStats().firstOrNull { it.id == QUAD_ID }?.copies ?: 0L

    override fun cleanup() {
        session.frameListener = null
        player?.release()
        player = null
    }

    private companion object {
        const val QUAD_ID = 10
    }
}

/** Plain Media3 ExoPlayer for the probes, with logging into the probe's recorder (PROBE-ONLY). */
@androidx.annotation.OptIn(UnstableApi::class)
internal object ProbePlayers {

    fun create(context: Context, recorder: ProbeRecorder, label: String): ExoPlayer {
        val player = ExoPlayer.Builder(context).build()
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                recorder.event("$label.decoder", "$decoderName (init ${initializationDurationMs} ms)")
                recorder.metric("$label.decoderName", decoderName)
            }

            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime, format: androidx.media3.common.Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?,
            ) {
                recorder.event("$label.format", "${format.sampleMimeType} ${format.width}x${format.height} ${format.frameRate}")
            }

            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                recorder.event("$label.renderedFirstFrame", (output as? Surface)?.let { "surface" } ?: output.javaClass.simpleName)
            }

            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                recorder.event("$label.droppedFrames", "$droppedFrames in $elapsedMs ms")
            }

            override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
                recorder.event("$label.state", when (state) {
                    Player.STATE_IDLE -> "IDLE"; Player.STATE_BUFFERING -> "BUFFERING"
                    Player.STATE_READY -> "READY"; Player.STATE_ENDED -> "ENDED"; else -> "$state"
                })
            }

            override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
                recorder.error("$label: ${error.errorCodeName}: ${error.message}")
            }
        })
        return player
    }

    fun counters(player: ExoPlayer): Map<String, Any?> {
        val c = player.videoDecoderCounters ?: return emptyMap()
        c.ensureUpdated()
        return linkedMapOf(
            "decoderInitCount" to c.decoderInitCount,
            "queuedInputBufferCount" to c.queuedInputBufferCount,
            "renderedOutputBufferCount" to c.renderedOutputBufferCount,
            "skippedOutputBufferCount" to c.skippedOutputBufferCount,
            "droppedBufferCount" to c.droppedBufferCount,
            "droppedInputBufferCount" to c.droppedInputBufferCount,
            "maxConsecutiveDroppedBufferCount" to c.maxConsecutiveDroppedBufferCount,
            "droppedToKeyframeCount" to c.droppedToKeyframeCount,
        )
    }
}

package com.nuvio.tv.xr.theater

import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.media3.common.Format
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import com.nuvio.tv.ui.screens.player.NuvioMpvSurfaceView
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.xr.player.PlayerSessionBroker
import com.nuvio.tv.xr.video.Media3VideoColor
import com.nuvio.xr.runtime.EyePairTagger
import com.nuvio.xr.runtime.EyeTagRing
import com.nuvio.xr.runtime.LatchPacer
import com.nuvio.xr.runtime.RefreshRateMatcher
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The session player's video on the theater screen (P2.6b; ARCHITECTURE-handoff.md §2.2, D70). Implements the broker's
 * [PlayerSessionBroker.ImmersiveVideo]: [attach] moves the player's output onto the theater's video texture, [detach]
 * moves it back to the 2D `PlayerView`. Only public player API and upstream's own surface callbacks are used (no hook).
 *
 * - ExoPlayer: `setVideoSurface(texture)` (this also unregisters PlayerView's SurfaceView callback); a frame-metadata
 *   listener (upstream sets none) feeds [RefreshRateMatcher] and the texture's colour info; `onVideoSizeChanged`
 *   letterboxes the picture into the screen ([onAspect]). Detach clears the listener and the texture surface, then
 *   re-binds PlayerView's own surface view (ExoPlayer attaches when the window's surface is created).
 * - A new ExoPlayer instance while attached (source switch, retry, fallback, engine failover) is picked up on the
 *   player's next `uiState` change.
 * - The output is re-asserted whenever something else takes it while attached (P2.6c, M1): the window can stay RESUMED
 *   behind the theater and recompose, and upstream's PlayerView of a new instance then binds its own surface view.
 *   Detected by ExoPlayer's `onSurfaceSizeChanged` (and `onRenderedFirstFrame` off the texture); [TheaterOutputGuard].
 * - mpv (dragons, D4; best effort): once the window's surface is gone, upstream's `surfaceCreated` / `surfaceChanged` /
 *   `surfaceDestroyed` of the mpv view are called with a holder of the texture surface. On failure the screen stays the
 *   placeholder (audio plays) and a warning is logged.
 * - Stereo detection (P3.2b, [detection]): re-run on every `uiState` emission (new instance, new stream) and on
 *   ExoPlayer's `onVideoInputFormatChanged` (track switch); it only acts when its inputs changed.
 * - Gap evidence: first frame on the texture after [attach], and first frame on the 2D surface after [detach].
 *
 * The texture is created with the theater (before the session shows) so it is ready when the broker attaches.
 * Main thread only; the frame-metadata listener runs on the playback thread.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class TheaterVideo(
    context: android.content.Context,
    private val session: XrImmersiveSession,
    private val onAspect: (aspect: Float, widthPx: Int, heightPx: Int) -> Unit,
    private val onTextureReady: (XrExternalTexture) -> Unit,
    private val detection: TheaterStereoDetection,
) : PlayerSessionBroker.ImmersiveVideo {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val refresh = RefreshRateMatcher(session)
    private var closed = false
    private var texture: XrExternalTexture? = null
    private var viewModel: PlayerViewModel? = null
    /** The attached player (HF15: the theater's subtitles follow it). */
    val sessionViewModel: PlayerViewModel? get() = viewModel
    private var watch: Job? = null
    private var exo: ExoPlayer? = null
    /** HF17: measures how playback keeps up, and what the viewer is told when it does not. */
    private var meter: TheaterPlaybackMeter? = null
    private val notice = TheaterNotice(context, session)
    private var mpv: NuvioMpvSurfaceView? = null
    private var mpvHolder: TextureHolder? = null
    private var mpvWaits = 0
    private var attachedAtMs = 0L
    private val mpvRetry = Runnable { bind() }
    private val outputGuard = TheaterOutputGuard()
    private val reassert = Runnable { reassertTexture() }
    private val retrySuppressed = Runnable { reassertTexture() }

    private var mvFrames = 0L

    /** HF12: numbers the source pictures so the texture only shows left and right frames of the same one together. */
    private val eyePairs = EyePairTagger()

    /** HF22: frames released with an earlier time than the one before (not a seek): the decoder put them out in a wrong order. */
    @Volatile private var backwards = 0L
    @Volatile private var lastReleasedUs = Long.MIN_VALUE

    /** P4.5h: the disc's subtitle depth values of the clip on the screen, and when its last picture was due. */
    @Volatile var subtitleOffsets: com.nuvio.xr.bitstream.h264.OffsetTimeline? = null
        private set
    @Volatile private var lastReleaseNs = 0L

    /** The time of the picture that shows now. */
    fun shownTimeUs(): Long = SubtitleDepth.shownTimeUs(lastReleasedUs, lastReleaseNs, System.nanoTime())

    /** P2.7: libass's own frame-metadata listener (one slot per player), forwarded while attached and restored. */
    @Volatile private var assFrameListener: VideoFrameMetadataListener? = null

    private val metadata = VideoFrameMetadataListener { presentationTimeUs, releaseTimeNs, format, mediaFormat ->
        assFrameListener?.let { l ->
            runCatching { l.onVideoFrameAboutToBeRendered(presentationTimeUs, releaseTimeNs, format, mediaFormat) }
        }
        if (presentationTimeUs < lastReleasedUs && lastReleasedUs - presentationTimeUs < MAX_REORDER_US) backwards++
        lastReleasedUs = presentationTimeUs
        lastReleaseNs = releaseTimeNs
        subtitleOffsets = com.nuvio.tv.xr.mvstereo.MvSubtitleOffsets.from(format)
        // P4.3: a rewritten MV-HEVC / MVC track alternates eye frames; tag each by its time's parity (MV3) and match
        // the display to the input rate, not the doubled one.
        val mv = com.nuvio.tv.xr.mvstereo.MvStereoInfo.from(format)
        if (mv != null) {
            val pairFps = mv.inputFrameRate.takeIf { it > 0f } ?: format.frameRate.takeIf { it > 0f }?.div(2f)
            val baseEye = if (mv.baseIsLeft) EyeTagRing.LEFT else EyeTagRing.RIGHT
            val eye = com.nuvio.tv.xr.mvstereo.MvStereoTiming.eyeOf(presentationTimeUs)
            tagEye(presentationTimeUs, releaseTimeNs, com.nuvio.tv.xr.mvstereo.MvBaseOnly.tagFor(eye, baseEye),
                com.nuvio.tv.xr.mvstereo.MvBaseOnly.tagFor(baseEye, baseEye), pairFps, mv.codec.toString())
        } else if (com.nuvio.tv.xr.mvstereo.NativeFrameSequential.active && format.frameRate > 0f) {
            // HF9: the file itself alternates eye frames; tag by frame-index parity, display at the film rate.
            tagEye(presentationTimeUs, releaseTimeNs,
                com.nuvio.tv.xr.mvstereo.NativeFrameSequential.eyeOf(presentationTimeUs, format.frameRate),
                EyeTagRing.LEFT, format.frameRate / 2f, "native")
        } else {
            refresh.onContentFps(format.frameRate.takeIf { it > 0f })
            texture?.pictureFps = format.frameRate.coerceAtLeast(0f)
        }
        val tex = texture ?: return@VideoFrameMetadataListener
        // HF10: the Dolby Vision stage already drew SDR; the format still says PQ.
        val color = Media3VideoColor.ofFrame(format, com.nuvio.tv.xr.dovi.DoviVideoStage.converting)
        if (color != tex.videoColor) tex.videoColor = color
    }

    /** Playback thread, right before the frame is released: its eye and source picture, for the render thread. */
    private fun tagEye(presentationTimeUs: Long, releaseTimeNs: Long, eye: Int, leadEye: Int, pairFps: Float?, source: String) {
        refresh.onContentFps(pairFps)
        val tex = texture ?: return
        tex.pairLeadEye = leadEye
        tex.pictureFps = pairFps ?: 0f
        tex.eyeTags.put(releaseTimeNs, eye, eyePairs.pairOf(presentationTimeUs, eye, leadEye, pairFps ?: 0f))
        // Eye pairing evidence for device checks (MV7); the counters are written by the render thread.
        if (++mvFrames % MV_STATS_EVERY == 0L) {
            XrLog.i(COMPONENT, "mvstereo eye stats", "eyeFrames" to mvFrames, "codec" to source, "latch" to tex.latchStats())
        }
    }

    private val analytics = object : AnalyticsListener {
        override fun onVideoSizeChanged(eventTime: AnalyticsListener.EventTime, videoSize: VideoSize) = applySize(videoSize)

        override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
            if (exo != null) detection.refresh(format)
            noticeUnsupported3d(format)
        }

        // BL27: the libass listener can change with the tracks, not only with the player.
        override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: androidx.media3.common.Tracks) {
            exo?.let { assFrameListener = XrAssLink.handler(it)?.let(XrAssLink::frameListener) }
        }

        // HF17: the next film starts in 3D again.
        override fun onMediaItemTransition(eventTime: AnalyticsListener.EventTime, mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            if (!com.nuvio.tv.xr.mvstereo.MvBaseOnly.active) return
            com.nuvio.tv.xr.mvstereo.MvBaseOnly.active = false
            if (exo != null) detection.recheck()
        }

        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            val onTexture = output === texture?.surface
            if (onTexture) {
                XrLog.i(COMPONENT, "handoff video: first theater frame", "msAfterAttach" to (SystemClock.elapsedRealtime() - attachedAtMs),
                    "player" to System.identityHashCode(exo))
                noticeUnsupported3d(exo?.videoFormat)
            }
            if (exo == null) return
            if (outputGuard.onFirstFrame(onTexture, SystemClock.elapsedRealtime())) {
                requestReassert("first frame on ${output.javaClass.simpleName}")
            } else {
                retrySuppressedLater()
            }
        }

        // M1: any output change shows up here; only our setVideoSurface(texture) reports LENGTH_UNSET x LENGTH_UNSET.
        override fun onSurfaceSizeChanged(eventTime: AnalyticsListener.EventTime, width: Int, height: Int) {
            if (exo == null) return
            // Upstream's clearVideoSurface() before release() reports a surface change of an instance that is gone.
            if (viewModel?.exoPlayer !== exo) {
                XrLog.i(COMPONENT, "handoff video: instance released", "surface" to "${width}x$height",
                    "player" to System.identityHashCode(exo))
                return
            }
            if (outputGuard.onSurfaceSize(width, height, SystemClock.elapsedRealtime())) {
                requestReassert("surface ${width}x$height")
            } else {
                retrySuppressedLater()
            }
        }
    }

    init {
        session.createExternalTexture(DEFAULT_W, DEFAULT_H) { tex ->
            if (closed) {
                session.releaseExternalTexture(tex)
                return@createExternalTexture
            }
            tex.pacing = LatchPacer.Pacing.VIDEO
            texture = tex
            XrLog.i(COMPONENT, "handoff video: texture ready", "id" to tex.id)
            onTextureReady(tex)
            bind()
        }
    }

    override fun attach(viewModel: PlayerViewModel) {
        if (closed) return
        this.viewModel = viewModel
        detection.attach(viewModel)
        attachedAtMs = SystemClock.elapsedRealtime()
        mpvWaits = 0
        XrLog.i(COMPONENT, "handoff video: attach", "textureReady" to (texture != null))
        watch?.cancel()
        // A new player instance (or an engine switch) shows up as a uiState change: re-check on every emission.
        watch = scope.launch { viewModel.uiState.collect { bind() } }
        bind()
    }

    override fun detach(viewModel: PlayerViewModel) {
        if (this.viewModel !== viewModel) return
        watch?.cancel()
        watch = null
        main.removeCallbacks(mpvRetry)
        main.removeCallbacks(reassert)
        main.removeCallbacks(retrySuppressed)
        unbindExo(restoreWindow = true)
        unbindMpv()
        detection.detach()
        this.viewModel = null
        XrLog.i(COMPONENT, "handoff video: detached")
    }

    /** Theater closing: detach (restores the 2D output if the broker did not already), then free the texture. */
    fun close() {
        if (closed) return
        viewModel?.let(::detach)
        closed = true
        scope.cancel()
        texture?.let {
            // Not when the next theater has set its own already.
            if (com.nuvio.tv.xr.dovi.DoviGlStage.theaterSurface === it.surface) com.nuvio.tv.xr.dovi.DoviGlStage.theaterSurface = null
            session.releaseExternalTexture(it)
        }
        texture = null
    }

    /** Points the output at the current player of the attached ViewModel (idempotent). */
    private fun bind() {
        val vm = viewModel ?: return
        val tex = texture ?: return
        if (closed) return
        val current = vm.exoPlayer
        if (current !== exo) {
            unbindExo(restoreWindow = false)
            if (current != null) bindExo(current, tex)
        }
        if (current == null) bindMpv(vm, tex) else unbindMpv()
        detection.refresh()
    }

    private fun bindExo(player: ExoPlayer, tex: XrExternalTexture) {
        exo = player
        com.nuvio.tv.xr.mvstereo.MvStereoWindowFilter.theaterBound = true  // HF8: both views go to the theater
        outputGuard.reset()
        assFrameListener = XrAssLink.handler(player)?.let(XrAssLink::frameListener)
        runCatching {
            tex.surfaceTexture.setDefaultBufferSize(GL_W, GL_H)  // HF10: only used by GL producers (DoviGlStage)
            if (!XrRuntime.keepQueuedFrames(tex.surface)) XrLog.w(COMPONENT, "handoff video: no dequeue timeout on the theater's queue")
            com.nuvio.tv.xr.dovi.DoviGlStage.theaterSurface = tex.surface  // D128
            player.setVideoFrameMetadataListener(metadata)
            com.nuvio.tv.xr.mvstereo.LatePairs.seekListener = tex.eyeTags::breakPair  // BL18
            player.addAnalyticsListener(analytics)
            // BL32: 3D layout, size, then surface. Otherwise the first display frame can get a 2D layer of the full 4K size
            // (135 MB) that is thrown away at once, and the decoder drops pictures while it is made.
            detection.refresh()
            applySize(player.videoSize)
            viewModel?.let(PlayerSessionBroker::keepPaused)
            player.setVideoSurface(tex.surface)
            meter = TheaterPlaybackMeter(player, visible = { session.state.isVisible }, pictures = {
                tex.pictureSpeed = player.playbackParameters.speed
                PictureTotals(tex.pictureChanges, tex.unevenPictures, tex.lostPictures, backwards)
            }, onOverload = ::playBaseViewOnly) {
                notice.showStreamSlow()  // HF23
            }
        }.onFailure { XrLog.w(COMPONENT, "handoff video: ExoPlayer attach failed", throwable = it) }
        XrLog.i(COMPONENT, "handoff video: ExoPlayer on the theater", "player" to System.identityHashCode(player),
            "positionMs" to player.currentPosition, "playWhenReady" to player.playWhenReady)
    }

    /** Posted (never inside ExoPlayer's listener dispatch); a burst of reports re-asserts once. */
    private fun requestReassert(why: String) {
        XrLog.i(COMPONENT, "handoff video: output taken while on the theater", "why" to why,
            "player" to System.identityHashCode(exo), "reasserts" to outputGuard.reasserts)
        main.removeCallbacks(reassert)
        main.post(reassert)
    }

    /** The guard capped a re-assert: warn once and retry once after its window, so the takeover is not left in place. */
    private fun retrySuppressedLater() {
        if (!outputGuard.takeSuppressionNotice()) return
        XrLog.w(COMPONENT, "handoff video: re-assert suppressed (output ping-pong?), retrying once",
            "retryMs" to outputGuard.windowMs, "suppressed" to outputGuard.suppressed)
        main.removeCallbacks(retrySuppressed)
        main.postDelayed(retrySuppressed, outputGuard.windowMs)
    }

    /** M1: puts the texture back as the output of the current instance (also unregisters the other view's callback). */
    private fun reassertTexture() {
        val player = exo ?: return
        val tex = texture ?: return
        if (closed) return
        if (viewModel?.exoPlayer !== player) return bind()  // a newer instance: bind it (its uiState may not have emitted)
        viewModel?.let(PlayerSessionBroker::keepPaused)
        runCatching { player.setVideoSurface(tex.surface) }
            .onFailure { XrLog.w(COMPONENT, "handoff video: re-assert failed", throwable = it) }
        if (!XrRuntime.keepQueuedFrames(tex.surface)) XrLog.w(COMPONENT, "handoff video: no dequeue timeout on the theater's queue")  // D128
        XrLog.i(COMPONENT, "handoff video: ExoPlayer back on the theater", "player" to System.identityHashCode(player),
            "reasserts" to outputGuard.reasserts, "suppressed" to outputGuard.suppressed)
    }

    /** [restoreWindow]: give the output back to the 2D PlayerView (detach); false when the instance was replaced. */
    private fun unbindExo(restoreWindow: Boolean) {
        val player = exo ?: return
        exo = null
        com.nuvio.tv.xr.mvstereo.LatePairs.seekListener = null
        subtitleOffsets = null
        meter?.close()
        meter = null
        notice.clear()
        com.nuvio.tv.xr.mvstereo.MvBaseOnly.active = false
        com.nuvio.tv.xr.mvstereo.MvStereoWindowFilter.theaterBound = false  // HF8: the 2D window shows the base view
        main.removeCallbacks(reassert)
        main.removeCallbacks(retrySuppressed)
        if (restoreWindow) viewModel?.let(PlayerSessionBroker::keepPaused)
        val tex = texture
        runCatching {
            player.clearVideoFrameMetadataListener(metadata)
            player.removeAnalyticsListener(analytics)
            if (tex != null) player.clearVideoSurface(tex.surface)
        }.onFailure { XrLog.w(COMPONENT, "handoff video: ExoPlayer detach failed", throwable = it) }
        // P2.7: give libass its listener back (the slot was ours), so 2D keeps frame-accurate subtitle timing.
        assFrameListener?.let { l -> runCatching { player.setVideoFrameMetadataListener(l) } }
        assFrameListener = null
        if (!restoreWindow) return
        // Upstream's PlayerView binds its surface view only when its player changes, so re-bind it here. A PlayerView of
        // another player instance is rebound by its own composition when the window resumes.
        val view = viewModel?.controller?.exoPlayerView?.takeIf { it.player === player }?.videoSurfaceView
        val restored = runCatching {
            when (view) {
                is SurfaceView -> player.setVideoSurfaceView(view).let { "SurfaceView" }
                is TextureView -> player.setVideoTextureView(view).let { "TextureView" }
                else -> "none (${view?.javaClass?.simpleName})"
            }
        }.getOrElse { "failed: ${it.message}" }
        WindowFirstFrame.watch(player)
        XrLog.i(COMPONENT, "handoff video: ExoPlayer back to the window", "player" to System.identityHashCode(player),
            "surface" to restored, "positionMs" to player.currentPosition, "playWhenReady" to player.playWhenReady)
    }

    private var noticed3d: Pair<Any?, Unsupported3d>? = null

    /** P4.4: a recognised 3D film whose second view cannot be used plays in 2D; say why, once per film. */
    private fun noticeUnsupported3d(format: Format?) {
        if (exo == null || format == null || com.nuvio.tv.xr.mvstereo.MvStereoInfo.from(format) != null) return
        val why = Unsupported3d.of(com.nuvio.tv.xr.mvstereo.MvFallback.reason(format)) ?: return
        val key = exo?.currentMediaItem?.localConfiguration?.uri to why
        if (key == noticed3d) return
        noticed3d = key
        XrLog.i(COMPONENT, "3D not supported, base view in 2D", "why" to why)
        notice.showUnsupported3d(why)
    }

    /** HF17: the decoder has been too slow for this film's 3D picture: smooth 2D until the film is opened again. */
    private fun playBaseViewOnly() {
        val mv = com.nuvio.tv.xr.mvstereo.MvStereoInfo.from(exo?.videoFormat)
        if (mv?.codec != com.nuvio.tv.xr.mvstereo.MvCodec.MV_HEVC || com.nuvio.tv.xr.mvstereo.MvBaseOnly.active) return
        com.nuvio.tv.xr.mvstereo.MvBaseOnly.active = true
        XrLog.w(COMPONENT, "3D off: the decoder cannot keep up with both views", "video" to exo?.videoFormat?.run { "${width}x$height" })
        detection.recheck()
        notice.show(com.nuvio.tv.R.string.xr_notice_3d_too_heavy)
    }

    private var noticedLarge: Any? = null

    /** BL54: a very large VR video may exhaust the headset's memory; say so, once per film. */
    fun noticeVeryLargeVr(width: Int, height: Int) {
        val uri = exo?.currentMediaItem?.localConfiguration?.uri ?: return
        if (uri == noticedLarge || !com.nuvio.xr.runtime.math.VrProjectionMath.veryLarge(width, height)) return
        noticedLarge = uri
        XrLog.i(COMPONENT, "very large VR video", "video" to "${width}x$height")
        notice.show(com.nuvio.tv.R.string.xr_notice_vr_large)
    }

    /** Where the notices go. */
    fun setRig(rig: com.nuvio.xr.runtime.math.ScreenRig) = notice.setRig(rig)

    /** [TheaterNotice.setShift]. */
    fun setNoticeShift(eyeShiftM: Float) = notice.setShift(eyeShiftM)

    /** P5.2: [TheaterNotice.vrRig]. */
    fun setVrNoticeRig(rig: () -> com.nuvio.xr.runtime.math.ScreenRig?) { notice.vrRig = rig }

    private fun applySize(size: VideoSize) {
        if (size.width <= 0 || size.height <= 0) return
        onAspect(size.width * size.pixelWidthHeightRatio / size.height, size.width, size.height)
    }

    // --- mpv (dragons, best effort) ---

    private fun bindMpv(vm: PlayerViewModel, tex: XrExternalTexture) {
        val view = vm.controller.mpvView
        if (view === mpv) return
        unbindMpv()
        view ?: return
        // The window's surfaceDestroyed would detach us: wait until the window has stopped (its surface is gone).
        if (view.holder.surface?.isValid == true) {
            if (mpvWaits++ == 0) XrLog.i(COMPONENT, "handoff video: mpv waits for the window surface to go")
            main.removeCallbacks(mpvRetry)
            if (mpvWaits < MPV_MAX_WAITS) main.postDelayed(mpvRetry, MPV_WAIT_MS)
            else XrLog.w(COMPONENT, "handoff video: mpv window surface still alive; theater keeps the placeholder")
            return
        }
        val holder = TextureHolder(tex.surface, DEFAULT_W, DEFAULT_H)
        val ok = runCatching {
            view.surfaceCreated(holder)
            view.surfaceChanged(holder, PixelFormat.RGBA_8888, DEFAULT_W, DEFAULT_H)
        }
        if (ok.isFailure) {
            XrLog.w(COMPONENT, "handoff video: mpv attach failed; placeholder stays", throwable = ok.exceptionOrNull())
            runCatching { view.surfaceDestroyed(holder) }
            return
        }
        mpv = view
        mpvHolder = holder
        onAspect(DEFAULT_W.toFloat() / DEFAULT_H, DEFAULT_W, DEFAULT_H)  // mpv letterboxes into the surface itself
        XrLog.i(COMPONENT, "handoff video: mpv on the theater (dragons)")
        main.postDelayed({
            if (mpv === view) {
                val fps = runCatching { view.mpv.getPropertyDouble("container-fps") }.getOrNull()
                XrLog.i(COMPONENT, "handoff video: mpv container-fps", "fps" to fps)
                refresh.onContentFps(fps?.toFloat())
            }
        }, MPV_FPS_DELAY_MS)
    }

    private fun unbindMpv() {
        val view = mpv ?: return
        val holder = mpvHolder
        mpv = null
        mpvHolder = null
        if (holder != null) runCatching { view.surfaceDestroyed(holder) }
            .onFailure { XrLog.w(COMPONENT, "handoff video: mpv detach failed", throwable = it) }
        XrLog.i(COMPONENT, "handoff video: mpv back to the window")
    }

    /** A [SurfaceHolder] over the texture surface, for the mpv view's own surface callbacks (no canvas). */
    private class TextureHolder(private val target: Surface, private val w: Int, private val h: Int) : SurfaceHolder {
        override fun getSurface(): Surface = target
        override fun getSurfaceFrame(): Rect = Rect(0, 0, w, h)
        override fun isCreating(): Boolean = false
        override fun addCallback(callback: SurfaceHolder.Callback?) = Unit
        override fun removeCallback(callback: SurfaceHolder.Callback?) = Unit
        @Deprecated("SurfaceHolder.setType is deprecated") override fun setType(type: Int) = Unit
        override fun setFixedSize(width: Int, height: Int) = Unit
        override fun setSizeFromLayout() = Unit
        override fun setFormat(format: Int) = Unit
        override fun setKeepScreenOn(screenOn: Boolean) = Unit
        override fun lockCanvas(): Canvas? = null
        override fun lockCanvas(dirty: Rect?): Canvas? = null
        override fun unlockCanvasAndPost(canvas: Canvas) = Unit
    }

    /** Logs the first frame on the 2D surface after a detach (gap evidence); removes itself, at the latest after 10 s. */
    private object WindowFirstFrame {
        fun watch(player: ExoPlayer) {
            val detachedAt = SystemClock.elapsedRealtime()
            val handler = Handler(Looper.getMainLooper())
            lateinit var listener: AnalyticsListener
            val stop = Runnable { runCatching { player.removeAnalyticsListener(listener) } }
            listener = object : AnalyticsListener {
                override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                    XrLog.i(COMPONENT, "handoff video: first window frame", "msAfterDetach" to (SystemClock.elapsedRealtime() - detachedAt),
                        "player" to System.identityHashCode(player))
                    handler.removeCallbacks(stop)
                    handler.post(stop)
                }
            }
            player.addAnalyticsListener(listener)
            handler.postDelayed(stop, 10_000L)
        }
    }

    private companion object {
        const val COMPONENT = "theater"
        const val DEFAULT_W = 1920
        const val DEFAULT_H = 1080
        const val GL_W = 2560
        const val GL_H = 1440
        const val MPV_WAIT_MS = 100L
        const val MPV_MAX_WAITS = 50
        const val MPV_FPS_DELAY_MS = 1_500L
        const val MV_STATS_EVERY = 480L
        const val MAX_REORDER_US = 500_000L
    }
}

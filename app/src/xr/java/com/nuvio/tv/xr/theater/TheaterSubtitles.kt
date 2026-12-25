package com.nuvio.tv.xr.theater

import android.view.Choreographer
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.nuvio.tv.data.local.LibassRenderMode
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.ui.screens.player.SUBTITLE_BASE_TEXT_SP
import com.nuvio.tv.ui.screens.player.StyledSubtitleOverlay
import com.nuvio.tv.ui.screens.player.PlayerSubtitleUtils
import com.nuvio.tv.ui.screens.player.isSidecarAddonSubtitleActive
import com.nuvio.tv.ui.screens.player.usesStyledRenderer
import com.nuvio.tv.xr.XrAppLanguage
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import com.nuvio.xr.bitstream.h264.OffsetTimeline
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.math.DepthRange
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.RigSurface
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.UvRect
import com.nuvio.xr.runtime.panel.PanelLayout
import com.nuvio.xr.runtime.panel.XrPanel

/**
 * P2.7 theater subtitle layer (ARCHITECTURE-render-subtitles.md SU-1..SU-6; D85): a transparent panel the size of
 * the controls panel ([PanelLayout] of the screen aspect at the 2D window's height), drawn as a mono compositor layer
 * (both eyes, so frame-packed / MV 3D shows it once per eye at the screen plane) on the screen rig over the whole
 * screen rect, between the video and the controls ([SUBTITLE_Z]). It follows the screen's size, tilt and curve
 * because it uses the same rig surface ([setGeometry]).
 *
 * Panel content (bottom to top):
 * 1. libass OVERLAY mode: [TheaterAssOverlay] (upstream's `AssSubtitleSurfaceView` on the same handler, positioned on
 *    the displayed video rect). VIDEO_EFFECT mode needs nothing: libass draws into the video frames.
 * 2. Native Media3 cues: [TheaterCueView], the theater's own `SubtitleView`, fed by [TheaterCueFeed] from the player
 *    and the sidecar list (HF15). Nothing is read from the 2D window's views except their size.
 * 3. Styled renderer cues: upstream's [StyledSubtitleOverlay] composed again on the controller's styled cue flow.
 *
 * All three follow [sessionViewModel], the player whose video is on the screen. A per-frame tick (Choreographer, only
 * while [setActive]) follows its current ExoPlayer, polls the cues, keeps the libass takeover and the layer visibility.
 * Main thread only. No upstream change (reads upstream internals of the
 * same module, listed in UPSTREAM_HOOKS.md "Upstream inputs reused in place").
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class TheaterSubtitles(
    private val activity: ComponentActivity,
    private val session: XrImmersiveSession,
    /** P4.5h: the depth values of the 3D disc's clip on the screen (null = none), and the time of the picture shown. */
    private val discOffsets: () -> OffsetTimeline? = { null },
    private val shownTimeUs: () -> Long = { 0L },
    /** Whether the disc sets the depth of the selected subtitles now; called on changes. */
    private val onDiscDepth: (Boolean) -> Unit = {},
    /** The player whose video the theater shows (null = none yet). */
    private val sessionViewModel: () -> PlayerViewModel?,
) {
    private var layout: PanelLayout? = null
    private var texture: XrExternalTexture? = null
    private var panel: XrPanel? = null
    private var cueView: TheaterCueView? = null
    private val feed = TheaterCueFeed()
    private var viewModel by mutableStateOf<PlayerViewModel?>(null)
    private var liftPx by mutableFloatStateOf(0f)
    private var compose: ComposeView? = null
    private var ass: TheaterAssOverlay? = null
    private var surface: RigSurface? = null
    private var videoRect = UvRect.FULL
    private var packing = StereoPacking.MONO
    private var eyeAspect = 0f
    private var videoW = 0
    private var videoH = 0
    /** SU-9: the user's depth and the one that applies now, as [XrQuad.eyeShiftM]. */
    private var userShiftM = 0f
    private var shiftM = 0f
    /** P7.8: the 3D film itself is this much nearer ([FilmPosition]); its subtitles keep their depth relative to it. */
    private var filmShiftM = 0f
    /** P3.6: how the 3D film's depth is stretched or flattened (null = as filmed); the subtitles follow. */
    private var depthRange: DepthRange? = null
    private val discDepth = DiscSubtitleDepth()
    private var started = false
    private var closed = false
    private var active = false
    private var producerAttached = true
    @Volatile private var firstFrame = false
    private var layerVisible = false
    private var layerPushed = false
    private var ticking = false

    private val tick = Choreographer.FrameCallback { onTick() }

    /** Creates the panel texture (once); [layout] is the controls panel's. */
    fun start(layout: PanelLayout) {
        if (started || closed) return
        started = true
        this.layout = layout
        session.createExternalTexture(layout.widthPx, layout.heightPx) { onTextureReady(it, layout) }
    }

    /**
     * Where the screen is and what it shows: the rig surface of the whole screen rect, the displayed video rect
     * (screen UV; one eye's rect for frame-packed 3D), its packing / eye aspect and the decoded size.
     */
    fun setGeometry(surface: RigSurface, videoRect: UvRect, packing: StereoPacking, eyeAspect: Float, videoW: Int,
                    videoH: Int, filmShiftM: Float = 0f) {
        if (closed) return
        this.filmShiftM = filmShiftM
        this.surface = surface
        this.videoRect = videoRect
        this.packing = packing
        this.eyeAspect = eyeAspect
        this.videoW = videoW
        this.videoH = videoH
        applyAssGeometry()
        pushLayer(force = true)
    }

    /** P3.6. Live, at the next tick. */
    fun setDepthRange(range: DepthRange?) {
        depthRange = range
    }

    /** BL21: the user's subtitle depth, for a screen [distanceM] away. Live, at the next tick. */
    fun setUserDepth(depthM: Float, distanceM: Float) {
        userShiftM = SubtitleDepth.shiftForDepth(depthM, distanceM)
    }

    /** Session shows frames (VISIBLE / FOCUSED) and the theater is not leaving. */
    fun setActive(value: Boolean) {
        if (closed || active == value) return
        active = value
        applyActive()
    }

    fun setProducerAttached(attached: Boolean) {
        if (closed) return
        producerAttached = attached
        panel?.setProducerAttached(attached)
        pushLayer()
    }

    private fun onTextureReady(tex: XrExternalTexture, layout: PanelLayout) {
        if (closed) {
            session.releaseExternalTexture(tex)
            return
        }
        texture = tex
        val p = runCatching {
            XrPanel(activity, tex, layout.widthPx, layout.heightPx, layout.densityDpi, transparent = true)
        }.getOrElse {
            XrLog.e(COMPONENT, "subtitle panel creation failed", throwable = it)
            session.releaseExternalTexture(tex)
            texture = null
            return
        }
        panel = p
        // Display only: never take key focus or touches from the activity / controls panel.
        p.presentation.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        tex.onFrameAvailable = {
            tex.onFrameAvailable = null
            firstFrame = true
        }
        val ctx = XrAppLanguage.strings(p.presentation.context)
        val root = FrameLayout(ctx).apply {
            // Cues and libass are placed in pixels from the left: a right-to-left language must not mirror them.
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setViewTreeLifecycleOwner(activity)
            setViewTreeViewModelStoreOwner(activity)
            setViewTreeSavedStateRegistryOwner(activity)
        }
        val assContainer = FrameLayout(ctx)
        val cues = TheaterCueView(ctx)
        val composeView = ComposeView(ctx)
        val match = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        root.addView(assContainer, match)
        root.addView(cues, FrameLayout.LayoutParams(match))
        root.addView(composeView, FrameLayout.LayoutParams(match))
        cueView = cues
        compose = composeView
        ass = TheaterAssOverlay(assContainer) { viewModel?.controller?.exoPlayerView }
        applyAssGeometry()
        p.show(root)
        p.setProducerAttached(producerAttached)
        XrLog.i(COMPONENT, "subtitle panel", "size" to "${layout.widthPx}x${layout.heightPx}", "dpi" to layout.densityDpi)
        applyActive()
    }

    private fun applyActive() {
        val view = compose ?: return
        if (active && !closed) {
            val heightPx = layout?.heightPx ?: 0
            view.setContent { viewModel?.let { StyledLayer(it, heightPx, liftPx) } }
            if (!ticking) {
                ticking = true
                Choreographer.getInstance().postFrameCallback(tick)
            }
        } else {
            if (ticking) {
                ticking = false
                Choreographer.getInstance().removeFrameCallback(tick)
            }
            view.disposeComposition()
            feed.release()
            cueView?.show(emptyList())
            ass?.release()
            pushLayer()
        }
    }

    private fun onTick() {
        if (!ticking || closed) return
        val vm = sessionViewModel()
        if (vm !== viewModel) viewModel = vm
        val ui = vm?.uiState?.value
        val player = vm?.exoPlayer
        val l = layout
        val v = cueView
        if (v != null && l != null) {
            val polled = feed.poll(vm?.controller, player, SystemClock.elapsedRealtime())
            // 2D hides subtitles while its post-play recommendation shows.
            val cues = if (vm?.postPlayRecommendationUiState?.value?.isVisible == true) emptyList() else polled
            if (vm != null && ui != null) {
                val lift = if (XrPlayerControlsLink.controlsVisible(ui)) CONTROLS_LIFT_DP * l.densityDpi / 160f else 0f
                if (lift != liftPx) liftPx = lift
                val window = vm.controller.exoPlayerView?.subtitleView
                val video = TheaterSubtitlePlacement.videoRectPx(videoRect, l.widthPx, l.heightPx)
                val rect = TheaterSubtitlePlacement.cueRectPx(window?.width ?: 0, window?.height ?: 0, l.widthPx, l.heightPx,
                    video, bitmap = cues.any { it.bitmap != null })
                v.configure(rect, ui.effectiveSubtitleStyle,
                    PlayerSubtitleUtils.isAssOrSsaSelected(player?.currentTracks, vm.controller.activeSidecarSubtitleKey,
                        hasExternalLibassTrack = vm.controller.activeLibassExternalSubtitleKey != null), lift)
            }
            if (v.show(cues) && cues.isNotEmpty()) watchdog.onCue(texture?.framesShown ?: 0L, SystemClock.elapsedRealtime())
        }
        ass?.update(player, wanted = ui != null && wantsAssOverlay(ui) &&
            vm?.postPlayRecommendationUiState?.value?.isVisible != true)
        updateDepth(vm, ui)
        pushLayer()
        checkPanel()
        checkLayer()
        if (vm != null && ui != null) logSource(vm, ui)
        Choreographer.getInstance().postFrameCallback(tick)
    }

    private var knownTracks: Tracks? = null
    private var pgsTrack: String? = null
    private var discInUse = false

    /** P4.5h, BL21: the disc's own depth for its PGS track in 3D, else the user's setting. */
    private fun updateDepth(vm: PlayerViewModel?, ui: PlayerUiState?) {
        val tracks = vm?.exoPlayer?.currentTracks
        if (tracks !== knownTracks) {
            knownTracks = tracks
            pgsTrack = tracks?.let(::selectedPgsTrack)
        }
        val embedded = pgsTrack.takeIf { ui != null && ui.selectedAddonSubtitle == null }
        val offsets = discOffsets()
        val timeUs = shownTimeUs()
        val px = discDepth.update(offsets, timeUs, embedded, packing == StereoPacking.FRAME_SEQUENTIAL)
        if (discDepth.inUse != discInUse) {
            discInUse = discDepth.inUse
            onDiscDepth(discInUse)
        }
        val filmWidthM = videoRect.width * (surface?.width ?: 0f)
        val asFilmed = if (px != null) SubtitleDepth.shiftForOffset(px, videoW, filmWidthM) else userShiftM
        val next = DepthStrength.subtitleShiftM(asFilmed, byDisc = px != null, depthRange, filmWidthM)
        if (next != shiftM) {
            shiftM = next
            if (layerVisible) pushLayer(force = true)
        }
        logDepth(offsets, embedded, px)
    }

    private var loggedDepth: Any? = null
    private var nextDepthLogMs = 0L
    private var minPx = Int.MAX_VALUE
    private var maxPx = Int.MIN_VALUE

    /** For a 3D stream with two views: what it says about subtitle depth and what is done with it; the values once a minute. */
    private fun logDepth(offsets: OffsetTimeline?, track: String?, px: Int?) {
        if (px != null) {
            minPx = minOf(minPx, px)
            maxPx = maxOf(maxPx, px)
        }
        if (offsets == null) return
        val now = SystemClock.elapsedRealtime()
        val key = listOf(System.identityHashCode(offsets), track, discDepth.state, discDepth.sequence)
        if (key != loggedDepth) {
            loggedDepth = key
            nextDepthLogMs = now + DEPTH_LOG_MS
            val pid = SubtitleDepth.pidOf(track)
            XrLog.i(COMPONENT, "disc subtitle depth", "state" to discDepth.state, "track" to pid?.let { "0x%x".format(it) }, "sequence" to discDepth.sequence,
                "sequencesFound" to offsets.sequences, "withValues" to (0 until offsets.sequences).filter(offsets::hasValues), "groups" to offsets.groupCount,
                "playlist" to (offsets.table?.entries?.joinToString(" ") { (p, o) -> "0x%x:%d%s".format(p, o.sequence, if (o.stereoPair) "+pair" else "") } ?: "no table"),
                "px" to px, "eyeShiftMm" to shiftM * 1_000f)
        } else if (px != null && now >= nextDepthLogMs) {
            nextDepthLogMs = now + SUMMARY_MS
            XrLog.i(COMPONENT, "disc subtitle depth values", "min" to minPx, "max" to maxPx, "now" to px, "eyeShiftMm" to shiftM * 1_000f)
            minPx = Int.MAX_VALUE
            maxPx = Int.MIN_VALUE
        }
    }

    private val watchdog = PanelFrameWatchdog()

    /** HF15: a cue was set but the panel brought no new frame to the texture: re-attach its output and say so. */
    private fun checkPanel() {
        val tex = texture ?: return
        if (!layerVisible || !watchdog.stalled(tex.framesShown, SystemClock.elapsedRealtime())) return
        XrLog.w(COMPONENT, "no panel frame after a cue; re-attaching the panel", "framesShown" to tex.framesShown,
            "stalls" to watchdog.stalls)
        panel?.setProducerAttached(false)
        panel?.setProducerAttached(true)
    }

    private val layerCheck = SubtitleLayerCheck(SUBTITLE_QUAD, TheaterQuad.SCREEN.id)
    private var nextLayerLookMs = 0L
    private var nextMissingLogMs = 0L
    private var submittedLogged = false
    private var layerState = "unknown"

    /**
     * HF16: once a second, asks the renderer whether the layer really reaches the compositor. Says so once per theater,
     * and if it does not, logs it and sets the layer again.
     */
    private fun checkLayer() {
        val now = SystemClock.elapsedRealtime()
        if (now < nextLayerLookMs) return
        nextLayerLookMs = now + LAYER_LOOK_MS
        if (!layerVisible || session.renderPath != XrImmersiveSession.RenderPath.COMPOSITOR_LAYERS) {
            layerCheck.reset()
            layerState = "unknown"
            return
        }
        val stats = session.layerStats()
        val own = stats.firstOrNull { it.id == SUBTITLE_QUAD }
        when (layerCheck.look(stats)) {
            SubtitleLayerCheck.Result.UNKNOWN -> return
            SubtitleLayerCheck.Result.SUBMITTED -> {
                layerState = "submitted frames=${own?.frames} copies=${own?.copies}"
                if (submittedLogged) return
                submittedLogged = true
                XrLog.i(COMPONENT, "subtitle layer submitted", "quad" to SUBTITLE_QUAD, "shape" to if (own?.cylinder == true) "cylinder" else "quad",
                    "swapchain" to "${own?.width}x${own?.height}", "widthM" to surface?.width, "heightM" to surface?.height,
                    "radiusM" to surface?.radius, "distanceM" to own?.distanceM, "frames" to own?.frames, "copies" to own?.copies)
            }
            SubtitleLayerCheck.Result.MISSING -> {
                layerState = "MISSING looks=${layerCheck.missing}"
                if (now >= nextMissingLogMs) {
                    nextMissingLogMs = now + MISSING_LOG_MS
                    XrLog.w(COMPONENT, "subtitle layer not submitted; setting it again", "quad" to SUBTITLE_QUAD,
                        "looks" to layerCheck.missing, "layers" to stats.filter { it.visible }.map { it.id })
                }
                pushLayer(force = true)
            }
        }
    }

    private var loggedSource: String? = null
    private var nextSummaryMs = 0L

    /**
     * One line when the subtitle source changes and one a minute: the path that draws it, cues set, panel frames shown
     * and the hidden 2D window's state, so a session log shows where subtitles stop. No subtitle text.
     */
    private fun logSource(vm: PlayerViewModel, ui: PlayerUiState) {
        val now = SystemClock.elapsedRealtime()
        val addon = ui.selectedAddonSubtitle
        val track = ui.subtitleTracks.firstOrNull { it.index == ui.selectedSubtitleTrackIndex }
        val source = when {
            addon != null && vm.controller.isSidecarAddonSubtitleActive() -> "addon sidecar ${languageForLog(addon.lang)}"
            addon != null -> "addon in media ${languageForLog(addon.lang)}"
            track != null -> "embedded ${track.codec} ${languageForLog(track.language)}"
            else -> "none"
        }
        if (source == loggedSource && now < nextSummaryMs) return
        loggedSource = source
        nextSummaryMs = now + SUMMARY_MS
        val pv = vm.controller.exoPlayerView
        XrLog.i(COMPONENT, "subtitle source", "source" to source, "positionMs" to vm.exoPlayer?.currentPosition,
            "tracks" to ui.subtitleTracks.size, "addonSubs" to ui.addonSubtitles.size, "cueVersion" to vm.controller.subtitleCueTracker.state.value.version,
            "cueChanges" to cueView?.changes, "cuesNow" to cueView?.cueCount, "styled" to ui.effectiveSubtitleStyle.usesStyledRenderer,
            "styledNow" to vm.controller.styledSubtitles.cues.value.blocks.size, "libassOverlay" to (ass?.active == true),
            "layerVisible" to layerVisible, "layer" to layerState, "panelFrames" to texture?.framesShown, "stalls" to watchdog.stalls, "packing" to packing,
            "window" to (pv?.context as? ComponentActivity)?.lifecycle?.currentState, "windowView" to "${pv?.subtitleView?.width}x${pv?.subtitleView?.height}",
            "windowPlayerCurrent" to (pv != null && pv.player === vm.exoPlayer), "controlsPlayerCurrent" to (XrPlayerControlsLink.current?.viewModel === vm))
    }

    private fun applyAssGeometry() {
        val l = layout ?: return
        val px = TheaterSubtitlePlacement.videoRectPx(videoRect, l.widthPx, l.heightPx)
        ass?.setGeometry(l.widthPx, l.heightPx, TheaterSubtitlePlacement.assMargins(px, l.widthPx, l.heightPx),
            TheaterSubtitlePlacement.assStorageSize(videoW, videoH, packing, eyeAspect))
    }

    /** Submits the layer while subtitles can show (a track is selected, cues are up, or libass draws). */
    private fun pushLayer(force: Boolean = false) {
        val tex = texture ?: return
        val l = layout ?: return
        val s = surface ?: return
        if (closed) return
        val visible = firstFrame && producerAttached && active && subtitlesOn()
        if (!force && layerPushed && visible == layerVisible) return
        if (visible != layerVisible) layerCheck.reset()
        layerVisible = visible
        layerPushed = true
        session.setQuad(
            XrQuad(SUBTITLE_QUAD, Pose.IDENTITY, 1f, 1f, XrQuad.Content.EXTERNAL_TEXTURE, tex.id, zOrder = SUBTITLE_Z,
                visible = visible, contentWidthPx = l.widthPx, contentHeightPx = l.heightPx,
                layerFilter = XrQuad.LayerFilter.SUPER_SAMPLING, textureAlpha = true, eyeShiftM = shiftM + filmShiftM).onSurface(s),
        )
    }

    private fun subtitlesOn(): Boolean {
        if (ass?.active == true) return true
        if ((cueView?.cueCount ?: 0) > 0) return true
        val vm = viewModel ?: return false
        val ui = vm.uiState.value
        if (ui.selectedSubtitleTrackIndex >= 0 || ui.selectedAddonSubtitle != null) return true
        return vm.controller.subtitleCueTracker.state.value.visible
    }

    /** Activity destroyed: release everything (idempotent). */
    fun close() {
        if (closed) return
        if (ticking) {
            ticking = false
            Choreographer.getInstance().removeFrameCallback(tick)
        }
        ass?.release()
        closed = true
        ass = null
        compose?.disposeComposition()
        compose = null
        feed.release()
        cueView = null
        panel?.let { p ->
            p.texture.onFrameAvailable = null
            p.release()
        }
        panel = null
        texture?.let { session.releaseExternalTexture(it) }
        texture = null
        session.removeQuad(SUBTITLE_QUAD)
    }

    companion object {
        private const val COMPONENT = "theater-subs"
        private val SUBTITLE_QUAD = TheaterQuad.SUBTITLES.id
        /** Between the screen and the controls panel. */
        private val SUBTITLE_Z = TheaterQuad.SUBTITLES.z
        /**
         * Raise over the screen: 2 mm, only so the projection-path fallback never z-fights; compositor layers are
         * ordered by [SUBTITLE_Z]. Their depth is a shift per eye, not this ([SubtitleDepth]).
         */
        const val SUBTITLE_SURFACE_RAISE_M = 0.002f
        /** Bottom part of the panel covered by the title, seek bar and buttons while the controls show. */
        private const val CONTROLS_LIFT_DP = 170f
        private const val SUMMARY_MS = 60_000L
        private const val DEPTH_LOG_MS = 10_000L
        private const val LAYER_LOOK_MS = 1_000L
        private const val MISSING_LOG_MS = 10_000L

        /** The id of the selected embedded PGS track; null when another kind or none is selected. */
        fun selectedPgsTrack(tracks: Tracks): String? {
            for (group in tracks.groups) if (group.type == C.TRACK_TYPE_TEXT) for (i in 0 until group.length) {
                if (!group.isTrackSelected(i)) continue
                val format = group.getTrackFormat(i)
                // Media3 passes parsed subtitles on as cues, with the original type in `codecs`.
                if (format.sampleMimeType == MimeTypes.APPLICATION_PGS || format.codecs == MimeTypes.APPLICATION_PGS) return format.id ?: "pgs"
            }
            return null
        }

        private val LANGUAGE_CODE = Regex("[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8}){0,2}")

        /** P6.7b: add-ons and files may put any text where the language belongs (a name, an address): only codes are logged. */
        fun languageForLog(language: String?): String =
            language?.let { if (LANGUAGE_CODE.matches(it)) it else "other" } ?: "none"

        /** Mirrors upstream's 2D condition for the libass overlay (`ExoPlayerSurface` → `syncLibassOverlay`). */
        fun wantsAssOverlay(ui: PlayerUiState): Boolean =
            ui.useLibass && ui.libassRenderMode == LibassRenderMode.OVERLAY
    }
}

/** HF15: notices a cue that never reached the panel's texture. Pure; times in ms. */
internal class PanelFrameWatchdog(private val waitMs: Long = 1_000L, private val retryMs: Long = 5_000L) {
    private var framesAtCue = 0L
    private var cueAtMs = -1L
    private var lastStallMs = Long.MIN_VALUE / 2
    var stalls = 0
        private set

    fun onCue(framesShown: Long, nowMs: Long) {
        framesAtCue = framesShown
        cueAtMs = nowMs
    }

    /** True once per cue when no frame was shown within [waitMs] of it, at most every [retryMs]. */
    fun stalled(framesShown: Long, nowMs: Long): Boolean {
        if (cueAtMs < 0) return false
        if (framesShown > framesAtCue) {
            cueAtMs = -1L
            return false
        }
        if (nowMs - cueAtMs < waitMs) return false
        cueAtMs = -1L
        if (nowMs - lastStallMs < retryMs) return false
        lastStallMs = nowMs
        stalls++
        return true
    }
}

/** Upstream's styled subtitle overlay on the session's styled cue flow (same size formula as 2D's fallback). */
@Composable
private fun StyledLayer(vm: PlayerViewModel, heightPx: Int, liftPx: Float) {
    val ui by vm.uiState.collectAsState()
    val cues by vm.controller.styledSubtitles.cues.collectAsState()
    val postPlay by vm.postPlayRecommendationUiState.collectAsState()
    if (postPlay.isVisible) return
    val style = ui.effectiveSubtitleStyle
    // HF6: same share of the frame height as on a 1080p TV (the panel is as tall as the 2D window, ~1536 dp).
    val textSizePx = TheaterSubtitlePlacement.tvTextSizePx(SUBTITLE_BASE_TEXT_SP, style.size, heightPx)
    StyledSubtitleOverlay(cues = cues, style = style, textSizePx = textSizePx, liftPx = liftPx, modifier = Modifier.fillMaxSize())
}

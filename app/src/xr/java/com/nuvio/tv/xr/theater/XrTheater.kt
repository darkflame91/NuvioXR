package com.nuvio.tv.xr.theater

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.media3.common.Player
import androidx.media3.exoplayer.SeekParameters
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.nuvio.tv.xr.XrAppLanguage
import com.nuvio.tv.xr.env.EnvironmentCatalog
import com.nuvio.tv.xr.env.EnvironmentSpec
import com.nuvio.tv.xr.env.EnvironmentProblem
import com.nuvio.tv.xr.env.LoadGuard
import com.nuvio.tv.xr.env.TheaterEnvironment
import com.nuvio.tv.xr.player.PlayerSessionBroker
import com.nuvio.tv.xr.player.XrHmdMenu
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import com.nuvio.tv.xr.player.XrPlayerControlsSlot
import com.nuvio.tv.xr.player.XrPlayerPrompts
import com.nuvio.tv.xr.input.XrTheaterInputModel
import com.nuvio.tv.xr.pointer.XrPointerInput
import com.nuvio.tv.xr.stats.ActiveEffects
import com.nuvio.tv.xr.stats.StatText
import com.nuvio.tv.xr.stats.TheaterStatsOverlay
import com.nuvio.tv.xr.view.TheaterViewSettings
import com.nuvio.tv.xr.view.XrDepthModel
import com.nuvio.tv.xr.view.XrEffectiveView
import com.nuvio.tv.xr.view.XrEnvironmentMode
import com.nuvio.tv.xr.view.XrViewMenu
import com.nuvio.tv.xr.view.XrViewSettingsRepository
import com.nuvio.tv.xr.view.XrViewSettingsStore
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.depth.DepthEstimator
import com.nuvio.xr.runtime.depth.DepthGpu
import com.nuvio.xr.runtime.depth.DepthModelSpec
import com.nuvio.xr.runtime.depth.DepthRuntime
import com.nuvio.xr.runtime.depth.SynthStereo
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.XrSessionLifecycle
import com.nuvio.xr.runtime.math.DepthRange
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoMath
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.UvRect
import com.nuvio.xr.runtime.panel.PanelLayout
import com.nuvio.xr.runtime.panel.PanelRedraw
import com.nuvio.xr.runtime.panel.XrPanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The immersive theater of [com.nuvio.tv.xr.XrPlayerActivity] (P2.4; ARCHITECTURE.md §4, ARCHITECTURE-render.md §3.9):
 * a screen-rig screen and, raised [ScreenRig.CONTROLS_RAISE_M] in front of it over the whole screen rect, the controls
 * panel: upstream's player controls ([XrPlayerControlsSlot.PanelContent], fed by [XrPlayerControlsLink]) in a
 * transparent VirtualDisplay + Presentation ([XrPanel]) shown as a compositor layer with texture alpha.
 *
 * - Screen: the session player's video ([TheaterVideo], P2.6b; registered with [PlayerSessionBroker] before the theater
 *   reports ready), letterboxed into the screen by the video's aspect; the dark grey "no frame" placeholder until the
 *   first frame (and for mpv when its attach fails). Frame-packed 3D (P3.1): [stereoLayout] gives each eye its half of
 *   the frame and letterboxes by the per-eye aspect ([StereoMath]); MONO is the 2D screen as before.
 * - View settings (P3.3a, [viewSettings], ARCHITECTURE.md §9): the profile defaults + per-title override + detection
 *   ([TheaterStereoDetection], P3.2b) + the debug [TheaterStereoOverride] resolve to the rig and [stereoLayout],
 *   applied live ([applyView]); until the store answers, the default rig and AUTO (today's behaviour).
 * - Panel size: the screen's aspect at the 2D window's height in dp ([PanelLayout]), so the controls sit where they
 *   sit in 2D.
 * - Dirty redraw ([PanelRedraw]): the layer is copied only when Compose queues a frame (D37); it is submitted only
 *   after its first frame and while the controls show (plus the fade-out); the VirtualDisplay is detached while the
 *   session runs no frames.
 * - Input (P2.5b, [XrTheaterInput]): the controllers' rays hit [panelSurface] (flat when the runtime draws it flat),
 *   map to [panelLayout] pixels and go through the panel window's tap layer ([XrPointerInput.installOnWindow]) as
 *   in the 2D window; sticks and A/X off the panel are D-pad keys; B/Y runs the 2D player's back logic ([onBack]).
 *   Input stays on while the controls are hidden (hover / a tap shows or toggles them as in 2D).
 * - HMD menu (P3.3b, [XrViewMenu]): passed to the panel content; the HMD button opens it ([XrHmdMenu]); BACK closes it
 *   first ([onBack]); leaving the theater closes it.
 *
 * Main thread only. The rig starts at [ScreenRigSettings.DEFAULT] and follows [viewSettings] (P3.3b: the former
 * `settings` constructor parameter was dropped; nothing passed it since P3.3a).
 */
class XrTheater(
    private val activity: ComponentActivity,
    private val session: XrImmersiveSession,
    repository: XrViewSettingsRepository = XrViewSettingsStore.from(activity),
) {
    private val main = Handler(Looper.getMainLooper())
    private val redraw = PanelRedraw()
    private var rig = ScreenRig(ScreenRigSettings.DEFAULT)
    private var started = false
    private var closed = false
    private var producerAttached = true
    private var firstFrame = false
    private var texture: XrExternalTexture? = null
    private var composeView: ComposeView? = null

    /** Whether the panel composition should exist: only while the session shows frames (VISIBLE / FOCUSED). */
    private var contentActive = false

    /** P2.5b: the last phase allows input (FOCUSED, or not reported yet; frames also carry `focused`). */
    private var phaseFocused = true
    private var panelLayerVisible = false
    private val input = XrTheaterInput(session, onBack = { onBack() }, accent = theaterAccent(activity))

    /** HF15: subtitles follow the player whose video is on the screen. */
    private fun shownPlayer() = video.sessionViewModel ?: XrPlayerControlsLink.current?.viewModel

    /** P2.7: the subtitle layer on the screen (ARCHITECTURE-render-subtitles.md). */
    private val subtitles = TheaterSubtitles(activity, session, discOffsets = { video.subtitleOffsets }, shownTimeUs = { video.shownTimeUs() },
        onDiscDepth = { viewSettings.onDiscSubtitleDepth(it) }) { shownPlayer() }  // P4.5h

    /** HF20: device stats in the corner of the screen; does nothing while the view setting is off. */
    private val stats = TheaterStatsOverlay(activity, session, depth = { depthEstimator?.stats() },
        effects = { activeEffects() }) { shownPlayer() }

    /** P7.1 (D98): black, passthrough or a scene around the screen; [scene] = that scene's fixed screen. */
    private val environment = TheaterEnvironment(session, onTooSlow = { step, mode ->
        when (step) {
            LoadGuard.Step.GLOW_OFF -> viewSettings.onGlowTooSlow()
            LoadGuard.Step.LIGHTER_SCENE -> Unit
            LoadGuard.Step.SCENE_OFF -> viewSettings.onEnvironmentFailed(mode, EnvironmentProblem.TOO_SLOW)
        }
    }) { shownPlayer()?.exoPlayer }
    private var scene: EnvironmentSpec? = null

    /** P3.3a: effective view settings; the P3.3b menu reaches it through [TheaterViewSettings.current]. */
    private val viewSettings = TheaterViewSettings(
        repository,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        headPose = { input.headPose },
        debugLayout = { TheaterStereoOverride.layout },
        vrAround = { layerPath && (session.features and XrImmersiveSession.FEATURE_EQUIRECT_LAYERS) != 0 },
        writeScope = TheaterViewSettings.appWriteScope,
        apply = { applyView(it) },
    )

    /** Screen content: video texture id (NO_TEXTURE until ready), content aspect and pixel size. */
    private var videoTextureId = NO_TEXTURE
    /** P4.3: the video texture, for its frame-sequential eye pairing ([XrExternalTexture.stereoFrames]). */
    private var videoTexture: XrExternalTexture? = null
    private var videoAspect = 0f
    private var videoWidthPx = 1920
    private var videoHeightPx = 1080

    /** P3.2b: format detection of the playing stream; its result goes to [stereoLayout]. */
    private val detection = TheaterStereoDetection(onTitle = { viewSettings.onTitle(it) }) { d -> viewSettings.onDetected(d.layout, d.format, d.projection, d.frameAspect) }

    /** P2.6b: the video output; its texture is requested now so it is ready when the broker attaches (item 4). */
    private val video = TheaterVideo(
        activity,
        session,
        onAspect = { aspect, w, h ->
            videoAspect = aspect
            videoWidthPx = w
            videoHeightPx = h
            updateScreenQuad()
        },
        onTextureReady = { tex ->
            videoTextureId = tex.id
            videoTexture = tex
            updateScreenQuad()
        },
        detection = detection,
    )

    /**
     * P3.1 entry point: frame-packed layout of the screen (MONO = 2D, the default). Set by [applyView] from the
     * resolved view settings (P3.3a; detection, title override, profile default); the debug [TheaterStereoOverride]
     * also wins here while set. Applied at once (main thread).
     */
    var stereoLayout: StereoLayout = StereoLayout.MONO
        set(value) {
            if (field == value) return
            field = value
            updateScreenQuad()
        }

    private var loggedStereo: StereoLayout? = null

    /** The panel's content has said for the first time whether it shows something: controls brought along from the 2D window. */
    private var controlsReported = false

    /** P2.11: the film is in the small window of the recommendation page. */
    private var filmInWindow = false

    private fun setFilmInWindow(value: Boolean) {
        if (filmInWindow == value) return
        filmInWindow = value
        XrLog.i(COMPONENT, "film window", "on" to value)
        updateScreenQuad()
    }

    /** P5.1: VR video around the viewer; null = the flat screen. The rig is then [com.nuvio.tv.xr.view.XrVrPanel]'s. */
    private var projection: com.nuvio.xr.runtime.math.VrProjection? = null
    /** VR video on the flat screen, because the headset has no layer for it; its frame's shape is not that of a film. */
    private var flatVr: com.nuvio.xr.runtime.math.VrProjection? = null

    /** P3.5: the view setting `depth3d` (2D to 3D from estimated depth); applied only while the screen is MONO. */
    private var depth3d = false
    /** P3.5c: the depth model and the parallax scale (1 = comfort-limited) from the view settings. */
    private var depth3dModel = XrDepthModel.FP32
    private var depth3dRuntime = DepthRuntime.CPU  // BL52 b
    private var depth3dStrength = 1f
    /** P7.2: the light behind the screen. */
    private var glow: XrQuad.Glow? = null
    /** P7.8: [FilmPosition]'s shift, for the log. */
    private var loggedFilmShiftM = 0f
    /** P3.6: the depth strength of films with their own 3D ([DepthStrength]), and the range that came of it (for the log). */
    private var filmDepthStrength = 0
    private var sharpness = PictureSharpness.MIN  // PQ3
    /** PQ3: a paused film whose two eyes come one after the other; the video texture holds only one of them. */
    private var pairAgainMs = 1L
    private val showPairAgain = Runnable {
        val player = shownPlayer()?.exoPlayer ?: return@Runnable
        if (closed || player.playWhenReady || player.playbackState != Player.STATE_READY || !player.isCurrentMediaItemSeekable) return@Runnable
        // Not the very same position, the player would skip that seek; forth and back, so that many changes do not add up. Exact:
        // the player may still be set to jump to the nearest sync picture.
        pairAgainMs = -pairAgainMs
        val before = player.seekParameters
        // The player screen starts a film again when it is ready after a seek, unless its own pause button was used (a headset's
        // media key pauses it another way). Its listener is the older one, so the film is paused again before it moves.
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_BUFFERING) return
                player.removeListener(this)
                if (playbackState == Player.STATE_READY && player.playWhenReady) player.pause()
            }

            // Play pressed while it still loads: that is the user, the player screen's own start comes at ready.
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady && player.playbackState == Player.STATE_BUFFERING) player.removeListener(this)
            }
        })
        player.setSeekParameters(SeekParameters.EXACT)
        player.seekTo((player.currentPosition + pairAgainMs).coerceAtLeast(0))
        player.setSeekParameters(before)
    }
    private var loggedDepthRange: DepthRange? = null
    /** P3.6 (D123): how far each eye's picture of the controls panel moves inwards, with the frame of a deeper film. */
    private var panelShiftM = 0f
    /** P3.5: the texture that currently carries a depth map (null = none set). */
    private var depthTexture: XrExternalTexture? = null
    /** P3.5b: depth worker for [depthTexture] (null while off); the stats overlay reads it from its own thread. */
    @Volatile private var depthEstimator: DepthEstimator? = null
    /** Counts the workers: what an earlier one still reports is old. */
    private var depthWorker = 0
    /** BL52 b: the current worker has loaded its model for the graphics chip. */
    private var depthGpuRuns = false
    /** What the screen shows of it; null at strength -10. */
    private var depthSynth: SynthStereo? = null
    /** The CPU level while [depthEstimator] runs on the processor. */
    private val depthPerf = DepthPerf(activity, session) { shownPlayer()?.exoPlayer?.isPlaying == true }

    /** The panel (null until its texture is ready); P2.5 injects pointer events here. */
    var panel: XrPanel? = null
        private set

    /** Pixel size of the panel's VirtualDisplay. */
    var panelLayout: PanelLayout? = null
        private set

    /** Where the panel sits (raised over the whole screen; P5.2: [vrPlacer] with VR video); P2.5 hit-tests against it. */
    val panelSurface get() = if (vrPanel) vrPlacer.place.surface else rig.surface(UvRect.FULL, ScreenRig.CONTROLS_RAISE_M)

    /** P5.2 (D90): VR video plays: the controls are a bar, and the panel is placed where the viewer looks. */
    private var vrPanel by mutableStateOf(false)
    private val vrPlacer = VrPanelPlacer()
    private var vrHitTop = XrPlayerControlsSlot.NO_HIT
    /** D103: only the skip button shows: A / X is its OK wherever the ray points. */
    private var okSkips = false
    private val vrBar = XrPlayerControlsSlot.VrBar(
        onHitTop = {
            vrHitTop = it
            updateInputTarget()
        },
        onShown = { if (!closed && vrPanel && vrPlacer.onShown(input.headPose, alreadyVisible = true)) onVrPanelPlaced("bar") },
    )
    private val vrCheck = object : Runnable {
        override fun run() {
            if (closed || !vrPanel || !panelLayerVisible) return
            if (vrPlacer.update(input.headPose, input.touching, SystemClock.uptimeMillis())) onVrPanelPlaced("turned away")
            scheduleVrCheck()
        }
    }

    private fun scheduleVrCheck() {
        main.removeCallbacks(vrCheck)
        if (vrPanel && panelLayerVisible) main.postDelayed(vrCheck, VrPanelPlacer.CHECK_MS)
    }

    private fun onVrPanelPlaced(why: String) {
        val p = vrPlacer.place
        XrLog.i(COMPONENT, "vr panel placed", "why" to why, "yawDeg" to p.yawDeg, "eye" to p.eye)
        updatePanelLayer()
        updateInputTarget()
    }

    private val recheck = Runnable { updatePanelLayer() }
    private val exit: () -> Unit = {
        // M1: the 2D tree shares PlayerScreen's FocusRequesters with the panel tree, and the panel is only released in
        // onDestroy (after MainActivity resumed). Dispose the panel composition first so 2D focus requests cannot
        // land on it. Posted: this runs inside a click of the panel's own tree.
        main.post {
            if (XrPlayerControlsLink.exitHandler === exit) XrPlayerControlsLink.exitHandler = null
            XrHmdMenu.close(showControls = false)
            setContentActive(false)
            input.endInput()  // P6.6: cancel, and no BACK while leaving
            session.requestExit()
        }
    }

    /** Shows the screen and creates the panel (once). */
    fun start() {
        if (started || closed) return
        started = true
        contentActive = session.state.isVisible
        XrPlayerControlsLink.exitHandler = exit
        TheaterStereoOverride.listener = stereoListener
        TheaterViewSettings.current = viewSettings
        DepthGpu.recall(activity)
        viewSettings.onEnvironments(EnvironmentCatalog.offered(activity.assets))
        viewSettings.start()
        input.start()
        updateScreenQuad()
        val layout = PanelLayout.forScreen(rig.settings.aspect, XrPlayerControlsLink.current?.windowHeightDp ?: 0)
        panelLayout = layout
        XrLog.i(COMPONENT, "theater start", "panel" to "${layout.widthPx}x${layout.heightPx}", "dpi" to layout.densityDpi,
            "source" to (XrPlayerControlsLink.current != null))
        session.createExternalTexture(layout.widthPx, layout.heightPx) { onTextureReady(it, layout) }
        subtitles.start(layout)
        subtitles.setActive(contentActive)
        stats.setRig(rig)
        video.setRig(rig)  // HF17: its notices
        video.setVrNoticeRig {
            if (vrPanel) VrPanelPlace.rig(input.headPose?.let(VrPanelPlace::headingDeg) ?: vrPlacer.place.yawDeg) else null
        }
        stats.setActive(contentActive)
        updateScreenQuad()
        // P2.6b: register the video output first; the broker enters IMMERSIVE and attaches the player to it.
        PlayerSessionBroker.video = video
        PlayerSessionBroker.onImmersiveReady()
    }

    private val stereoListener: () -> Unit = { viewSettings.refresh(); updateScreenQuad() }

    /** P3.3a: applies resolved view settings live (rig: screen, panel layer and hit surface; stereo layout). */
    private fun applyView(view: XrEffectiveView) {
        if (closed) return
        environment.setMode(view.environment)
        val sceneChanged = view.scene != scene
        scene = view.scene
        val rigChanged = view.rig.clamped() != rig.settings
        if (rigChanged) rig = ScreenRig(view.rig)
        stats.setRig(rig)
        video.setRig(rig)
        stats.setEnabled(view.deviceStats)
        subtitles.setUserDepth(view.subtitleDepthM, view.rig.distanceM)  // BL21
        val depthChanged = view.depth3d != depth3d || view.depth3dStrength != depth3dStrength
        depth3d = view.depth3d
        depth3dStrength = view.depth3dStrength
        if (view.depth3dModel != depth3dModel || view.depth3dRuntime != depth3dRuntime) {
            depth3dModel = view.depth3dModel
            depth3dRuntime = view.depth3dRuntime
            // A worker that has ended with a failure is replaced, so that another model still has a chance.
            if (depthEstimator?.setModel(TheaterDepth3d.modelSpec(depth3dModel, depth3dRuntime)) == false) startDepthEstimator()
            environment.settle()  // P7.1: loading a model is a load spike
        }
        val projectionChanged = view.projection != projection || view.flatVr != flatVr
        projection = view.projection
        flatVr = view.flatVr
        stereoLayout = view.stereo
        val glowChanged = view.glow != glow  // P7.2
        glow = view.glow
        environment.setGlow(glow != null)
        val strengthChanged = view.filmDepthStrength != filmDepthStrength  // P3.6
        filmDepthStrength = view.filmDepthStrength
        val sharpnessChanged = view.sharpness != sharpness  // PQ3
        sharpness = view.sharpness
        if ((depthChanged || projectionChanged || sceneChanged || glowChanged || strengthChanged || sharpnessChanged) && !rigChanged) updateScreenQuad()
        if (sharpnessChanged && videoTexture?.stereoFrames == true) {
            main.removeCallbacks(showPairAgain)
            main.postDelayed(showPairAgain, PAIR_AGAIN_MS)  // once after several steps
        }
        if (rigChanged) {
            updateScreenQuad()
            updatePanelLayer()
            updateInputTarget()
        }
        if (projection != null && (rigChanged || !vrPanel)) {  // P5.2: VR video starts, or recenter
            vrPanel = true
            vrPlacer.placeAt(input.headPose, fallbackYawDeg = rig.settings.yawDeg)
            onVrPanelPlaced("view")
        } else if (projection == null && vrPanel) {
            vrPanel = false
            updatePanelLayer()
            updateInputTarget()
        }
    }

    /**
     * The screen layer: the video letterboxed into the rig's screen (whole screen until the aspect is known). Stereo
     * (P3.1): letterboxed by one eye's display aspect; the quad carries the layout, so each eye gets its own region.
     */
    private fun updateScreenQuad() {
        if (!started || closed) return
        com.nuvio.tv.xr.audio.SpatialScene.yawDeg = rig.settings.yawDeg  // P5.4: the sound field turns with the picture
        val stereo = TheaterStereoOverride.layout ?: stereoLayout
        // P4.3: pair tagged eye frames only on a frame-sequential screen (otherwise the left view plays in 2D).
        videoTexture?.stereoFrames = stereo.packing == StereoPacking.FRAME_SEQUENTIAL
        val aspect = flatVr?.eyeAspect?.takeIf { videoAspect > 0f }
            ?: StereoMath.eyeAspect(videoAspect, stereo.packing, videoWidthPx, videoHeightPx)
        val rect = scene?.filmRect(aspect) ?: if (aspect > 0f) ScreenRig.fitContent(aspect, rig.settings.aspect) else UvRect.FULL
        if (stereo != loggedStereo) {
            loggedStereo = stereo
            XrLog.i(COMPONENT, "screen stereo layout", "packing" to stereo.packing, "swapEyes" to stereo.swapEyes,
                "forced" to (TheaterStereoOverride.layout != null), "video" to "${videoWidthPx}x$videoHeightPx",
                "eyeAspect" to aspect)
        }
        // P3.5: 2D to 3D only for MONO screens with the toggle on; the depth map lives on the video texture.
        val synth = TheaterDepth3d.synthFor(depth3d, stereo, rig.settings, depth3dStrength)
        // P3.6: at strength -10 there is no synthesis, but the model stays loaded for the next step.
        updateDepthMap(if (TheaterDepth3d.synthFor(depth3d, stereo, rig.settings) != null) videoTexture else null)
        depthSynth = synth
        updateDepthPerf()
        // P2.11: on the recommendation page the film plays in upstream's small window, above the page (VR video stays put).
        val window = panelLayout?.takeIf { filmInWindow && projection == null }
            ?.let {
                TheaterFilmWindow.rect(it.widthDp, it.heightDp, aspect,
                    rightToLeft = activity.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL)
            }
        val surface = if (window != null) rig.surface(window, ScreenRig.CONTROLS_RAISE_M) else rig.surface(rect)
        // P7.8: a deep 3D film comes nearer on a wide screen; not in the small window of the recommendation page.
        val filmWidthM = rect.width * rig.settings.widthM
        val screenShiftM = FilmPosition.eyeShiftM(stereo.stereo && projection == null && !filmInWindow, filmWidthM)
        val depthRange = if (stereo.stereo && projection == null) {  // P3.6
            DepthStrength.forFilm(filmDepthStrength, surface.width, rig.settings.distanceM, screenShiftM, filmInWindow)
        } else null
        // P3.6 (D123): with more depth the film's frame comes nearer too, and with it all that lies over the film.
        val frameShiftM = depthRange?.frameShiftM(surface.width) ?: 0f
        val filmShiftM = screenShiftM + frameShiftM
        stats.setShift(frameShiftM)
        input.panelShiftM = frameShiftM
        if (frameShiftM != panelShiftM) {
            panelShiftM = frameShiftM
            updatePanelLayer()
        }
        if (filmShiftM != loggedFilmShiftM) {
            loggedFilmShiftM = filmShiftM
            XrLog.i(COMPONENT, "film position", "widthM" to filmWidthM, "eyeShiftMm" to filmShiftM * 1_000f)
        }
        input.filmShiftM = filmShiftM  // P2.12: the cursor over the film
        // P2.7: subtitles over the whole screen rect, libass positioned on the displayed (eye) video rect.
        if (projection == null) {
            subtitles.setGeometry(rig.surface(UvRect.FULL, TheaterSubtitles.SUBTITLE_SURFACE_RAISE_M), rect, stereo.packing,
                aspect, videoWidthPx, videoHeightPx, filmShiftM)
        } else {  // P5.1: no video rect to follow in front of VR video; the whole panel, as for a 16:9 film
            subtitles.setGeometry(rig.surface(UvRect.FULL, TheaterSubtitles.SUBTITLE_SURFACE_RAISE_M), UvRect.FULL,
                StereoPacking.MONO, rig.settings.aspect, SUBTITLE_VR_W, SUBTITLE_VR_H)
        }
        if (projection != null && videoAspect > 0f) video.noticeVeryLargeVr(videoWidthPx, videoHeightPx)  // BL54
        subtitles.setDepthRange(depthRange)
        if (depthRange != loggedDepthRange) {
            loggedDepthRange = depthRange
            XrLog.i(COMPONENT, "depth strength", "level" to filmDepthStrength, "gain" to (depthRange?.gain ?: 1f),
                "farShare" to depthRange?.farShare, "nearLimit" to depthRange?.nearLimit,
                "frameShiftMm" to frameShiftM * 1_000f)
        }
        environment.setFilm(rig.settings.yawDeg, rect.takeIf { videoAspect > 0f }, covers = window == null)  // P7.1
        session.setQuad(
            // BL32: hidden until the film's size is known, so no layer is made for a guessed size.
            XrQuad(SCREEN_QUAD, Pose.IDENTITY, 1f, 1f, XrQuad.Content.EXTERNAL_TEXTURE, videoTextureId,
                zOrder = if (window != null) TheaterQuad.FILM_WINDOW_Z else SCREEN_Z, visible = videoAspect > 0f,
                contentWidthPx = videoWidthPx, contentHeightPx = videoHeightPx, stereo = stereo,
                film = true, glow = glow.takeIf { window == null },  // P7.2; no room for it around the small window
                eyeShiftM = filmShiftM, depthRange = depthRange, sharpen = PictureSharpness.amount(sharpness), synthStereo = synth, vrProjection = projection, vrYawDeg = rig.settings.yawDeg,
                layerFilter = if (projection == null) XrQuad.LayerFilter.SUPER_SAMPLING else XrQuad.LayerFilter.NONE)
                .onSurface(surface),
        )
    }

    /** HF20: the processing that is on for the picture and sound now, as [updateScreenQuad] gave it to the screen. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun activeEffects(): List<StatText> {
        val range = loggedDepthRange != null
        return ActiveEffects.of(viewSettings.state.value, ActiveEffects.Picture(
            stereo = TheaterStereoOverride.layout ?: stereoLayout,
            shown = videoAspect > 0f,
            layers = layerPath,
            filmWindow = filmInWindow && projection == null && panelLayout != null,
            depthRange = range,
            depthRangeMs = if (range) session.layerStats().firstOrNull { it.id == SCREEN_QUAD }?.rangeGpuMs ?: Float.NaN else Float.NaN,
            mvCodec = com.nuvio.tv.xr.mvstereo.MvStereoInfo.from(shownPlayer()?.exoPlayer?.videoFormat)?.codec,
            dovi = com.nuvio.tv.xr.dovi.DoviVideoStage.converting,
            doviMs = com.nuvio.tv.xr.dovi.DoviGlStage.drawMs,
            spatialAudio = com.nuvio.tv.xr.audio.SpatialAudioSink.running,
            spatialCorePct = com.nuvio.tv.xr.audio.SpatialAudioSink.corePct,
        ))
    }

    private val layerPath: Boolean
        get() = session.renderPath == XrImmersiveSession.RenderPath.COMPOSITOR_LAYERS &&
            (session.features and XrImmersiveSession.FEATURE_COMPOSITOR_LAYERS) != 0

    /** A worker for [depthTexture] with the chosen model; none without a texture. The one before has stopped or ended. */
    private fun startDepthEstimator() {
        val worker = ++depthWorker
        depthGpuRuns = false
        depthEstimator = depthTexture?.let { target ->
            DepthEstimator(activity, session, target, TheaterDepth3d.fallbackMap, TheaterDepth3d.modelSpec(depth3dModel, depth3dRuntime),
                onRunning = { running, failed -> main.post { if (worker == depthWorker) onDepthRunning(running, failed) } }, share = { environment.depthShare }).also { it.start() }
        }
    }

    /** BL52: a depth model was loaded: the asked one, or after a failure another one. */
    private fun onDepthRunning(running: DepthModelSpec, failed: DepthModelSpec?) {
        if (closed) return
        depthGpuRuns = running.runtime == DepthRuntime.GPU
        if (failed != null) viewSettings.updateDefaults { TheaterDepth3d.afterFailedLoad(it, running, failed) }
        updateDepthPerf()  // BL52 b: the graphics chip may have failed
    }

    /** The load of the depth model: the CPU level, or the graphics chip shared with the film and the room. */
    private fun updateDepthPerf() {
        val running = depthTexture != null && depthSynth != null
        val onProcessor = TheaterDepth3d.loadsProcessor(depthSynth, depth3dRuntime, DepthGpu.failed)
        depthPerf.setEstimating(running && (onProcessor || DepthPerfOverride.level != null))
        environment.setDepthOnGpu(running && !onProcessor && depthGpuRuns)
    }

    /**
     * P3.5: sets the depth map on [target] (removing it from a previous texture), or removes it (null). P3.5b: the
     * prior first, then ZipDepth estimates from [DepthEstimator] (background thread) while the target is set.
     */
    private fun updateDepthMap(target: XrExternalTexture?) {
        val current = depthTexture
        if (current === target) return
        depthEstimator?.stop()  // before removing: nothing is published after stop()
        depthEstimator = null
        if (current != null) session.setTextureDepth(current, null)
        if (target != null) {
            session.setTextureDepth(target, TheaterDepth3d.fallbackMap)
            environment.settle()  // P7.1
        }
        depthTexture = target
        startDepthEstimator()
        XrLog.i(COMPONENT, "depth3d", "on" to (target != null), "source" to if (target != null) "zipdepth" else "none")
    }

    private fun onTextureReady(tex: XrExternalTexture, layout: PanelLayout) {
        if (closed) {
            session.releaseExternalTexture(tex)
            return
        }
        texture = tex
        val created = runCatching {
            XrPanel(activity, tex, layout.widthPx, layout.heightPx, layout.densityDpi, transparent = true,
                inputThroughWindowCallback = true)
        }
        val p = created.getOrElse {
            XrLog.e(COMPONENT, "controls panel creation failed", throwable = it)
            session.releaseExternalTexture(tex)
            texture = null
            return
        }
        panel = p
        // P2.5b: the 2D tap layer on the panel window (it never gets window focus; it hosts the player controls).
        val tapLayer = p.presentation.window?.let { XrPointerInput.installOnWindow(it, activityWindow = true, assumeWindowFocus = true) }
        XrLog.i(COMPONENT, "panel input", "tapLayer" to tapLayer)
        tex.onFrameAvailable = {
            tex.onFrameAvailable = null
            main.post {
                firstFrame = true
                updatePanelLayer()
            }
        }
        val view = ComposeView(XrAppLanguage.strings(p.presentation.context)).apply {
            layoutDirection = context.resources.configuration.layoutDirection
            setViewTreeLifecycleOwner(activity)
            setViewTreeViewModelStoreOwner(activity)
            setViewTreeSavedStateRegistryOwner(activity)
        }
        composeView = view
        applyContentActive()
        p.show(view)
        p.setProducerAttached(producerAttached)
        updatePanelLayer()
    }

    private fun onControlsVisible(visible: Boolean) {
        if (closed) return
        if (!controlsReported) {
            controlsReported = true
            if (visible) XrPlayerControlsLink.keepControls()
        }
        XrLog.i(COMPONENT, "panel content visible", "visible" to visible, "menu" to XrHmdMenu.isOpen,
            "controls" to (XrPlayerControlsLink.current?.controls != null))
        redraw.onContentVisible(visible, SystemClock.uptimeMillis())
        if (visible && vrPanel && vrPlacer.onShown(input.headPose, alreadyVisible = false)) onVrPanelPlaced("shown")
        updatePanelLayer()
    }

    /** Session phase (main thread): detach the VirtualDisplay while no frames run. */
    fun onPhaseChanged(phase: XrSessionLifecycle.Phase) {
        if (closed) return
        producerAttached = PanelRedraw.producerAttached(phase)
        panel?.setProducerAttached(producerAttached)
        subtitles.setProducerAttached(producerAttached)
        val wasFocused = phaseFocused
        phaseFocused = phase == XrSessionLifecycle.Phase.FOCUSED
        if (wasFocused && !phaseFocused) input.cancel("phase $phase")
        setContentActive(phase == XrSessionLifecycle.Phase.VISIBLE || phase == XrSessionLifecycle.Phase.FOCUSED)
        updateInputTarget()
        updatePanelLayer()
    }

    /** Main thread, P7.1: the runtime could not give passthrough. */
    fun onPassthroughUnavailable() {
        if (!closed) viewSettings.onEnvironmentFailed(XrEnvironmentMode.PASSTHROUGH)
    }

    /** Main thread, P7.1. */
    fun onSceneChanged(folder: String, status: XrImmersiveSession.SceneStatus) {
        if (closed) return
        if (status == XrImmersiveSession.SceneStatus.READY) environment.onSceneReady(folder)
        if (status == XrImmersiveSession.SceneStatus.FAILED) XrEnvironmentMode.entries.firstOrNull { EnvironmentSpec.of(it)?.folder == folder }?.let { viewSettings.onEnvironmentFailed(it) }
    }

    /** Main thread: a system BACK reached the activity (de-duplicated against B/Y, [XrTheaterInput.onSystemBack]). */
    fun onSystemBack() {
        if (closed) return
        input.onSystemBack()
    }

    /**
     * B/Y (or system BACK): the 2D player's back logic (hook H22); without a player, back to the window. When the back
     * chain exits the player, the broker sees its session close and leaves the theater (D69).
     */
    private fun onBack() {
        if (closed) return
        if (XrHmdMenu.close()) return  // P3.3b: the menu first (D67 chain)
        if (!XrPlayerControlsLink.onBack()) {
            XrLog.i(COMPONENT, "back without a player: leaving the theater")
            XrPlayerControlsLink.requestWindow()
        }
    }

    /** P2.5b: hands [input] the panel and where it is, or null while it must not get input. */
    private fun updateInputTarget() {
        val p = panel
        val layout = panelLayout
        if (closed || p == null || layout == null || !contentActive || !phaseFocused) {
            input.setScene(null)
            return
        }
        val surface = hitSurface()
        input.setScene(if (vrPanel) {
            XrTheaterInput.Target(p, XrTheaterInputModel.Scene(surface, layout.widthPx, layout.heightPx, panelLayerVisible,
                hitTop = vrHitTop, offPanelTaps = true, primaryIsOk = okSkips), VrPanelPlace.DISTANCE_M, offPanelToggles = true)
        } else {
            XrTheaterInput.Target(p, XrTheaterInputModel.Scene(surface, layout.widthPx, layout.heightPx, panelLayerVisible,
                offPanelTaps = true, primaryIsOk = okSkips))  // P6.8c: a press beside the screen closes a menu
        })
    }

    /**
     * The surface to hit-test: [panelSurface], or the same surface flat when the runtime draws the layer flat
     * (compositor-layer path without XR_KHR_composition_layer_cylinder, §5.9.1).
     * Re-evaluated only when the scene is pushed (phase / content / layer changes), not per frame.
     */
    private fun hitSurface() = panelSurface.let { s ->
        val drawnFlat = layerPath && (session.features and XrImmersiveSession.FEATURE_CYLINDER_LAYERS) == 0
        if (drawnFlat && s.curved) s.copy(radius = 0f) else s
    }

    /** Creates or disposes the panel composition (idempotent; re-entering VISIBLE / FOCUSED recreates it). */
    private fun setContentActive(active: Boolean) {
        if (contentActive == active) return
        contentActive = active
        applyContentActive()
    }

    private fun applyContentActive() {
        subtitles.setActive(contentActive && !closed)
        stats.setActive(contentActive && !closed)
        val view = composeView ?: return
        val layout = panelLayout ?: return
        if (contentActive && !closed) {
            view.setContent {
                VrPanelScale(vrPanel, layout) {
                    XrPlayerControlsSlot.PanelContent(
                        onVisibleChanged = { visible -> onControlsVisible(visible) },
                        // The menu is our English text: it stays left to right in every language.
                        menu = {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { XrViewMenu(viewSettings) }
                        },
                        onFilmPlace = { place -> setFilmInWindow(place == XrPlayerPrompts.FilmPlace.WINDOW) },
                        vrBar = if (vrPanel) vrBar else null,
                        onOkSkips = {
                            okSkips = it
                            updateInputTarget()
                        },
                        onPlayerMenu = { stats.setCovered(it) },
                        onBack = ::onBack,
                    )
                }
            }
        } else {
            input.setScene(null)
            view.disposeComposition()
            setFilmInWindow(false)
            okSkips = false
            stats.setCovered(false)
            redraw.onContentVisible(false, SystemClock.uptimeMillis())
        }
        updateInputTarget()
    }

    private fun updatePanelLayer() {
        main.removeCallbacks(recheck)
        val tex = texture ?: return
        if (closed) return
        val now = SystemClock.uptimeMillis()
        val visible = producerAttached && redraw.layerVisible(firstFrame, now)
        val layout = panelLayout ?: return
        if (visible != panelLayerVisible) {
            panelLayerVisible = visible
            updateInputTarget()
        }
        scheduleVrCheck()
        session.setQuad(
            XrQuad(PANEL_QUAD, Pose.IDENTITY, 1f, 1f, XrQuad.Content.EXTERNAL_TEXTURE, tex.id, zOrder = PANEL_Z,
                visible = visible, contentWidthPx = layout.widthPx, contentHeightPx = layout.heightPx,
                eyeShiftM = panelShiftM,  // P3.6
                layerFilter = XrQuad.LayerFilter.SUPER_SAMPLING, textureAlpha = true).onSurface(panelSurface),
        )
        redraw.nextChangeAtMs(now)?.let { main.postAtTime(recheck, it) }
    }

    /** Activity destroyed: release the panel, its texture and the layers. */
    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(recheck)
        main.removeCallbacks(vrCheck)
        main.removeCallbacks(showPairAgain)
        if (XrPlayerControlsLink.exitHandler === exit) XrPlayerControlsLink.exitHandler = null
        if (TheaterStereoOverride.listener === stereoListener) TheaterStereoOverride.listener = null
        XrHmdMenu.close(showControls = false)
        viewSettings.close()
        input.close()
        com.nuvio.tv.xr.audio.SpatialScene.leave()  // P5.4
        environment.close()
        // P2.6b: the video goes back to the 2D view (if the broker has not done it) before its texture is released.
        video.close()
        if (PlayerSessionBroker.video === video) PlayerSessionBroker.video = null
        contentActive = false
        depthEstimator?.stop()  // P3.5b; the texture (and its depth map) is released with the video below
        depthEstimator = null
        depthPerf.setEstimating(false)
        subtitles.close()
        stats.close()
        composeView?.disposeComposition()
        composeView = null
        panel?.let { p ->
            p.texture.onFrameAvailable = null
            p.release()
        }
        panel = null
        texture?.let { session.releaseExternalTexture(it) }
        texture = null
        session.removeQuad(PANEL_QUAD)
        session.removeQuad(SCREEN_QUAD)
    }

    private companion object {
        const val COMPONENT = "theater"
        const val PAIR_AGAIN_MS = 300L  // PQ3
        val SCREEN_QUAD = TheaterQuad.SCREEN.id
        val PANEL_QUAD = TheaterQuad.CONTROLS.id
        val SCREEN_Z = TheaterQuad.SCREEN.z
        val PANEL_Z = TheaterQuad.CONTROLS.z
        /** No external texture has this id: the screen shows the "no frame" dark grey until the video texture exists. */
        const val NO_TEXTURE = -1
        const val SUBTITLE_VR_W = 1920
        const val SUBTITLE_VR_H = 1080
    }
}

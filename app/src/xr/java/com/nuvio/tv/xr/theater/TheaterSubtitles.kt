package com.nuvio.tv.xr.theater

import android.view.Choreographer
import android.view.WindowManager
import android.widget.FrameLayout
import com.nuvio.tv.R
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.nuvio.tv.data.local.LibassRenderMode
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.ui.screens.player.SUBTITLE_BASE_TEXT_SP
import com.nuvio.tv.ui.screens.player.StyledSubtitleOverlay
import com.nuvio.tv.ui.screens.player.isSidecarAddonSubtitleActive
import com.nuvio.tv.ui.screens.player.usesStyledRenderer
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrQuad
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
 * 2. Native Media3 cues: [SubtitleMirrorView] draws the 2D window's `SubtitleView` (text with the user's caption
 *    style, sidecar cues, bitmap cues).
 * 3. Styled renderer cues: upstream's [StyledSubtitleOverlay] composed again on the controller's styled cue flow.
 *
 * A per-frame tick (Choreographer, only while [setActive]) follows the current player, polls the mirror, keeps the
 * libass takeover and the layer visibility. Main thread only. No upstream change (reads upstream internals of the
 * same module, listed in UPSTREAM_HOOKS.md "Upstream inputs reused in place").
 */
internal class TheaterSubtitles(
    private val activity: ComponentActivity,
    private val session: XrImmersiveSession,
) {
    private var layout: PanelLayout? = null
    private var texture: XrExternalTexture? = null
    private var panel: XrPanel? = null
    private var mirror: SubtitleMirrorView? = null
    private var compose: ComposeView? = null
    private var ass: TheaterAssOverlay? = null
    private var surface: RigSurface? = null
    private var videoRect = UvRect.FULL
    private var packing = StereoPacking.MONO
    private var eyeAspect = 0f
    private var videoW = 0
    private var videoH = 0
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
                    videoH: Int) {
        if (closed) return
        this.surface = surface
        this.videoRect = videoRect
        this.packing = packing
        this.eyeAspect = eyeAspect
        this.videoW = videoW
        this.videoH = videoH
        applyAssGeometry()
        pushLayer(force = true)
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
        val ctx = p.presentation.context
        val root = FrameLayout(ctx).apply {
            setViewTreeLifecycleOwner(activity)
            setViewTreeViewModelStoreOwner(activity)
            setViewTreeSavedStateRegistryOwner(activity)
        }
        val assContainer = FrameLayout(ctx)
        val mirrorView = SubtitleMirrorView(ctx)
        val composeView = ComposeView(ctx)
        val match = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        root.addView(assContainer, match)
        root.addView(mirrorView, FrameLayout.LayoutParams(match))
        root.addView(composeView, FrameLayout.LayoutParams(match))
        mirror = mirrorView
        compose = composeView
        ass = TheaterAssOverlay(assContainer) { XrPlayerControlsLink.current?.viewModel?.controller?.exoPlayerView }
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
            view.setContent { StyledLayer(heightPx) }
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
            mirror?.source = null
            ass?.release()
            pushLayer()
        }
    }

    private fun onTick() {
        if (!ticking || closed) return
        val vm = XrPlayerControlsLink.current?.viewModel
        val ui = vm?.uiState?.value
        val player = vm?.exoPlayer
        mirror?.let { m ->
            val pv = vm?.controller?.exoPlayerView
            m.source = pv?.subtitleView
            m.ensureLaidOut()
            // Upstream re-applies its style (new tag instance) on style / track changes; keep the TV-relative size.
            if (ui != null) m.syncTextSize(ui.effectiveSubtitleStyle.size, SUBTITLE_BASE_TEXT_SP,
                pv?.getTag(R.id.player_view_subtitle_style_tag))
            m.poll()
        }
        ass?.update(player, wanted = ui != null && wantsAssOverlay(ui))
        pushLayer()
        if (vm != null && ui != null) logSource(vm, ui)
        Choreographer.getInstance().postFrameCallback(tick)
    }

    private var loggedSource: String? = null
    private var loggedCues = false

    /**
     * HF11: one line when the subtitle source changes and one at its first cue, with what decides whether it
     * shows: the path that draws it, that path's cue count, the mirror's state and the layer's visibility.
     */
    private fun logSource(vm: PlayerViewModel, ui: PlayerUiState) {
        val addon = ui.selectedAddonSubtitle
        val track = ui.subtitleTracks.firstOrNull { it.index == ui.selectedSubtitleTrackIndex }
        val source = when {
            addon != null && vm.controller.isSidecarAddonSubtitleActive() -> "addon sidecar ${addon.lang}"
            addon != null -> "addon in media ${addon.lang}"
            track != null -> "embedded ${track.codec} ${track.language}"
            else -> "none"
        }
        val cue = vm.controller.subtitleCueTracker.state.value
        val changed = source != loggedSource
        if (!changed && (loggedCues || !cue.visible)) return
        val m = mirror ?: return
        if (cue.visible && !m.settledSinceCue(cue.version, layerVisible)) return
        loggedSource = source
        loggedCues = cue.visible
        val pv = vm.controller.exoPlayerView
        XrLog.i(COMPONENT, "subtitle source", "source" to source, "tracks" to ui.subtitleTracks.size,
            "addonSubs" to ui.addonSubtitles.size, "cueShown" to cue.visible, "bitmapCue" to cue.hasBitmap,
            "nativeCues" to (vm.exoPlayer?.currentCues?.cues?.size ?: 0), "styledCues" to vm.controller.styledSubtitles.cues.value.blocks.size,
            "styled" to ui.effectiveSubtitleStyle.usesStyledRenderer, "mirror" to m.describe(), "viewPlayerCurrent" to (pv != null && pv.player === vm.exoPlayer),
            "libassOverlay" to (ass?.active == true), "layerVisible" to layerVisible, "packing" to packing)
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
        layerVisible = visible
        layerPushed = true
        session.setQuad(
            XrQuad(SUBTITLE_QUAD, Pose.IDENTITY, 1f, 1f, XrQuad.Content.EXTERNAL_TEXTURE, tex.id, zOrder = SUBTITLE_Z,
                visible = visible, contentWidthPx = l.widthPx, contentHeightPx = l.heightPx,
                layerFilter = XrQuad.LayerFilter.SUPER_SAMPLING, textureAlpha = true).onSurface(s),
        )
    }

    private fun subtitlesOn(): Boolean {
        if (ass?.active == true) return true
        val vm = XrPlayerControlsLink.current?.viewModel ?: return false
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
        mirror?.release()
        mirror = null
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
        const val SUBTITLE_QUAD = 102
        /** Between the screen (0) and the controls panel (20). */
        const val SUBTITLE_Z = 10
        /**
         * Raise over the screen: 2 mm, only so the projection-path fallback never z-fights; compositor layers are
         * ordered by [SUBTITLE_Z]. Subtitle depth / float-forward is BL21.
         */
        const val SUBTITLE_SURFACE_RAISE_M = 0.002f

        /** Mirrors upstream's 2D condition for the libass overlay (`ExoPlayerSurface` → `syncLibassOverlay`). */
        fun wantsAssOverlay(ui: PlayerUiState): Boolean =
            ui.useLibass && ui.libassRenderMode == LibassRenderMode.OVERLAY
    }
}

/** Upstream's styled subtitle overlay on the session's styled cue flow (same size formula as 2D's fallback). */
@Composable
private fun StyledLayer(heightPx: Int) {
    val vm = XrPlayerControlsLink.current?.viewModel ?: return
    val ui by vm.uiState.collectAsState()
    val cues by vm.controller.styledSubtitles.cues.collectAsState()
    val style = ui.effectiveSubtitleStyle
    // HF6: same share of the frame height as on a 1080p TV (the panel is as tall as the 2D window, ~1536 dp).
    val textSizePx = TheaterSubtitlePlacement.tvTextSizePx(SUBTITLE_BASE_TEXT_SP, style.size, heightPx)
    StyledSubtitleOverlay(cues = cues, style = style, textSizePx = textSizePx, liftPx = 0f, modifier = Modifier.fillMaxSize())
}

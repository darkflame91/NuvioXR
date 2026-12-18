package com.nuvio.tv.xr.theater

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import com.nuvio.tv.xr.player.XrPlayerControlsSlot
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.XrSessionLifecycle
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.UvRect
import com.nuvio.xr.runtime.panel.PanelLayout
import com.nuvio.xr.runtime.panel.PanelRedraw
import com.nuvio.xr.runtime.panel.XrPanel

/**
 * The immersive theater of [com.nuvio.tv.xr.XrPlayerActivity] (P2.4; ARCHITECTURE.md §4, ARCHITECTURE-render.md §3.9):
 * a screen-rig screen and, raised [ScreenRig.CONTROLS_RAISE_M] in front of it over the whole screen rect, the controls
 * panel: upstream's player controls ([XrPlayerControlsSlot.PanelContent], fed by [XrPlayerControlsLink]) in a
 * transparent VirtualDisplay + Presentation ([XrPanel]) shown as a compositor layer with texture alpha.
 *
 * - Screen: a placeholder (dark grey "no frame" layer) until P2.6 hands the video over; the rig uses the default
 *   settings until the HMD menu (P3.3) persists them.
 * - Panel size: the screen's aspect at the 2D window's height in dp ([PanelLayout]), so the controls sit where they
 *   sit in 2D.
 * - Dirty redraw ([PanelRedraw]): the layer is copied only when Compose queues a frame (D37); it is submitted only
 *   after its first frame and while the controls show (plus the fade-out); the VirtualDisplay is detached while the
 *   session runs no frames.
 * - Input (P2.5): rays hit [panelSurface] ([com.nuvio.xr.runtime.math.RigSurface.intersect] → panel pixels in
 *   [panelLayout] size) and go to [panel] ([XrPanel.dispatch]), as in probe d/r.
 *
 * Main thread only.
 */
class XrTheater(
    private val activity: ComponentActivity,
    private val session: XrImmersiveSession,
    settings: ScreenRigSettings = ScreenRigSettings.DEFAULT,
) {
    private val main = Handler(Looper.getMainLooper())
    private val redraw = PanelRedraw()
    private val rig = ScreenRig(settings)
    private var started = false
    private var closed = false
    private var producerAttached = true
    private var firstFrame = false
    private var texture: XrExternalTexture? = null
    private var composeView: ComposeView? = null

    /** Whether the panel composition should exist: only while the session shows frames (VISIBLE / FOCUSED). */
    private var contentActive = false

    /** The panel (null until its texture is ready); P2.5 injects pointer events here. */
    var panel: XrPanel? = null
        private set

    /** Pixel size of the panel's VirtualDisplay. */
    var panelLayout: PanelLayout? = null
        private set

    /** Where the panel sits (raised over the whole screen); P2.5 hit-tests against it. */
    val panelSurface get() = rig.surface(UvRect.FULL, ScreenRig.CONTROLS_RAISE_M)

    private val recheck = Runnable { updatePanelLayer() }
    private val exit: () -> Unit = {
        // M1: the 2D tree shares PlayerScreen's FocusRequesters with the panel tree, and the panel is only released in
        // onDestroy (after MainActivity resumed). Dispose the panel composition first so 2D focus requests cannot
        // land on it. Posted: this runs inside a click of the panel's own tree.
        main.post {
            if (XrPlayerControlsLink.exitHandler === exit) XrPlayerControlsLink.exitHandler = null
            setContentActive(false)
            session.requestExit()
        }
    }

    /** Shows the screen and creates the panel (once). */
    fun start() {
        if (started || closed) return
        started = true
        contentActive = session.state.isVisible
        XrPlayerControlsLink.exitHandler = exit
        session.setQuad(
            XrQuad(SCREEN_QUAD, Pose.IDENTITY, 1f, 1f, XrQuad.Content.EXTERNAL_TEXTURE, NO_TEXTURE, zOrder = SCREEN_Z,
                contentWidthPx = 1920, contentHeightPx = 1080).onSurface(rig.screen),
        )
        val layout = PanelLayout.forScreen(rig.settings.aspect, XrPlayerControlsLink.current?.windowHeightDp ?: 0)
        panelLayout = layout
        XrLog.i(COMPONENT, "theater start", "panel" to "${layout.widthPx}x${layout.heightPx}", "dpi" to layout.densityDpi,
            "source" to (XrPlayerControlsLink.current != null))
        session.createExternalTexture(layout.widthPx, layout.heightPx) { onTextureReady(it, layout) }
    }

    private fun onTextureReady(tex: XrExternalTexture, layout: PanelLayout) {
        if (closed) {
            session.releaseExternalTexture(tex)
            return
        }
        texture = tex
        val created = runCatching { XrPanel(activity, tex, layout.widthPx, layout.heightPx, layout.densityDpi, transparent = true) }
        val p = created.getOrElse {
            XrLog.e(COMPONENT, "controls panel creation failed", throwable = it)
            session.releaseExternalTexture(tex)
            texture = null
            return
        }
        panel = p
        tex.onFrameAvailable = {
            tex.onFrameAvailable = null
            main.post {
                firstFrame = true
                updatePanelLayer()
            }
        }
        val view = ComposeView(p.presentation.context).apply {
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
        redraw.onContentVisible(visible, SystemClock.uptimeMillis())
        updatePanelLayer()
    }

    /** Session phase (main thread): detach the VirtualDisplay while no frames run. */
    fun onPhaseChanged(phase: XrSessionLifecycle.Phase) {
        if (closed) return
        producerAttached = PanelRedraw.producerAttached(phase)
        panel?.setProducerAttached(producerAttached)
        setContentActive(phase == XrSessionLifecycle.Phase.VISIBLE || phase == XrSessionLifecycle.Phase.FOCUSED)
        updatePanelLayer()
    }

    /** Creates or disposes the panel composition (idempotent; re-entering VISIBLE / FOCUSED recreates it). */
    private fun setContentActive(active: Boolean) {
        if (contentActive == active) return
        contentActive = active
        applyContentActive()
    }

    private fun applyContentActive() {
        val view = composeView ?: return
        if (contentActive && !closed) {
            view.setContent { XrPlayerControlsSlot.PanelContent { visible -> onControlsVisible(visible) } }
        } else {
            view.disposeComposition()
            redraw.onContentVisible(false, SystemClock.uptimeMillis())
        }
    }

    private fun updatePanelLayer() {
        main.removeCallbacks(recheck)
        val tex = texture ?: return
        if (closed) return
        val now = SystemClock.uptimeMillis()
        val visible = producerAttached && redraw.layerVisible(firstFrame, now)
        val layout = panelLayout ?: return
        session.setQuad(
            XrQuad(PANEL_QUAD, Pose.IDENTITY, 1f, 1f, XrQuad.Content.EXTERNAL_TEXTURE, tex.id, zOrder = PANEL_Z,
                visible = visible, contentWidthPx = layout.widthPx, contentHeightPx = layout.heightPx,
                layerFilter = XrQuad.LayerFilter.SUPER_SAMPLING, textureAlpha = true).onSurface(panelSurface),
        )
        redraw.nextChangeAtMs(now)?.let { main.postAtTime(recheck, it) }
    }

    /** Activity destroyed: release the panel, its texture and the layers. */
    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(recheck)
        if (XrPlayerControlsLink.exitHandler === exit) XrPlayerControlsLink.exitHandler = null
        contentActive = false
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
        const val SCREEN_QUAD = 100
        const val PANEL_QUAD = 101
        const val SCREEN_Z = 0
        const val PANEL_Z = 20
        /** No external texture has this id: the screen shows the "no frame" dark grey until P2.6 binds the video. */
        const val NO_TEXTURE = -1
    }
}

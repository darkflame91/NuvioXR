package com.nuvio.tv.xr.theater

import android.widget.FrameLayout
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.nuvio.tv.R
import com.nuvio.tv.libass.media.AssHandler
import com.nuvio.tv.libass.media.widget.AssSubtitleSurfaceView
import com.nuvio.tv.ui.screens.player.getAssHandlerCompat
import com.nuvio.tv.ui.screens.player.libassOverlayMargins
import com.nuvio.tv.ui.screens.player.transformedChildBoundsInParent
import com.nuvio.xr.runtime.XrLog

/**
 * P2.7 (ARCHITECTURE-render-subtitles.md SU-5): access to the session player's libass handler (upstream's
 * `nuvio-libass` AAR, via upstream's `getAssHandlerCompat`) for the theater. No upstream change.
 */
internal object XrAssLink {
    private const val COMPONENT = "theater-subs"
    @Volatile private var marginsWarned = false
    @Volatile private var listenerWarned = false

    fun handler(player: ExoPlayer?): AssHandler? = player?.getAssHandlerCompat()

    private val marginsField by lazy {
        runCatching { AssHandler::class.java.getDeclaredField("margins").apply { isAccessible = true } }.getOrNull()
    }

    /** The margins the handler holds (private int[] top, bottom, left, right; no getter), or null when unknown. */
    fun margins(handler: AssHandler): IntArray? {
        val margins = runCatching { marginsField?.get(handler) as? IntArray }.getOrNull()
        if (margins == null && !marginsWarned) {
            marginsWarned = true
            XrLog.w(COMPONENT, "libass margins not readable; the 2D window taking them back is not detected")
        }
        return margins
    }

    /**
     * The handler's own frame-metadata listener (private field; ExoPlayer has one listener slot, which the theater
     * takes for refresh rate, colour and MV eye tags, D70). [TheaterVideo] forwards to it while attached and puts it
     * back on detach, so libass keeps frame-accurate timing in the theater and after it. Null when the field is not
     * there (other AAR version): libass then uses its 500 ms position-renderer fallback, as before. Minified builds
     * keep both reflected names (src/xr/proguard-rules-xr.pro).
     */
    fun frameListener(handler: AssHandler): VideoFrameMetadataListener? = runCatching {
        AssHandler::class.java.getDeclaredField("videoFrameMetadataListener").apply { isAccessible = true }
            .get(handler) as? VideoFrameMetadataListener
    }.getOrNull().also {
        if (it == null && !listenerWarned) {
            listenerWarned = true
            XrLog.w(COMPONENT, "libass frame listener not found; libass uses its position fallback in the theater")
        }
    }
}

/**
 * P2.7 libass OVERLAY mode in the theater (SU-5): while [update] is called with `wanted = true`, an
 * [AssSubtitleSurfaceView] in the subtitle panel ([container]) takes the handler's frame callback, overlay size,
 * margins (the displayed video rect in the panel) and, for frame-packed 3D, the eye's storage size. [release] gives
 * everything back to the 2D window's overlay (recomputed like upstream's `syncLibassOverlayGeometry`).
 * Main thread only.
 */
internal class TheaterAssOverlay(
    private val container: FrameLayout,
    private val windowView: () -> PlayerView?,
) {
    private var handler: AssHandler? = null
    private var player: ExoPlayer? = null
    private var view: AssSubtitleSurfaceView? = null
    /** The handler's track the view was last drawn for. */
    private var drawnTrack: Any? = null
    private var previousCallback: ((Long, Long) -> Unit)? = null
    private val callback: (Long, Long) -> Unit = { presentationTimeUs, releaseTimeNs ->
        view?.requestRender(presentationTimeUs, releaseTimeNs)
    }
    private var panelW = 0
    private var panelH = 0
    private var margins: TheaterSubtitlePlacement.Margins? = null
    private var storage: Pair<Int, Int>? = null
    private var storageOverridden = false

    val active: Boolean get() = handler != null

    /** Panel size, video rect margins and stereo storage size (null = the player's own size). */
    fun setGeometry(panelW: Int, panelH: Int, margins: TheaterSubtitlePlacement.Margins?, storage: Pair<Int, Int>?) {
        if (panelW == this.panelW && panelH == this.panelH && margins == this.margins && storage == this.storage) return
        this.panelW = panelW
        this.panelH = panelH
        this.margins = margins
        this.storage = storage
        applyGeometry()
    }

    /** Per frame: follow the current player's handler, keep the callback and geometry (others may reset them). */
    fun update(player: ExoPlayer?, wanted: Boolean) {
        // BL33: only while an ASS / SSA track is on. An empty overlay costs three panel-sized buffers, a layer swapchain and a
        // redraw per film picture.
        val h = if (wanted) XrAssLink.handler(player)?.takeIf { it.track != null } else null
        if (h !== handler) {
            release()
            if (h != null) take(h, player)
            return
        }
        if (h == null) return
        if (h.videoFrameCallback !== callback) {
            // The 2D window bound a new overlay meanwhile: keep its callback for the restore and take it back.
            previousCallback = h.videoFrameCallback
            h.videoFrameCallback = callback
        }
        val size = h.surfaceSize
        val st = storage
        // BL27: the 2D window can be the panel's size, so only its margins tell that it took the geometry back.
        if (size.width != panelW || size.height != panelH || margins?.differsFrom(XrAssLink.margins(h)) == true ||
            (st != null && (h.videoSize.width != st.first || h.videoSize.height != st.second))) {
            applyGeometry()
        } else if (st == null && storageOverridden) {
            applyGeometry()
        }
        // An add-on track arrives after its download; upstream invalidates only the 2D views, so while paused nothing
        // else redraws this one.
        val track = h.track
        if (track !== drawnTrack) {
            drawnTrack = track
            view?.invalidateSubtitles()
        }
    }

    private fun take(h: AssHandler, player: ExoPlayer?) {
        val created = runCatching { AssSubtitleSurfaceView(container.context, h) }.getOrElse {
            XrLog.e(COMPONENT, "libass overlay creation failed", throwable = it)
            return
        }
        handler = h
        this.player = player
        previousCallback = h.videoFrameCallback
        view = created
        h.videoFrameCallback = callback
        container.addView(created, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        applyGeometry()
        XrLog.i(COMPONENT, "libass overlay on the theater", "panel" to "${panelW}x$panelH", "margins" to margins,
            "storage" to storage, "had2d" to (previousCallback != null))
    }

    private fun applyGeometry() {
        val h = handler ?: return
        if (panelW <= 0 || panelH <= 0) return
        runCatching {
            h.setOverlaySurfaceSize(panelW, panelH)
            margins?.let {
                h.setMargins(it.top, it.bottom, it.left, it.right)
                h.setUseMargins(false)
            }
            val st = storage
            if (st != null) {
                h.setVideoSize(st.first, st.second)
                storageOverridden = true
            } else if (storageOverridden) {
                restorePlayerVideoSize(h)
            }
            view?.invalidateSubtitles()
        }.onFailure { XrLog.w(COMPONENT, "libass geometry failed", throwable = it) }
    }

    private fun restorePlayerVideoSize(h: AssHandler) {
        storageOverridden = false
        val size = player?.videoSize ?: return
        if (size.width > 0 && size.height > 0) h.setVideoSize(size.width, size.height)
    }

    /** Gives the handler back to the 2D window (idempotent). */
    fun release() {
        val h = handler ?: return
        handler = null
        if (h.videoFrameCallback === callback) h.videoFrameCallback = previousCallback
        val had2d = previousCallback != null
        previousCallback = null
        view?.let { container.removeView(it) }
        view = null
        runCatching { restoreWindow(h) }.onFailure { XrLog.w(COMPONENT, "libass restore failed", throwable = it) }
        player = null
        XrLog.i(COMPONENT, "libass overlay back to the window", "had2d" to had2d)
    }

    /** The 2D overlay's size and margins, as upstream's `syncLibassOverlayGeometry` computes them. */
    private fun restoreWindow(h: AssHandler) {
        if (storageOverridden) restorePlayerVideoSize(h)
        val pv = windowView()?.takeIf { it.player === player } ?: return
        val overlay = pv.findViewById<FrameLayout>(R.id.libass_overlay_container_gl) ?: return
        if (overlay.width <= 0 || overlay.height <= 0) return
        h.setOverlaySurfaceSize(overlay.width, overlay.height)
        val frame = pv.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
        frame?.let(::transformedChildBoundsInParent)?.let { libassOverlayMargins(overlay.width, overlay.height, it) }?.let {
            h.setMargins(it.top, it.bottom, it.left, it.right)
            h.setUseMargins(false)
        }
        for (i in 0 until overlay.childCount) (overlay.getChildAt(i) as? AssSubtitleSurfaceView)?.invalidateSubtitles()
    }

    private companion object {
        const val COMPONENT = "theater-subs"
    }
}

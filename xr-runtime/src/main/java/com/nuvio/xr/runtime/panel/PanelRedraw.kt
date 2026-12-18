package com.nuvio.xr.runtime.panel

import com.nuvio.xr.runtime.XrSessionLifecycle

/**
 * When a UI panel costs anything (P2.4, "dirty redraw"). Pure, JVM-tested in PanelRedrawTest.
 *
 * - The layer copy already runs only when the VirtualDisplay queues a new frame (D37: a layer is refilled only on a
 *   new texture frame), and Compose queues one only when the UI changed. On top of that:
 * - [layerVisible]: the panel's quad is submitted only once its first frame arrived (else the compositor would show
 *   the "no frame" grey) and while its content is visible, plus [hideDelayMs] after it was hidden so a fade-out
 *   animation can finish. A hidden quad is not submitted at all (no compositor cost, no copies).
 * - [producerAttached]: the VirtualDisplay renders into the texture only while the session runs frames. While it is
 *   stopped (sleep, background, exiting) nobody latches the SurfaceTexture, so the display's surface is detached
 *   (VirtualDisplay.setSurface(null)) and nothing can block on a full buffer queue (ARCHITECTURE.md §4).
 */
class PanelRedraw(private val hideDelayMs: Long = DEFAULT_HIDE_DELAY_MS) {

    private var contentVisible = false
    private var hiddenAtMs = Long.MIN_VALUE

    /** The content reported visible / hidden at [nowMs]. */
    fun onContentVisible(visible: Boolean, nowMs: Long) {
        if (contentVisible && !visible) hiddenAtMs = nowMs
        contentVisible = visible
    }

    /** Whether the quad layer is submitted at [nowMs]. */
    fun layerVisible(hasFrame: Boolean, nowMs: Long): Boolean =
        hasFrame && (contentVisible || (hiddenAtMs != Long.MIN_VALUE && nowMs - hiddenAtMs < hideDelayMs))

    /** When [layerVisible] changes next without new input (end of the fade-out), or null. */
    fun nextChangeAtMs(nowMs: Long): Long? {
        if (contentVisible || hiddenAtMs == Long.MIN_VALUE) return null
        val end = hiddenAtMs + hideDelayMs
        return if (end > nowMs) end else null
    }

    companion object {
        /** Upstream's controls fade is 200 ms; a margin for the last frame to arrive. */
        const val DEFAULT_HIDE_DELAY_MS = 400L

        /** Whether the panel's producer may render into its texture in this session phase. */
        fun producerAttached(phase: XrSessionLifecycle.Phase): Boolean = when (phase) {
            XrSessionLifecycle.Phase.STARTING,
            XrSessionLifecycle.Phase.RESUMING,
            XrSessionLifecycle.Phase.HIDDEN,
            XrSessionLifecycle.Phase.VISIBLE,
            XrSessionLifecycle.Phase.FOCUSED -> true
            else -> false
        }
    }
}

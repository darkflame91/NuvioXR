package com.nuvio.tv.xr.player

/**
 * P2.14: whether what BACK would have closed in the theater (controls, skip button, next-episode card, a menu) went away by itself
 * just now. The viewer who presses B then meant to close it, not to leave the film. What a BACK, a click or a key closed does not
 * count: the next B leaves at once. Pure (JVM-tested), main thread, times in `uptimeMillis`.
 */
internal class XrBackTarget {
    private var open = false
    private var goneAtMs: Long? = null
    private var actAtMs: Long? = null

    /** The viewer pressed something in the theater. */
    fun onAct(nowMs: Long) {
        actAtMs = nowMs
    }

    /** [open]: BACK would close something now. */
    fun onChange(open: Boolean, nowMs: Long) {
        val wasOpen = this.open
        this.open = open
        val byViewer = actAtMs.let { it != null && nowMs - it < ACT_MS }
        goneAtMs = if (wasOpen && !open && !byViewer) nowMs else null
    }

    fun justGone(nowMs: Long): Boolean = goneAtMs.let { it != null && nowMs - it < JUST_GONE_MS }

    /** One BACK was spent on it; the next one leaves. */
    fun spend() {
        goneAtMs = null
    }

    fun reset() {
        open = false
        goneAtMs = null
    }

    companion object {
        /** From the start of the fade (0.2 s). */
        const val JUST_GONE_MS = 500L
        const val ACT_MS = 500L
    }
}

package com.nuvio.tv.xr.input

/**
 * The theater gets BACK from two sources: the OpenXR B/Y action, and a system KEYCODE_BACK that the headset may send
 * for the same Y press. A BACK from one source within [windowMs] of an accepted BACK from the other is the same press
 * and is dropped; repeated presses on one source always count. Pure, main thread.
 */
class XrBackDedup(private val windowMs: Long = DEFAULT_WINDOW_MS) {
    enum class Source { XR_ACTION, SYSTEM_KEY }

    private var lastSource: Source? = null
    private var lastAtMs = 0L

    /** Whether this BACK should act. */
    fun accept(source: Source, nowMs: Long): Boolean {
        val previous = lastSource
        if (previous != null && previous != source && nowMs - lastAtMs in 0..windowMs) {
            // The other source already acted for this press; forget it so a later press on either source counts.
            lastSource = null
            return false
        }
        lastSource = source
        lastAtMs = nowMs
        return true
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 400L
    }
}

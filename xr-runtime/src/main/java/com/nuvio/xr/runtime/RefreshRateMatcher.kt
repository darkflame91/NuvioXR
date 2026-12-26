package com.nuvio.xr.runtime

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Display refresh-rate selection for content frame-rate matching (P2.9, ARCHITECTURE-render §3.10). Pure logic.
 *
 * Rule: rates above [MAX_HZ] (120) are never asked for. Among the rest, take the smallest one >= [MIN_HZ] (72) that is an
 * integer multiple of the content fps within [TOLERANCE] (0.5 %, so 23.976 -> 72, 29.97 -> 90, 59.94 -> 120, 25 -> 75/100
 * if offered). If none is, the highest exact multiple below 72 (60 for 30 fps); if there is no exact multiple at all, the
 * highest rate from 72 up (smallest judder). Unknown fps (null, <= 0, NaN, infinite), or no rate that fits these rules (an
 * empty list, only rates above 120, only rates below 72 that are no multiple): null, "do not request, keep the current rate".
 */
object RefreshRateSelector {
    const val MIN_HZ = 72f
    const val MAX_HZ = 120f
    const val TOLERANCE = 0.005

    fun select(contentFps: Double?, supportedHz: List<Float>): Float? {
        if (contentFps == null || !contentFps.isFinite() || contentFps <= 0.0) return null
        // NaN fails both comparisons; the margin allows for a runtime that reports 120.000x.
        val rates = supportedHz.filter { it > 0f && it <= MAX_HZ + 0.01f }.sorted()
        val exact = rates.filter { isMultiple(it.toDouble(), contentFps) }
        return exact.firstOrNull { it >= MIN_HZ } ?: exact.lastOrNull() ?: rates.lastOrNull { it >= MIN_HZ }
    }

    private fun isMultiple(hz: Double, fps: Double): Boolean {
        val k = (hz / fps).roundToInt()
        if (k < 1) return false
        val target = k * fps
        return abs(hz - target) / target <= TOLERANCE
    }
}

/**
 * Applies [RefreshRateSelector] to a session. Call [onContentFps] whenever the playing video's frame rate is known
 * (any thread; repeated calls with the same resulting rate send no request). Leaving immersive needs no restore: the
 * rate belongs to the XR session and the runtime default applies again when it ends.
 */
class RefreshRateMatcher(private val session: XrImmersiveSession) {
    private var lastRequestedHz: Float? = null
    private var lastFps: Float? = null

    @Synchronized
    fun onContentFps(fps: Float?) {
        // Called with every frame's metadata: skip the JNI query and the selection while the fps is unchanged.
        if (fps == lastFps && lastRequestedHz != null) return
        val rates = session.displayRefreshRates() ?: return
        val hz = RefreshRateSelector.select(fps?.toDouble(), rates.supportedHz) ?: return
        if (hz == lastRequestedHz) {
            lastFps = fps
            return
        }
        lastRequestedHz = hz
        lastFps = fps
        XrLog.i("RefreshRateMatcher", "matching content fps", "fps" to fps, "hz" to hz, "supported" to rates.supportedHz)
        session.requestDisplayRefreshRate(hz)
    }
}

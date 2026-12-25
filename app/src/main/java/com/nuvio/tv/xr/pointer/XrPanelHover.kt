package com.nuvio.tv.xr.pointer

/**
 * P2.12: whether the theater's pointer is over something that takes a click, for the look of its cursor. The panel's tap
 * layer fills it in from its own hover search and searches once more only where that did not look ([needsLook]).
 * Main thread; [clickable] from any thread.
 */
object XrPanelHover {
    /** Travel (dp) before an empty place is looked at again. */
    private const val STEP_DP = 8f
    /** What is under a resting pointer may change. */
    private const val VALID_MS = 500L

    @Volatile
    var clickable = false
        private set

    private var bounds: XrBounds? = null
    private var stepPx = STEP_DP
    private var lookedX = Float.NaN
    private var lookedY = Float.NaN
    private var lookedMs = 0L

    internal fun onAttach(density: Float) {
        stepPx = STEP_DP * density
        onExit()
    }

    /** A search at ([x], [y]) found something clickable that covers [target], or nothing (null). */
    internal fun onLook(target: XrBounds?, x: Float, y: Float, nowMs: Long) {
        bounds = target
        lookedX = x
        lookedY = y
        lookedMs = nowMs
        clickable = target != null
    }

    internal fun onExit() = onLook(null, Float.NaN, Float.NaN, 0L)

    /** Whether ([x], [y]) needs a search: outside the last target, [STEP_DP] away from an empty place, or [VALID_MS] later. */
    internal fun needsLook(x: Float, y: Float, nowMs: Long): Boolean {
        if (nowMs - lookedMs >= VALID_MS) return true
        bounds?.let { return !it.contains(x, y) }
        val dx = x - lookedX
        val dy = y - lookedY
        // NaN (nothing looked at yet) counts as far.
        return !(dx * dx + dy * dy < stepPx * stepPx)
    }
}

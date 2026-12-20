package com.nuvio.xr.runtime.depth

/**
 * P3.5b adaptive inference pacing (ARCHITECTURE-render-zipdepth.md ZD-7), pure (JVM-tested). One inference is in
 * flight at a time; after each, the worker waits [delayMs] before asking for the next capture so that:
 * - the rate never exceeds [maxHz];
 * - the inference duty cycle stays ≤ [duty] (≤ [slowDuty] when the mean of the last [window] runs is over [slowMs], or
 *   the device reports moderate thermal status), leaving the cores to the decoder, audio and the compositor;
 * - [Mode.DEGRADED] (mean over [degradedMs], or severe thermal status): the caller shows the prior and the worker
 *   rests [cooldownMs] before trying again with a fresh window.
 * Thermal levels are android.os.PowerManager THERMAL_STATUS_* values (0 = none, -1 = unknown).
 */
class DepthPacer(
    private val maxHz: Float = 15f,
    private val duty: Float = 0.6f,
    private val slowDuty: Float = 0.33f,
    private val slowMs: Float = 250f,
    private val degradedMs: Float = 500f,
    private val window: Int = 10,
    val cooldownMs: Long = 30_000L,
) {
    enum class Mode { NORMAL, SLOW, DEGRADED }

    private val recent = ArrayDeque<Float>()
    private var warmedUp = false

    /** Mean of the last [window] inference times (ms), 0 before the first. */
    val meanMs: Float get() = if (recent.isEmpty()) 0f else recent.sum() / recent.size

    /** Records one inference time and returns the mode for the next step. */
    fun record(inferenceMs: Float, thermalStatus: Int = 0): Mode {
        if (!warmedUp) {  // the first run of a session (allocation, page faults) is not representative
            warmedUp = true
            return mode(thermalStatus)
        }
        recent.addLast(inferenceMs.coerceAtLeast(0f))
        while (recent.size > window) recent.removeFirst()
        return mode(thermalStatus)
    }

    fun mode(thermalStatus: Int = 0): Mode {
        // A few samples first: one slow run must not change the mode.
        val mean = if (recent.size >= MIN_SAMPLES) meanMs else 0f
        return when {
            thermalStatus >= THERMAL_SEVERE || mean > degradedMs -> Mode.DEGRADED
            thermalStatus >= THERMAL_MODERATE || mean > slowMs -> Mode.SLOW
            else -> Mode.NORMAL
        }
    }

    /** Wait (ms) after an inference of [lastMs] before the next capture request, for [mode]. */
    fun delayMs(lastMs: Float, mode: Mode): Long {
        if (mode == Mode.DEGRADED) return cooldownMs
        val d = if (mode == Mode.SLOW) slowDuty else duty
        val dutyWait = lastMs * (1f / d - 1f)
        val rateWait = 1000f / maxHz - lastMs
        return maxOf(dutyWait, rateWait, 0f).toLong()
    }

    /** Forgets the window (after a cool-down or a restart). */
    fun reset() = recent.clear()

    companion object {
        const val MIN_SAMPLES = 3
        const val THERMAL_MODERATE = 2  // PowerManager.THERMAL_STATUS_MODERATE
        const val THERMAL_SEVERE = 3    // PowerManager.THERMAL_STATUS_SEVERE
    }
}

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
    private val maxHz: Float = DEFAULT_MAX_HZ,
    private val duty: Float = DEFAULT_DUTY,
    private val slowDuty: Float = 0.33f,
    private val slowMs: Float = SLOW_MS,
    private val degradedMs: Float = DEGRADED_MS,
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

    /**
     * Wait (ms) after an inference of [lastMs] before the next capture request, for [mode]. BL52: [captureMs] = how long
     * a request takes until its picture is here (the next film picture, the copy, the readback; the worker idles
     * meanwhile): asked for that much earlier, the next inference starts when the pause is over, not later. BL52 b:
     * [share] of the duty is used ([DepthYield]); that never makes the pause longer than [MAX_SHARE_PAUSE_MS].
     */
    fun delayMs(lastMs: Float, mode: Mode, captureMs: Float = 0f, share: Float = 1f): Long {
        if (mode == Mode.DEGRADED) return cooldownMs
        val d = if (mode == Mode.SLOW) minOf(slowDuty, duty) else duty
        fun pause(duty: Float): Long = maxOf(maxOf(lastMs * (1f / duty - 1f), 1000f / maxHz - lastMs) - captureMs, 0f).toLong()
        val normal = pause(d)
        return if (share >= 1f) normal else maxOf(normal, minOf(pause(d * share), MAX_SHARE_PAUSE_MS))
    }

    /** Forgets the window (after a cool-down or a restart). */
    fun reset() = recent.clear()

    companion object {
        const val DEFAULT_DUTY = 0.6f
        /** BL52: the pace of int8 models: short runs, so the pauses between them stay short too. */
        const val INT8_DUTY = 0.75f
        private const val SLOW_MS = 250f
        private const val DEGRADED_MS = 500f

        /**
         * The pacer for a model whose input has [pixels] pixels. The limits were set for 384 x 224: a larger input takes
         * longer on an idle device too, and that alone is no reason to slow down or give up.
         */
        fun forModel(pixels: Int, duty: Float, maxHz: Float): DepthPacer {
            val scale = (pixels / (384f * 224f)).coerceIn(1f, 2f)
            val slow = SLOW_MS * scale
            return DepthPacer(maxHz = maxHz, duty = duty, slowMs = slow, degradedMs = maxOf(DEGRADED_MS, slow * 1.5f))
        }

        const val DEFAULT_MAX_HZ = 15f
        const val MAX_SHARE_PAUSE_MS = 1_000L
        const val MIN_SAMPLES = 3
        const val THERMAL_MODERATE = 2  // PowerManager.THERMAL_STATUS_MODERATE
        const val THERMAL_SEVERE = 3    // PowerManager.THERMAL_STATUS_SEVERE
    }
}

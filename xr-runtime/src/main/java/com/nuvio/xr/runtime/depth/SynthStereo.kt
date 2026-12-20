package com.nuvio.xr.runtime.depth

import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * P3.5 2D to 3D (notes:ARCHITECTURE-render-zipdepth ZD-4). [halfShift] = P / 2 in eye-image widths (P = the
 * total parallax range over nearness 0 … 1), [convergence] = the nearness c that lies on the screen plane. Screen
 * parallax of nearness z: p(z) = P · (c − z) (positive = behind the screen); the left eye shows x − p/2, the right
 * x + p/2 (native QuadDesc::synthShift / synthConvergence).
 */
data class SynthStereo(val halfShift: Float, val convergence: Float = DEFAULT_CONVERGENCE) {
    /** Screen parallax (fraction of the width) of a point with nearness [z]: P · (c − z). */
    fun parallax(z: Float): Float = 2f * halfShift * (convergence - z)

    /** Horizontal displacement of nearness [z] in eye [eye] (0 = left, 1 = right), fraction of the width. */
    fun eyeShift(z: Float, eye: Int): Float = if (eye == 0) -parallax(z) / 2f else parallax(z) / 2f

    /**
     * P3.5c depth strength: the parallax scaled by [factor] (1 = the comfort-limited default). Applied after the
     * [forScreen] caps on purpose, so a factor above 1 may exceed them (the user's experiment, D84).
     */
    fun scaled(factor: Float): SynthStereo =
        if (!factor.isFinite() || factor <= 0f || factor == 1f) this else copy(halfShift = halfShift * factor)

    companion object {
        const val DEFAULT_CONVERGENCE = 0.5f
        /** Comfort budget: total disparity range in degrees of visual angle (the "1° rule"). */
        const val COMFORT_RANGE_DEG = 1.0f
        /** Uncrossed (behind-screen) parallax cap in metres: below the interocular distance, so eyes never diverge. */
        const val MAX_UNCROSSED_M = 0.063f
        /** Hard cap on P as a fraction of the width (artefacts of the warp grow with it). */
        const val MAX_RANGE_FRACTION = 0.03f

        /**
         * The comfort-limited synthesis for a screen [screenWidthM] wide at [distanceM]: P = D · tan(range) / W, then
         * capped so the uncrossed parallax c · P · W stays ≤ [MAX_UNCROSSED_M] and P ≤ [MAX_RANGE_FRACTION]. Null for
         * invalid geometry.
         */
        fun forScreen(
            screenWidthM: Float,
            distanceM: Float,
            convergence: Float = DEFAULT_CONVERGENCE,
            rangeDeg: Float = COMFORT_RANGE_DEG,
        ): SynthStereo? {
            if (!screenWidthM.isFinite() || !distanceM.isFinite() || screenWidthM <= 0f || distanceM <= 0f) return null
            if (!rangeDeg.isFinite() || rangeDeg <= 0f) return null
            val c = if (convergence.isFinite()) convergence.coerceIn(0f, 1f) else DEFAULT_CONVERGENCE
            var range = distanceM * tan(Math.toRadians(rangeDeg.toDouble())).toFloat() / screenWidthM
            if (c > 0f) range = min(range, MAX_UNCROSSED_M / (c * screenWidthM))
            range = max(0f, min(range, MAX_RANGE_FRACTION))
            return if (range > 0f) SynthStereo(range / 2f, c) else null
        }
    }
}

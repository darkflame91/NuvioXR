package com.nuvio.xr.runtime.math

import kotlin.math.max

/**
 * P3.6 (D108): how the depth of a film with its own two views is stretched or flattened around the screen plane.
 *
 * [gain] multiplies the distance that a point seems to have from the screen: 0 = flat, 1 = as filmed, 2 = twice as far in
 * front of it or behind it. What lies on the screen stays there. The way between a point's two pictures (parallax, as a share
 * of the film's width, + = behind the screen) follows from it without the viewing distance: a point with parallax p seems
 * `D * p / (e - p)` behind a screen D away, so g times that needs `g * p * e / (e + (g - 1) * p)`.
 *
 * [farShare]: the eye distance e as a share of the film's width: a point with that parallax is infinitely far away.
 * [nearLimit]: the nearest a point may be brought, as a share of the way from the screen to the viewer.
 *
 * Off the plain formula, on purpose:
 * - Behind the screen by more than the viewer is in front of it, less than 1 shrinks the parallax itself. A sky at infinity
 *   would otherwise stay there at every gain above 0 and jump to the screen at 0.
 * - Parallax beyond [farShare] turns the eyes outwards already; more than 1 leaves it as it is, so it never gets worse.
 * - In front, the last quarter of [nearLimit] is approached ever more slowly. What the film shows nearer stays as filmed.
 *
 * TWIN: `rangeMap` (shader) and `RangeMap` in depth_range.cpp. Change them together; xr-scripts/depthpreview measures the result
 * against the same rule written in metres.
 */
data class DepthRange(val gain: Float, val farShare: Float, val nearLimit: Float) {
    /** The parallax to show instead of [parallax] (shares of the film's width, + = behind the screen). */
    fun map(parallax: Float): Float {
        if (gain == 1f || farShare <= 0f || !parallax.isFinite()) return parallax
        val u = parallax / farShare
        val out = when {
            u >= 0f && gain < 1f -> if (u <= 0.5f) gain * u / (1f - (1f - gain) * u) else u * 2f * gain / (1f + gain)
            u >= 0f -> if (u >= 1f) u else gain * u / (1f + (gain - 1f) * u)
            else -> {
                val near = -u / (1f - u)  // share of the way from the screen to the viewer
                var t = gain * near
                val soft = 0.75f * nearLimit
                if (gain > 1f && t > soft) {
                    t = max(near, soft + (nearLimit - soft) * (1f - kotlin.math.exp(-(t - soft) / (nearLimit - soft))))
                }
                -t / (1f - t)
            }
        }
        return out * farShare
    }

    /** For a layer that floats [shiftM] per eye in front of a film [widthM] wide (as `XrQuad.eyeShiftM`): the same at this depth. */
    fun eyeShiftM(shiftM: Float, widthM: Float): Float =
        if (widthM > 0f && shiftM.isFinite()) -map(-2f * shiftM / widthM) * widthM / 2f else shiftM

    companion object {
        const val MAX_GAIN = 2f

        /** Never nearer than a third of the way to the viewer is left. */
        const val MAX_NEAR = 2f / 3f

        /** The most that the eyes may have to turn inwards from the screen for what is enlarged: 2 degrees, in radians. */
        const val MAX_TURN_RAD = 0.0349f

        /**
         * For a film [widthM] wide whose edge seems [distanceM] away. [eyeShiftM] (`XrQuad.eyeShiftM`) has moved the whole film
         * nearer: more parallax than the eye distance is then left until infinity. Null = as filmed, nothing to do.
         */
        fun forFilm(gain: Float, widthM: Float, distanceM: Float, eyeDistanceM: Float, eyeShiftM: Float = 0f): DepthRange? {
            if (!gain.isFinite() || gain == 1f || !(widthM > 0f) || !(distanceM > 0f) || !widthM.isFinite() || !distanceM.isFinite()) return null
            val parallel = eyeDistanceM + 2f * max(0f, eyeShiftM)
            val filmDistance = distanceM * eyeDistanceM / parallel
            val turn = MAX_TURN_RAD * filmDistance / parallel
            return DepthRange(gain.coerceIn(0f, MAX_GAIN), parallel / widthM, minOf(MAX_NEAR, turn / (1f + turn)))
        }
    }
}

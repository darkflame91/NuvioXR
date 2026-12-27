package com.nuvio.xr.runtime.math

import kotlin.math.max

/**
 * P3.6 (D108, D123): how the depth of a film with its own two views is flattened ([gain] below 1) or deepened (above 1).
 *
 * Parallax = the way between a point's two pictures as a share of the film's width, + = behind the screen. [farShare]: the
 * eye distance e as such a share: a point with that parallax is infinitely far away.
 *
 * **Flatter, 0 to 1:** [gain] multiplies the distance that a point seems to have from the screen; 0 = flat. What lies on the
 * screen stays there. A point with parallax p seems `D * p / (e - p)` behind a screen D away, so g times that needs
 * `g * p * e / (e + (g - 1) * p)`. Behind the screen by more than the viewer is in front of it, the parallax itself shrinks: a
 * sky at infinity would otherwise stay there at every gain above 0 and jump to the screen at 0.
 *
 * **Deeper, above 1:** infinity stays and all else comes nearer, so that the layers of a scene lie [gain] times as far apart for
 * the eyes: `p' = e - g (e - p)`. The screen plane comes nearer too, by `(g - 1) e`. That part is the same for the whole
 * picture, so it is no matter of [map]: the film's layers move ([frameShiftM]), its frame with it. Nothing new is cut by the
 * picture's edges, and subtitles and controls that move alike stay in front. [map] gives what is left within the frame, `g p`:
 * - Beyond infinity the film turns the eyes outwards already: it stays exactly as it is, never worse.
 * - In front of the frame the gain fades out, half of it at [nearLimit] (a share of the way from the frame to the viewer) and
 *   nearly all of it far beyond: what a film shows very near only goes along with the frame. It never becomes flat there.
 *
 * TWIN: `rangeMap` (shader) and `RangeMap` in depth_range.cpp. Change them together; xr-scripts/depthpreview measures the result
 * against the same rule written in metres.
 */
data class DepthRange(val gain: Float, val farShare: Float, val nearLimit: Float) {
    /** The parallax within the film's frame to show instead of [parallax] (shares of the film's width, + = behind it). */
    fun map(parallax: Float): Float {
        if (gain == 1f || farShare <= 0f || !parallax.isFinite()) return parallax
        val u = parallax / farShare
        val out = when {
            gain > 1f -> when {
                u >= 1f -> u + (gain - 1f)
                u >= 0f -> gain * u
                else -> {
                    val n = u * (1f - nearLimit) / nearLimit
                    u * (1f + (gain - 1f) / (1f + n * n))
                }
            }
            u >= 0f -> if (u <= 0.5f) gain * u / (1f - (1f - gain) * u) else u * 2f * gain / (1f + gain)
            else -> {
                val t = gain * -u / (1f - u)  // share of the way from the screen to the viewer
                -t / (1f - t)
            }
        }
        return out * farShare
    }

    /** How far each eye's whole picture moves towards the nose (`XrQuad.eyeShiftM`) for a film [widthM] wide, on top of its own shift. */
    fun frameShiftM(widthM: Float): Float = if (gain > 1f && widthM > 0f) (gain - 1f) * farShare * widthM / 2f else 0f

    /**
     * For a layer that floats [shiftM] per eye in front of a film [widthM] wide (as `XrQuad.eyeShiftM`): the same at this depth,
     * in front of the film's frame.
     */
    fun eyeShiftM(shiftM: Float, widthM: Float): Float =
        if (widthM > 0f && shiftM.isFinite()) -map(-2f * shiftM / widthM) * widthM / 2f else shiftM

    companion object {
        const val MAX_GAIN = 2f

        /** Never nearer than a third of the way to the viewer is left. */
        const val MAX_NEAR = 2f / 3f

        /** [nearLimit]: this much more than the frame may the eyes turn inwards; 2 degrees, in radians. */
        const val MAX_TURN_RAD = 0.0349f

        /** The most that the eyes may turn inwards from the real screen to the frame of a deeper film: 1 degree, in radians. */
        const val MAX_FRAME_TURN_RAD = 0.01745f

        /** At least this part of what is asked above 1 is given, however near or wide the screen is. */
        const val MIN_PART = 0.25f

        /**
         * For a film [widthM] wide whose edge seems [distanceM] away. [eyeShiftM] (`XrQuad.eyeShiftM`) has moved the whole film
         * nearer: more parallax than the eye distance is then left until infinity. A [gain] above 1 is what is asked for: on a
         * near screen, or where the film has moved nearer already, less of it is given, by the same part at every gain.
         * Null = as filmed, nothing to do.
         */
        fun forFilm(gain: Float, widthM: Float, distanceM: Float, eyeDistanceM: Float, eyeShiftM: Float = 0f): DepthRange? {
            if (!gain.isFinite() || gain == 1f || !(widthM > 0f) || !(distanceM > 0f) || !widthM.isFinite() || !distanceM.isFinite()) return null
            val moved = 2f * max(0f, eyeShiftM)
            val parallel = eyeDistanceM + moved
            val filmDistance = distanceM * eyeDistanceM / parallel
            val turn = MAX_TURN_RAD * filmDistance / parallel
            val part = ((MAX_FRAME_TURN_RAD * distanceM - moved) / parallel).coerceIn(MIN_PART, 1f)
            val given = if (gain > 1f) 1f + (gain.coerceAtMost(MAX_GAIN) - 1f) * part else gain.coerceAtLeast(0f)
            return DepthRange(given, parallel / widthM, minOf(MAX_NEAR, turn / (1f + turn)))
        }
    }
}

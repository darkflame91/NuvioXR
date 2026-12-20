package com.nuvio.xr.runtime

/**
 * P4.3 eye pairing rule (M1): a display frame must start with the base view, so a pair is only completed when the
 * frame just shown is of the lead (base) eye. Base and second views are evenly spaced, so a pair that starts with
 * the second view would stay one content frame out of step for good.
 */
internal object EyePairing {
    /** True if the other eye's buffer may be latched into the same display frame after a frame of [firstEye]. */
    fun mayComplete(firstEye: Int, leadEye: Int): Boolean =
        firstEye != EyeTagRing.NONE && firstEye == leadEye
}

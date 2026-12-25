package com.nuvio.tv.xr.theater

/**
 * P7.8 (D107): how far a real 3D film moves towards the viewer. Films are graded for a background about 1 % of the width
 * behind the screen. On a wide screen that is more than the distance between the eyes, which would then have to turn
 * outwards. So each eye's picture moves inwards (`XrQuad.eyeShiftM`): the film with its edges floats nearer, nothing is cut
 * off and nothing is resampled. Subtitles move with it. Always automatic: the user's row changes the depth range
 * instead ([DepthStrength]).
 *
 * All shares are parts of the film's width, both eyes together. Pure; JVM-tested.
 */
object FilmPosition {
    /** The background parallax that is parallel at most. */
    const val BACKGROUND = 0.01f

    /** Less than this cannot be seen; the film then stays exactly on the screen. */
    private const val SMALLEST = 0.001f

    /** The share for a film [widthM] wide. */
    fun share(widthM: Float): Float {
        if (!widthM.isFinite() || widthM <= 0f) return 0f
        val share = BACKGROUND - SubtitleDepth.EYE_DISTANCE_M / widthM
        return if (share < SMALLEST) 0f else share
    }

    /** `XrQuad.eyeShiftM` for a film [widthM] wide. [real3d]: both views come from the film and are on the flat or curved screen. */
    fun eyeShiftM(real3d: Boolean, widthM: Float): Float {
        val share = if (real3d) share(widthM) else 0f
        return if (share > 0f) share * widthM / 2f else 0f
    }
}

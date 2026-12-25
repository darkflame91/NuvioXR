package com.nuvio.tv.xr.theater

import java.util.Locale
import kotlin.math.floor

/**
 * P7.8 (D107): how far a real 3D film moves towards the viewer. Films are graded for a background about 1 % of the width
 * behind the screen. On a wide screen that is more than the distance between the eyes, which would then have to turn
 * outwards. So each eye's picture moves inwards (`XrQuad.eyeShiftM`): the film with its edges floats nearer, nothing is cut
 * off and nothing is resampled. Subtitles move with it.
 *
 * All shares are parts of the film's width, both eyes together. Pure; JVM-tested.
 */
object FilmPosition {
    /** The background parallax that is parallel at most without the user's help. */
    const val BACKGROUND = 0.01f

    /** Less than this cannot be seen; the film then stays exactly on the screen. */
    private const val SMALLEST = 0.001f

    /** The menu row: hundredths of a percent of the width, added to the automatic share. 0 = automatic. */
    const val STEP = 25
    const val MIN_EXTRA = -100
    const val MAX_EXTRA = 150
    private const val UNIT = 0.0001f

    /** The automatic share for a film [widthM] wide. */
    fun autoShare(widthM: Float): Float {
        if (!widthM.isFinite() || widthM <= 0f) return 0f
        val share = BACKGROUND - SubtitleDepth.EYE_DISTANCE_M / widthM
        return if (share < SMALLEST) 0f else share
    }

    /** With the user's [extra]. Never negative: behind the screen the eyes would turn outwards even more. */
    fun share(widthM: Float, extra: Int): Float =
        if (!widthM.isFinite() || widthM <= 0f) 0f
        else (autoShare(widthM) + extra.coerceIn(MIN_EXTRA, MAX_EXTRA) * UNIT).coerceAtLeast(0f)

    /** `XrQuad.eyeShiftM` for a film [widthM] wide. [real3d]: both views come from the film and are on the flat or curved screen. */
    fun eyeShiftM(real3d: Boolean, widthM: Float, extra: Int): Float {
        val share = if (real3d) share(widthM, extra) else 0f
        return if (share > 0f) share * widthM / 2f else 0f
    }

    /** The lowest [extra] that still does something on this screen. */
    private fun lowest(widthM: Float): Int =
        (floor(-autoShare(widthM) / (STEP * UNIT)).toInt() * STEP).coerceAtLeast(MIN_EXTRA)

    /** What the row shows: a title's value from a wider screen may be lower than anything possible here. */
    fun shown(widthM: Float, extra: Int): Int = extra.coerceIn(lowest(widthM), MAX_EXTRA)

    fun canStep(widthM: Float, extra: Int, up: Boolean): Boolean =
        shown(widthM, extra).let { if (up) it < MAX_EXTRA else it > lowest(widthM) }

    fun stepped(widthM: Float, extra: Int, up: Boolean): Int =
        shown(widthM, shown(widthM, extra) + if (up) STEP else -STEP)

    /** `+0.25 %`; null = automatic. */
    fun format(extra: Int): String? = if (extra == 0) null else String.format(Locale.ROOT, "%+.2f %%", extra / 100f)
}

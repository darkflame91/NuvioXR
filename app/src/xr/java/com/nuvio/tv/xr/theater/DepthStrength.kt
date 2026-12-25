package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.math.DepthRange
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * P3.6 (D108): the menu's "3D depth strength", -10 to +10. It scales how far things seem to be from the screen plane and
 * moves nothing that lies on it: -10 = flat, 0 = as filmed (2D to 3D: the comfortable depth), +10 = twice as deep.
 * Pure; JVM-tested.
 */
object DepthStrength {
    const val MIN = -10
    const val MAX = 10

    fun clamp(level: Int): Int = level.coerceIn(MIN, MAX)

    /** 0 … 2, 1 = as filmed. */
    fun gain(level: Int): Float = 1f + clamp(level) / 10f

    /** From the percentage of 2D to 3D that was stored before (100 = 0). */
    fun fromPercent(pct: Int): Int = clamp(((pct - 100) / 10f).roundToInt())

    /** `+3`, `0`, `-10`. */
    fun format(level: Int): String = if (level == 0) "0" else String.format(Locale.ROOT, "%+d", level)

    /**
     * For a film with its own two views, [widthM] wide on a screen [distanceM] away and moved nearer by [filmShiftM]
     * ([FilmPosition]). Null = as filmed.
     */
    fun forFilm(level: Int, widthM: Float, distanceM: Float, filmShiftM: Float): DepthRange? =
        DepthRange.forFilm(gain(level), widthM, distanceM, SubtitleDepth.EYE_DISTANCE_M, filmShiftM)

    /**
     * The subtitles' shift ([SubtitleDepth]) in a film shown with [range]. [byDisc]: the disc places them among the film's
     * objects, so they move with those. The user's own depth is kept in a flatter film and grows in a deeper one, so that
     * enlarged objects do not come in front of the text.
     */
    fun subtitleShiftM(shiftM: Float, byDisc: Boolean, range: DepthRange?, filmWidthM: Float): Float {
        val scaled = range?.eyeShiftM(shiftM, filmWidthM) ?: return shiftM
        return if (byDisc) scaled else max(shiftM, scaled)
    }
}

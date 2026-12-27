package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.math.DepthRange
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * P3.6 (D108, D123): the menu's "3D depth strength", -10 to +10: -10 = flat, 0 = as filmed (2D to 3D: the comfortable
 * depth). Films with their own 3D: below 0 everything moves towards the screen plane; above 0 infinity stays and the rest
 * comes nearer, up to twice the way between the layers for the eyes ([DepthRange]). 2D to 3D: 0 to 2 times the depth.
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
     * ([FilmPosition]). [inWindow]: the small window of the recommendation page; there a film never comes out of its page.
     * Null = as filmed.
     */
    fun forFilm(level: Int, widthM: Float, distanceM: Float, filmShiftM: Float, inWindow: Boolean = false): DepthRange? =
        if (inWindow && level > 0) null
        else DepthRange.forFilm(gain(level), widthM, distanceM, SubtitleDepth.EYE_DISTANCE_M, filmShiftM)

    /**
     * How far the film and what lies over it move towards the nose. [real3d]: the film has its own two views and is on the
     * flat or curved screen. [filmWidthM] is the film on the screen, [surfaceWidthM] where it shows now (the small window of
     * the recommendation page, [inWindow], or the same).
     */
    fun overlayShifts(
        real3d: Boolean, inWindow: Boolean, level: Int, filmWidthM: Float, surfaceWidthM: Float, distanceM: Float,
    ): OverlayShifts {
        val screenM = FilmPosition.eyeShiftM(real3d && !inWindow, filmWidthM)  // D107
        val range = if (real3d) forFilm(level, surfaceWidthM, distanceM, screenM, inWindow) else null
        val frameM = range?.frameShiftM(surfaceWidthM) ?: 0f
        val filmM = screenM + frameM
        return OverlayShifts(range, filmM = filmM, panelM = frameM, statsM = frameM, noticeM = filmM)
    }

    /**
     * The subtitles' shift ([SubtitleDepth]) in front of the frame of a film shown with [range]. [byDisc]: the disc places them among the film's
     * objects, so they move with those. The user's own depth is kept in a flatter film and grows in a deeper one, so that
     * enlarged objects do not come in front of the text.
     */
    fun subtitleShiftM(shiftM: Float, byDisc: Boolean, range: DepthRange?, filmWidthM: Float): Float {
        val scaled = range?.eyeShiftM(shiftM, filmWidthM) ?: return shiftM
        return if (byDisc) scaled else max(shiftM, scaled)
    }
}

/**
 * [DepthStrength.overlayShifts], each as `XrQuad.eyeShiftM`. [filmM]: the film, with its subtitles and the pointer on it.
 * [panelM], [statsM]: the frame's own move at more depth (D123). [noticeM]: a notice lies over the film itself.
 */
data class OverlayShifts(val range: DepthRange?, val filmM: Float, val panelM: Float, val statsM: Float, val noticeM: Float)

package com.nuvio.tv.xr.theater

import com.nuvio.tv.xr.view.XrEnvironmentMode
import com.nuvio.xr.runtime.XrQuad

/** P7.2 (D99): the back-glow setting. [NEUTRAL]: steady dim white; [PICTURE]: follows the colours at the picture's edges. */
enum class XrGlowMode {
    OFF,
    NEUTRAL,
    PICTURE;

    companion object {
        fun parse(name: String?): XrGlowMode? = entries.firstOrNull { it.name == name }
    }
}

/**
 * P7.2 (D99): when the film glows and how bright. The light itself is made natively (glow_layer.h), which also does every fade, so
 * the theater only says what is wanted. Pure; JVM-tested.
 */
object TheaterGlow {
    const val MIN_BRIGHTNESS_PCT = 20
    const val MAX_BRIGHTNESS_PCT = 100
    const val BRIGHTNESS_STEP_PCT = 20
    const val DEFAULT_BRIGHTNESS_PCT = 20

    /** In the home theater the light falls on the front wall, a little further behind the screen. */
    private const val HOME_WALL_GAP_M = 0.12f

    /** [environment] is the one really shown; VR video surrounds the viewer and has no edges to glow. */
    fun allowed(environment: XrEnvironmentMode, vrVideo: Boolean): Boolean = !vrVideo && environment.allowsGlow

    /** What the film's quad gets; null = no glow. */
    fun forFilm(mode: XrGlowMode, brightnessPct: Int, environment: XrEnvironmentMode, vrVideo: Boolean): XrQuad.Glow? {
        if (!allowed(environment, vrVideo)) return null
        val quadMode = when (mode) {
            XrGlowMode.OFF -> return null
            XrGlowMode.NEUTRAL -> XrQuad.Glow.Mode.NEUTRAL
            XrGlowMode.PICTURE -> XrQuad.Glow.Mode.PICTURE
        }
        val gap = if (environment == XrEnvironmentMode.HOME_THEATER) HOME_WALL_GAP_M else XrQuad.Glow.DEFAULT_GAP_M
        return XrQuad.Glow(quadMode, strength(mode, brightnessPct), gap)
    }

    /**
     * Light at the picture's edge, linear, 1 = the screen's white. Neutral light is meant to rest the eyes (5 to 10 % of white, as
     * bias lights are set); a picture is mostly far below white, so its glow needs more to be seen.
     */
    fun strength(mode: XrGlowMode, brightnessPct: Int): Float {
        val pct = clampBrightness(brightnessPct)
        return when (mode) {
            XrGlowMode.OFF -> 0f
            XrGlowMode.NEUTRAL -> 0.05f + 0.05f * (pct - MIN_BRIGHTNESS_PCT) / (MAX_BRIGHTNESS_PCT - MIN_BRIGHTNESS_PCT)
            XrGlowMode.PICTURE -> 0.6f * pct / 100f
        }
    }

    fun clampBrightness(pct: Int): Int = pct.coerceIn(MIN_BRIGHTNESS_PCT, MAX_BRIGHTNESS_PCT)

    fun steppedMode(mode: XrGlowMode, up: Boolean): XrGlowMode =
        XrGlowMode.entries.let { it[(mode.ordinal + (if (up) 1 else -1) + it.size) % it.size] }

    fun steppedBrightness(pct: Int, up: Boolean): Int = clampBrightness(pct + if (up) BRIGHTNESS_STEP_PCT else -BRIGHTNESS_STEP_PCT)
}

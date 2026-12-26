package com.nuvio.tv.xr.theater

/**
 * PQ3 (D115): the menu's "Picture sharpness", 0 to 5, for films on the screen. The headset's screen has fewer pixels than the
 * film, so the picture is always scaled down, which takes some of its finest contrast. 0 = as before; each step gives back more
 * of it, the last ones more than the film had. Pure; JVM-tested.
 */
object PictureSharpness {
    const val MIN = 0
    const val MAX = 5

    /** [com.nuvio.xr.runtime.XrQuad.sharpen] per step; the steps grow because the eye compares ratios. */
    private val AMOUNTS = floatArrayOf(0.25f, 0.55f, 0.9f, 1.4f, 2f)

    fun clamp(level: Int): Int = level.coerceIn(MIN, MAX)

    /** Null = off: the film is drawn exactly as without the setting. */
    fun amount(level: Int): Float? = if (level <= MIN) null else AMOUNTS[clamp(level) - 1]
}

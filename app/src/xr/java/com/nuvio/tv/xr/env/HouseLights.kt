package com.nuvio.tv.xr.env

/** What the player does, as far as the lights care. */
enum class FilmState {
    PLAYING,
    /** Paused by the user, or the film has ended. */
    PAUSED,
    /** Buffering, seeking, loading: says nothing, the lights stay as they are. */
    BUSY,
}

/** Seconds. The delays keep short interruptions (a seek, a menu that pauses for a moment) from moving the lights. */
data class HouseLightsTiming(
    val upDelayS: Float = 0.7f,
    val upS: Float = 1.5f,
    val downDelayS: Float = 0.3f,
    val downS: Float = 1.2f,
)

/**
 * P7.1: the eased `paused` value of a scene: 1 = house lights up (paused, ended, film not started yet), 0 = film.
 * Pure; JVM-tested. A change of mind midway turns around from where the lights are, without a jump. Only when the film
 * already runs at the very first step are the lights down at once: entering the theater in the middle of a film shows
 * no light change, while the start of a film (still loading at the first step) dims them.
 */
class HouseLights(private val timing: HouseLightsTiming = HouseLightsTiming()) {
    private var position = 1f  // linear, before easing
    private var up = true
    private var waited = 0f  // how long the film state has asked for the other direction
    private var started = false

    val value: Float get() = position * position * (3f - 2f * position)

    fun step(film: FilmState, dtS: Float): Float {
        val dt = if (dtS.isFinite()) dtS.coerceIn(0f, MAX_STEP_S) else 0f
        if (!started && film == FilmState.PLAYING) {
            up = false
            position = 0f
        }
        started = true
        if (film != FilmState.BUSY) {
            val wantUp = film == FilmState.PAUSED
            if (wantUp == up) {
                waited = 0f
            } else {
                waited += dt
                if (waited >= if (wantUp) timing.upDelayS else timing.downDelayS) {
                    up = wantUp
                    waited = 0f
                }
            }
        } else {
            waited = 0f
        }
        position = (position + if (up) dt / timing.upS else -dt / timing.downS).coerceIn(0f, 1f)
        return value
    }

    companion object {
        /** After a gap without frames (headset off) the lights go on easing instead of jumping. */
        const val MAX_STEP_S = 0.1f

        fun filmState(playWhenReady: Boolean, ready: Boolean, ended: Boolean): FilmState = when {
            ended || !playWhenReady -> FilmState.PAUSED
            ready -> FilmState.PLAYING
            else -> FilmState.BUSY
        }
    }
}

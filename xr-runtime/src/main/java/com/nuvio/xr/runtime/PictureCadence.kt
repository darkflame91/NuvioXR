package com.nuvio.xr.runtime

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * HF22: how evenly the pictures of a video stay on screen. A 24 fps film on a 72 Hz display should change every 3 display
 * frames; decoder rate and dropped frames say nothing about that. Render thread writes, the counters may be read anywhere.
 *
 * A picture counts as uneven when it stayed for another number of display frames than the film's rate asks for: more than
 * half a frame off when the rate divides the display's (24 or 23.976 at 72 Hz: 3 only), else a whole frame or more (24 at
 * 60 Hz: 2 and 3 are both right). Changes further apart than [PAUSE_NS] are pauses, seeks and stalls, which have counters
 * of their own.
 */
class PictureCadence {
    /** Picture changes that were judged. */
    @Volatile var pictures = 0L
        private set
    @Volatile var uneven = 0L
        private set
    private var lastDisplayNs = 0L

    /** A new picture is on screen from [displayNs] on. [fps]: pictures per second at the current speed, 0 = unknown. */
    fun onPicture(displayNs: Long, periodNs: Long, fps: Float) {
        val gapNs = displayNs - lastDisplayNs
        val first = lastDisplayNs == 0L
        lastDisplayNs = displayNs
        if (first || gapNs !in 1..PAUSE_NS || periodNs <= 0L || !(fps > 0f) || !fps.isFinite()) return
        val frames = (gapNs.toDouble() / periodNs).roundToLong()
        val wanted = 1e9 / periodNs / fps
        val divides = abs(wanted - wanted.roundToInt()) < WHOLE
        pictures++
        if (abs(frames - wanted) >= if (divides) 0.5 else 1.0) uneven++
    }

    companion object {
        const val PAUSE_NS = 250_000_000L
        private const val WHOLE = 0.05
    }
}

package com.nuvio.tv.xr.mvstereo

import com.nuvio.tv.xr.detect.StereoLayout
import kotlin.math.roundToLong

/**
 * HF9: a file whose video track already alternates left and right frames at twice the film rate (for example
 * "(3D) Film.mp4", AVC at 47.952 fps, no NAL 20, no layout in the name) has no MVC to rewrite, so the theater
 * played it as flat mono and each eye frame flickered across both eyes. When the name only says "3D" and the rate is
 * twice a film rate, the theater pairs those frames per display frame like a rewritten MVC track: the eye is the
 * parity of the frame's index at the track rate (presentation time x rate), the first frame being the left eye.
 * Pure helpers plus one flag set by `TheaterStereoDetection` (main thread) and read by `TheaterVideo`.
 */
object NativeFrameSequential {
    @Volatile var active: Boolean = false

    /** Unknown layout, a bare "3D" name hint (no SBS/TB tag) and a rate of 2x 24/25/30 fps. */
    fun qualifies(layout: StereoLayout, hints: List<String>, frameRate: Float): Boolean =
        layout == StereoLayout.MONO && hints.any { it.startsWith("3D (") } &&
            frameRate.isFinite() && (frameRate in 47.5f..50.5f || frameRate in 59.5f..60.1f)

    /** [MvStereoTiming.LEFT] or [MvStereoTiming.RIGHT] for the frame shown at [presentationTimeUs]. */
    fun eyeOf(presentationTimeUs: Long, frameRate: Float): Int {
        if (frameRate <= 0f || !frameRate.isFinite()) return MvStereoTiming.LEFT
        val index = (presentationTimeUs * frameRate.toDouble() / 1_000_000.0).roundToLong()
        return (index and 1L).toInt()
    }
}

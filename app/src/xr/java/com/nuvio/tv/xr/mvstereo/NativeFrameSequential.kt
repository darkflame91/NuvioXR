package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.xr.detect.StereoLayout
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * A file whose video track already alternates left and right frames at twice the film rate (e.g. "(3D) Film.mp4", AVC
 * at 47.952 fps, no NAL 20, no layout in the name) has no second view to rewrite; as flat mono each eye's frame would
 * flicker across both eyes. The theater pairs those frames like a rewritten MVC track: the eye is the parity of the
 * frame's index at the track rate, the first frame being the left eye. The index comes from the frame's time alone, so
 * seeks and dropped frames do not change it; a track with a varying frame rate cannot be shown this way.
 *
 * Either recognised ([detected]) or chosen by the viewer ([chosen]).
 */
@androidx.annotation.OptIn(UnstableApi::class)
object NativeFrameSequential {
    /** Name and rate say so ([qualifies]); set by `TheaterStereoDetection`, main thread. */
    @Volatile var detected: Boolean = false

    /** Chosen in the view menu, for a track of any name and rate; set by `XrTheater`, main thread. */
    @Volatile var chosen: Boolean = false

    val active: Boolean get() = detected || chosen

    /**
     * The view menu's answer, main thread. A choice taken back also forgets the film: paused, no frame says so. The
     * setter of [chosen] keeps it, for the theater that closes.
     */
    fun choose(value: Boolean) {
        val takenBack = chosen && !value
        chosen = value
        if (takenBack && !detected) known = null
    }

    /**
     * Unknown layout, and either a name that says "frame sequential" or a bare "3D" (no SBS/TB tag) at a rate of 2x
     * 24/25/30 fps. The rate is the container's: a TV recording has none there, and is not guessed at.
     */
    fun qualifies(layout: StereoLayout, hints: List<String>, frameRate: Float): Boolean {
        if (layout != StereoLayout.MONO || !frameRate.isFinite() || frameRate <= 0f) return false
        return hints.any { it.startsWith("FRAMESEQ (") } ||
            hints.any { it.startsWith("3D (") } && (frameRate in 47.5f..50.5f || frameRate in 59.5f..60.1f)
    }

    /**
     * [MvStereoTiming.LEFT] or [MvStereoTiming.RIGHT] for the frame shown at [presentationTimeUs]; [firstFrameUs]: the
     * time of the file's first frame.
     */
    fun eyeOf(presentationTimeUs: Long, frameRate: Float, firstFrameUs: Long = LoaderStats.current?.firstFrameUs ?: 0L): Int {
        if (frameRate <= 0f || !frameRate.isFinite()) return MvStereoTiming.LEFT
        val index = ((presentationTimeUs - firstFrameUs) * frameRate.toDouble() / 1_000_000.0).roundToLong()
        return (index and 1L).toInt()
    }

    // --- playback thread ---

    private val measured = FrameRateMeter()
    private var measuredFormat: Format? = null

    /** The track the theater shows or showed this way: the 2D window then plays its left frames only. */
    @Volatile private var known: Format? = null

    /** For each frame the theater gets of a track that is not rewritten: the rate to pair with, 0 = do not pair. */
    fun onTheaterFrame(format: Format, presentationTimeUs: Long): Float {
        known = format.takeIf { active }
        if (!active) return 0f
        if (format.frameRate <= 0f) {
            if (format !== measuredFormat) measured.reset()
            measuredFormat = format
            measured.onFrame(presentationTimeUs)
        }
        return rateOf(format)
    }

    /** The container's rate, else the one measured (transport streams carry none); 0 = not known yet. */
    fun rateOf(format: Format): Float = when {
        format.frameRate > 0f -> format.frameRate
        format === measuredFormat -> measured.rate
        else -> 0f
    }

    /** Whether the frame is one the 2D window leaves out, so that it shows one eye instead of both in turn. */
    fun windowSkips(format: Format, presentationTimeUs: Long): Boolean =
        format === known && rateOf(format).let { it > 0f && eyeOf(presentationTimeUs, it) == MvStereoTiming.RIGHT }
}

/**
 * The frame rate of a track from the times of consecutive frames. The answer is one of the usual rates: the small error
 * of a measured one would add up to a whole frame, and so swap the eyes, within minutes. Pure.
 */
internal class FrameRateMeter {
    /** 0 = not known yet. Kept once known. */
    var rate = 0f
        private set
    private var firstUs = 0L
    private var lastUs = Long.MIN_VALUE
    private var gaps = 0
    private var shortestUs = 0L
    private var longestUs = 0L
    private var wholeMs = true

    fun reset() {
        rate = 0f
        restart()
    }

    private fun restart() {
        lastUs = Long.MIN_VALUE
        gaps = 0
    }

    fun onFrame(timeUs: Long) {
        if (rate > 0f || timeUs == lastUs) return
        val gap = timeUs - lastUs
        if (lastUs == Long.MIN_VALUE || gap !in 1..MAX_GAP_US) {
            restart()
            firstUs = timeUs
            lastUs = timeUs
            wholeMs = timeUs % 1000 == 0L
            return
        }
        lastUs = timeUs
        wholeMs = wholeMs && timeUs % 1000 == 0L
        shortestUs = if (gaps == 0) gap else minOf(shortestUs, gap)
        longestUs = if (gaps == 0) gap else maxOf(longestUs, gap)
        gaps++
        // A frame is missing, or the rate varies.
        if (longestUs > shortestUs + shortestUs / 2) return restart()
        // Times in whole ms are too coarse to tell 47.952 from 48 soon.
        if (gaps < if (wholeMs) GAPS_MS else GAPS) return
        val mean = gaps * 1_000_000.0 / (lastUs - firstUs)
        val usual = RATES.minBy { abs(it - mean) }
        rate = (if (abs(mean / usual - 1.0) < USUAL_TOLERANCE) usual else mean).toFloat()
    }

    private companion object {
        const val MAX_GAP_US = 250_000L
        const val GAPS = 24
        const val GAPS_MS = 240
        const val USUAL_TOLERANCE = 0.002
        val RATES = listOf(24.0, 30.0, 48.0, 60.0, 120.0).flatMap { listOf(it, it / 1.001) } + listOf(25.0, 50.0, 100.0)
    }
}

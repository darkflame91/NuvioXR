package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.XrLayerStats

/**
 * HF16: is the subtitle layer really handed to the compositor? [TheaterSubtitles] only knows what it asked for
 * (`setQuad`); on the user's headset that said "visible" while no frame ever had the layer. Compares the display frame
 * counters of the subtitle and the screen layer between two looks, so a paused session (no frames at all) is no alarm.
 * Pure; one look per second is enough.
 */
internal class SubtitleLayerCheck(private val subtitleId: Int, private val screenId: Int) {
    enum class Result { UNKNOWN, SUBMITTED, MISSING }

    private var subtitleFrames = -1L
    private var screenFrames = -1L

    /** Looks that found the layer missing (diagnostics). */
    var missing = 0
        private set

    /** Forget the counters: the layer was not wanted, so the frames since the last look prove nothing. */
    fun reset() {
        subtitleFrames = -1L
        screenFrames = -1L
    }

    /** [stats]: all layers of the session now. Call only while the subtitle layer is wanted (else [reset]). */
    fun look(stats: List<XrLayerStats>): Result {
        val screen = stats.firstOrNull { it.id == screenId }?.frames ?: return Result.UNKNOWN.also { reset() }
        val subtitle = stats.firstOrNull { it.id == subtitleId }?.frames ?: 0L
        val lastScreen = screenFrames
        val lastSubtitle = subtitleFrames
        screenFrames = screen
        subtitleFrames = subtitle
        if (lastScreen < 0 || screen - lastScreen < MIN_FRAMES) return Result.UNKNOWN
        // A counter that went back was recreated: count it from zero.
        val shown = if (subtitle >= lastSubtitle) subtitle - lastSubtitle else subtitle
        if (shown >= (screen - lastScreen) / 2) return Result.SUBMITTED
        missing++
        return Result.MISSING
    }

    companion object {
        /** Screen frames between two looks below which nothing is concluded. */
        const val MIN_FRAMES = 20L
    }
}

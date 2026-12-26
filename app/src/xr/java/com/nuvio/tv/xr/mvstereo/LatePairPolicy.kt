package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.Format
import com.nuvio.tv.xr.player.XrMediaHooks
import com.nuvio.xr.runtime.XrLog

/**
 * HF17 (hook H28): what the player does with late frames of frame-sequential 3D on the theater screen.
 *
 * ExoPlayer drops every frame more than 30 ms late by itself, and shows one of them each 100 ms so the picture moves at
 * all. With the eyes in alternating frames that leaves single eyes, which the theater cannot pair, so a short hiccup of the
 * decoder (a scene cut, a burst of data) became a visible freeze. Here
 * - a picture up to [TOLERANCE_US] late is still shown: it is late by a few display frames, and the next ones catch up;
 * - later ones are shown too as long as the delay shrinks: the film runs a little faster for a moment instead of standing
 *   still. If it does not shrink, showing them may be what costs the time, and pictures are dropped until the film is back
 *   in step (one each 100 ms is shown; beyond 500 ms ExoPlayer itself goes on at the next key frame);
 * - whether a picture is shown or dropped is decided once, at its first eye, and holds for the other eye.
 *
 * ExoPlayer also shows no frame while it is paused, except one after a seek. The eyes are half a source picture apart, so
 * about half of all pauses fell between them, and the theater had one eye's picture for both. So ([releaseTime])
 * - while paused, the second eye of the picture whose first eye was released follows at once;
 * - a second eye whose first eye was never released (a seek to between the two, or a new surface) is left out: the next
 *   picture is shown instead, with both eyes.
 *
 * Pure; playback thread only.
 */
internal class LatePairPolicy {
    private var frameUs = NO_TIME
    private var isPartner = false
    private var leadUs = NO_TIME
    private var leadShown = false
    private var isLead = false
    /** Release time of the first eye at [leadUs]; [NO_TIME] while it was not released. */
    private var leadReleaseNs = NO_TIME
    private var strays = 0
    private var dropping = false
    private var checkedAtUs = NO_TIME
    private var checkedEarlyUs = 0L

    /** Pictures (both eyes) dropped, for the log. */
    @Volatile var droppedPairs = 0L
        private set

    /** The frame the next questions are about; asked again for a frame that waits for its time. [maxPairGapUs]: lead to partner. */
    fun onFrame(timeUs: Long, isLead: Boolean, maxPairGapUs: Long) {
        if (timeUs == frameUs) return
        frameUs = timeUs
        this.isLead = isLead
        isPartner = !isLead && leadUs != NO_TIME && timeUs - leadUs in 1..maxPairGapUs
        if (isLead) {
            leadUs = timeUs
            leadShown = true
            leadReleaseNs = NO_TIME
        }
    }

    /** A frame was given to the surface. */
    fun onReleased(timeUs: Long, releaseNs: Long) {
        if (timeUs == leadUs) leadReleaseNs = releaseNs
        strays = 0
    }

    /** The frames go to a new surface: nothing released before counts. */
    fun reset() {
        frameUs = NO_TIME
        leadUs = NO_TIME
        leadReleaseNs = NO_TIME
        isPartner = false
        isLead = false
        strays = 0
    }

    /** For the frame of [onFrame]: [USUAL_RULES], [SKIP], or the time (ns) to release it with right now. */
    fun releaseTime(playing: Boolean, isLast: Boolean): Long {
        if (isLead) return USUAL_RULES
        if (isPartner && leadReleaseNs != NO_TIME) return if (playing) USUAL_RULES else leadReleaseNs + (frameUs - leadUs) * 1000
        // A first eye that was dropped as late takes its partner with it by the usual rules ([drops]), which count it.
        if (isLast || isPartner && !leadShown || !isPartner && leadUs != NO_TIME || strays >= MAX_STRAYS) return USUAL_RULES
        strays++
        return SKIP
    }

    /** Whether the frame is dropped at [earlyUs] (negative: late); [nowUs]: any clock that keeps running. */
    fun drops(earlyUs: Long, nowUs: Long): Boolean {
        if (isPartner) return !leadShown
        val drop = tooLate(earlyUs, nowUs)
        if (frameUs == leadUs) {
            if (drop && leadShown) droppedPairs++
            leadShown = !drop
        }
        return drop
    }

    private fun tooLate(earlyUs: Long, nowUs: Long): Boolean {
        if (earlyUs >= -(if (dropping) IN_STEP_US else TOLERANCE_US)) {
            dropping = false
            checkedAtUs = NO_TIME
        } else if (!dropping) {
            if (checkedAtUs != NO_TIME && nowUs - checkedAtUs in 0 until CHECK_US) return false
            dropping = checkedAtUs != NO_TIME && nowUs >= checkedAtUs && earlyUs - checkedEarlyUs < CATCH_UP_US
            checkedAtUs = nowUs
            checkedEarlyUs = earlyUs
        }
        return dropping
    }

    /** Whether a late frame is shown at once because nothing was for [sinceLastUs]. Only a first eye starts a picture. */
    fun forces(earlyUs: Long, sinceLastUs: Long): Boolean {
        if (isPartner || earlyUs >= -LATE_US || sinceLastUs <= MAX_FREEZE_US) return false
        if (frameUs == leadUs) leadShown = true
        return true
    }

    companion object {
        const val TOLERANCE_US = 120_000L
        const val LATE_US = 30_000L
        /** After dropping, the delay at which every picture is shown again. */
        const val IN_STEP_US = 60_000L
        /** While later than [TOLERANCE_US]: the delay must shrink by [CATCH_UP_US] in each [CHECK_US]. */
        const val CHECK_US = 300_000L
        const val CATCH_UP_US = 45_000L
        const val MAX_FREEZE_US = 100_000L
        /** Second eyes in a row left out by [releaseTime] before the usual rules show them (a stream without first eyes). */
        const val MAX_STRAYS = 4
        const val USUAL_RULES = XrMediaHooks.LateFrames.USUAL_RULES
        const val SKIP = XrMediaHooks.LateFrames.SKIP
        private const val NO_TIME = Long.MIN_VALUE
    }
}

/** [LatePairPolicy] behind hook H28: on for tagged eye frames while the theater shows them, upstream's rules otherwise. */
@androidx.media3.common.util.UnstableApi
internal object LatePairs : XrMediaHooks.LateFrames {
    private val policy = LatePairPolicy()
    private var on = false

    val droppedPairs: Long get() = policy.droppedPairs

    override fun onOutputFrame(format: Format, presentationTimeUs: Long) {
        val mv = MvStereoInfo.from(format)
        val wasOn = on
        on = MvStereoWindowFilter.theaterBound && (mv != null || NativeFrameSequential.active && format.frameRate > 0f)
        if (!on) return
        if (!wasOn) policy.reset()
        val isLead = if (mv != null) {
            MvStereoTiming.eyeOf(presentationTimeUs) == (if (mv.baseIsLeft) MvStereoTiming.LEFT else MvStereoTiming.RIGHT)
        } else {
            NativeFrameSequential.eyeOf(presentationTimeUs, format.frameRate) == MvStereoTiming.LEFT
        }
        // The eyes are half a source picture apart; the same 3/4 limit as EyePairTagger.
        policy.onFrame(presentationTimeUs, isLead, if (format.frameRate > 0f) (1_500_000f / format.frameRate).toLong() else 30_000L)
    }

    override fun drops(earlyUs: Long, elapsedRealtimeUs: Long, isLast: Boolean): Boolean? =
        if (on && !isLast) policy.drops(earlyUs, elapsedRealtimeUs) else null

    override fun forces(earlyUs: Long, sinceLastUs: Long): Boolean? = if (on) policy.forces(earlyUs, sinceLastUs) else null

    override fun releaseTime(playing: Boolean, isLast: Boolean): Long {
        if (!on) return LatePairPolicy.USUAL_RULES
        val answer = policy.releaseTime(playing, isLast)
        when (answer) {
            LatePairPolicy.USUAL_RULES -> {}
            LatePairPolicy.SKIP -> XrLog.i("mvstereo", "second eye without its first one left out", "playing" to playing)
            else -> XrLog.i("mvstereo", "paused between the eyes: second one shown", "afterMs" to (System.nanoTime() - answer) / 1_000_000)
        }
        return answer
    }

    override fun onReleased(presentationTimeUs: Long, releaseTimeNs: Long) {
        if (on) policy.onReleased(presentationTimeUs, releaseTimeNs)
    }
}

package com.nuvio.xr.runtime.depth

/**
 * BL52 b: a depth model on the graphics chip shares it with the film and the room, so it gives way first when the headset
 * misses frames: [share] of its normal pace, one step at a time, and back up step by step once nothing is missed. A pace
 * that fails again right after going back to it is not tried any more: make a new instance for another film or room. The
 * room's own guard (`LoadGuard` in the app) counts only while the model cannot give more, and what that one leaves out
 * (a seek, buffering, a loading room or model) is left out here too: [settle]. Pure (JVM-tested); render thread, [share]
 * and [settle] any thread.
 */
class DepthYield {
    private var step = 0
    private var lastNs = 0L
    private var countFromNs = 0L
    private var frames = 0
    private var missed = 0
    private var cleanSinceNs = 0L
    private var steppedUpNs = 0L
    @Volatile private var settleAsked = false
    /** The highest step to go back up to. */
    private var highest = 0

    /** Of the time that the model may normally use ([DepthPacer]). */
    @Volatile var share = 1f
        private set

    /** Share of missed frames in the window that led to the last step down, for the log. */
    var missedShare = 0f
        private set

    /** Something else keeps the headset busy for a moment: what is missed until [START_NS] later says nothing. */
    fun settle() {
        settleAsked = true
    }

    /** One frame; true when [share] has just gone down. [visible]: it is drawn for a viewer, and no scene is loading. */
    fun onFrame(displayNs: Long, periodNs: Long, visible: Boolean): Boolean {
        val gap = displayNs - lastNs
        val interrupted = lastNs == 0L || gap <= 0 || gap > SLEEP_NS || !visible || periodNs <= 0
        lastNs = displayNs
        if (interrupted || settleAsked) {
            settleAsked = false
            steppedUpNs = 0L
            count(displayNs + START_NS)
            cleanSinceNs = displayNs
            return false
        }
        if (displayNs < countFromNs) return false
        frames++
        if (gap * 2 > periodNs * 3) missed++
        if (displayNs - countFromNs < WINDOW_NS) return false
        val lost = missed.toFloat() / (frames + missed)
        count(displayNs)
        if (lost >= MISSED_LIMIT) {
            cleanSinceNs = displayNs
            if (step == SHARES.lastIndex) return false
            if (steppedUpNs != 0L && displayNs - steppedUpNs < RELAPSE_NS) highest = step + 1
            steppedUpNs = 0L
            missedShare = lost
            set(step + 1, displayNs)
            return true
        }
        if (step > highest && displayNs - cleanSinceNs >= RECOVER_NS) {
            steppedUpNs = displayNs
            cleanSinceNs = displayNs
            set(step - 1, displayNs)
        }
        return false
    }

    private fun set(to: Int, nowNs: Long) {
        step = to
        share = SHARES[to]
        count(nowNs + SETTLE_NS)  // the inference that runs now still has the old pace
    }

    private fun count(fromNs: Long) {
        countFromNs = fromNs
        frames = 0
        missed = 0
    }

    companion object {
        val SHARES = floatArrayOf(1f, 0.5f, 0.25f, 0.1f)
        /** As long as the room's guard, which needs 5 s more to act; the depth is quicker. */
        const val START_NS = 3_000_000_000L
        const val WINDOW_NS = 1_500_000_000L
        const val SETTLE_NS = 500_000_000L
        const val MISSED_LIMIT = 0.03f
        const val RECOVER_NS = 10_000_000_000L
        const val RELAPSE_NS = 5_000_000_000L
        /** Longer than this without a frame: the headset slept or the app was away. */
        const val SLEEP_NS = 1_000_000_000L
    }
}

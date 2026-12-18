package com.nuvio.xr.runtime.input

/**
 * P2.5 (ARCHITECTURE-input.md §5.9.1, D32 "either controller alone"): which hand drives the pointer. Initially the
 * right hand if tracked, else the left. A press (trigger, A or X) on the other hand makes it active, unless a pointer
 * press is in progress ([update]'s `locked`). If the active hand stays untracked for [lostSwitchNs] while the other is
 * tracked, the other becomes active. Pure (JVM-tested).
 */
class ActiveHand(private val lostSwitchNs: Long = 500_000_000L) {
    enum class Hand { LEFT, RIGHT }

    /** One hand's sample: [tracked] = active with a valid aim pose; [pressStarted] = trigger/A/X went down this frame. */
    data class Sample(val tracked: Boolean, val pressStarted: Boolean)

    /** The pointer hand, or null before any hand was tracked. */
    var current: Hand? = null
        private set

    private var untrackedSinceNs = NONE

    /** Returns the pointer hand for this frame (null while no hand was ever tracked). */
    fun update(left: Sample, right: Sample, locked: Boolean, timeNs: Long): Hand? {
        val active = current
        if (active == null) {
            current = when {
                right.tracked || right.pressStarted -> Hand.RIGHT
                left.tracked || left.pressStarted -> Hand.LEFT
                else -> null
            }
            untrackedSinceNs = NONE
            return current
        }
        val mine = if (active == Hand.LEFT) left else right
        val other = if (active == Hand.LEFT) right else left
        val otherHand = if (active == Hand.LEFT) Hand.RIGHT else Hand.LEFT
        if (!locked && other.pressStarted && !mine.pressStarted) return switchTo(otherHand)
        if (mine.tracked) {
            untrackedSinceNs = NONE
        } else {
            if (untrackedSinceNs == NONE) untrackedSinceNs = timeNs
            if (!locked && other.tracked && timeNs - untrackedSinceNs >= lostSwitchNs) return switchTo(otherHand)
        }
        return active
    }

    private fun switchTo(hand: Hand): Hand {
        current = hand
        untrackedSinceNs = NONE
        return hand
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
    }
}

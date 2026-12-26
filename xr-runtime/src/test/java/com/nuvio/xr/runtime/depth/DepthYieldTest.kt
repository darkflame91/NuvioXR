package com.nuvio.xr.runtime.depth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** BL52 b: depth on the graphics chip gives way before the film or the room does. */
class DepthYieldTest {
    private val yield = DepthYield()
    private var now = 1_000_000_000L
    private val period = 13_888_889L

    /** [seconds] of frames, every [every]th one missed (0 = none); the shares after each step down. */
    private fun play(seconds: Float, every: Int = 0, visible: Boolean = true): List<Float> {
        val steps = ArrayList<Float>()
        val end = now + (seconds * 1e9f).toLong()
        var i = 0
        while (now < end) {
            now += if (every > 0 && ++i % every == 0) 2 * period else period
            if (yield.onFrame(now, period, visible)) steps += yield.share
        }
        return steps
    }

    @Test
    fun staysAtFullPaceWhileNothingIsMissed() {
        assertEquals(emptyList(), play(60f))
        assertEquals(emptyList(), play(10f, every = 60))  // a miss now and then
        assertEquals(1f, yield.share)
    }

    @Test
    fun givesWayStepByStepBeforeTheRoomsGuardWouldAct() {
        play(1f)
        // The room's guard needs 3 s to settle and 5 s to count.
        assertEquals(listOf(0.5f, 0.25f, 0.1f), play(7.5f, every = 6))
        assertEquals(emptyList(), play(20f, every = 6))  // it has nothing left to give, so the guard counts on
        assertEquals(0.1f, yield.share)
    }

    @Test
    fun comesBackOnceButNotToAPaceThatFailsAgain() {
        play(2f, every = 6)
        assertEquals(0.5f, yield.share)
        play(8f)
        assertEquals(0.5f, yield.share)
        play(4f)
        assertEquals(1f, yield.share)
        play(2f, every = 6)
        assertEquals(0.5f, yield.share)
        play(60f)
        assertEquals(0.5f, yield.share)
        play(2f, every = 6)  // even less is needed for a moment
        assertEquals(0.25f, yield.share)
        play(60f)
        assertEquals(0.5f, yield.share)
    }

    @Test
    fun aSpikeLongAfterComingBackIsNoRelapse() {
        play(2f, every = 6)
        play(30f)
        assertEquals(1f, yield.share)
        play(2f, every = 6)
        assertEquals(0.5f, yield.share)
        play(30f)
        assertEquals(1f, yield.share)
    }

    @Test
    fun framesThatNobodySeesDoNotCount() {
        assertEquals(emptyList(), play(10f, every = 3, visible = false))
        now += 5_000_000_000L  // the headset slept
        assertEquals(emptyList(), play(5f))
        assertTrue(yield.share == 1f)
    }
}

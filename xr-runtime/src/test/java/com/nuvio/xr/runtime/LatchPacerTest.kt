package com.nuvio.xr.runtime

import com.nuvio.xr.runtime.LatchPacer.Decision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LatchPacerTest {

    private val period = 13_888_889L  // 72 Hz
    private val base = 10_000_000_000L

    @Test
    fun immediateTakesAllAndShowsNewest() {
        val pacer = LatchPacer(LatchPacer.Pacing.IMMEDIATE)
        assertEquals(3, pacer.buffersToAcquire(3))
        assertEquals(Decision.SHOW, pacer.onAcquired(base + 50_000_000, 3, base, period, base))
        assertEquals(2, pacer.skipped)
        assertEquals(0, pacer.buffersToAcquire(0))
    }

    @Test
    fun duplicateTimestampIsNotShownAgain() {
        val pacer = LatchPacer(LatchPacer.Pacing.IMMEDIATE)
        assertEquals(Decision.SHOW, pacer.onAcquired(base, 1, base, period, base))
        assertEquals(Decision.DUPLICATE, pacer.onAcquired(base, 1, base + period, period, base))
        assertEquals(1, pacer.duplicates)
        // Timestamp 0 (producer without timestamps) is never treated as a duplicate.
        assertEquals(Decision.SHOW, pacer.onAcquired(0, 1, base, period, base))
        assertEquals(Decision.SHOW, pacer.onAcquired(0, 1, base, period, base))
    }

    @Test
    fun videoHoldsEarlyFramesUntilTheirDisplayFrame() {
        val pacer = LatchPacer(LatchPacer.Pacing.VIDEO)
        assertEquals(1, pacer.buffersToAcquire(2), "one buffer per display frame")
        // Due within half a period of this frame's display time: shown now.
        assertEquals(Decision.SHOW, pacer.onAcquired(base + period / 3, 1, base, period, base))
        // 1.4 periods ahead: held, no further buffer acquired while held.
        val t = base + period * 14 / 10
        assertEquals(Decision.HOLD, pacer.onAcquired(t, 1, base, period, base))
        assertEquals(0, pacer.buffersToAcquire(3))
        assertNull(pacer.takeDueHeld(base, period, base + 1_000_000))
        // Next display frame: t <= D + P/2, released.
        val shown = pacer.takeDueHeld(base + period, period, base + period)
        assertNotNull(shown)
        assertEquals(t, shown.timestampNs)
        assertNull(pacer.held)
        assertEquals(1, pacer.holds)
    }

    @Test
    fun videoReleasesStuckOrOffClockFrames() {
        val pacer = LatchPacer(LatchPacer.Pacing.VIDEO)
        // Off the display clock (5 s away): shown at once.
        assertEquals(Decision.SHOW, pacer.onAcquired(base + 5_000_000_000L, 1, base, period, base))
        // 500 ms ahead (< 1 s): held, but released after MAX_HOLD_NS.
        assertEquals(Decision.HOLD, pacer.onAcquired(base + 500_000_000L, 1, base, period, base))
        assertNull(pacer.takeDueHeld(base + period, period, base + 50_000_000L))
        assertNotNull(pacer.takeDueHeld(base + 2 * period, period, base + LatchPacer.MAX_HOLD_NS))
    }

    @Test
    fun videoSkipsOnlyBeyondTheBacklog() {
        val pacer = LatchPacer(LatchPacer.Pacing.VIDEO)
        assertEquals(1, pacer.buffersToAcquire(LatchPacer.MAX_BACKLOG))
        assertEquals(0, pacer.skipped)
        assertEquals(3, pacer.buffersToAcquire(LatchPacer.MAX_BACKLOG + 2))
        assertEquals(2, pacer.skipped)
    }

    @Test
    fun pairedBacklogIsTwiceAsLongAndSkipsWholePairs() {
        val pacer = LatchPacer(LatchPacer.Pacing.VIDEO)
        assertEquals(1, pacer.buffersToAcquire(2 * LatchPacer.MAX_BACKLOG, paired = true))
        assertEquals(0, pacer.skipped)
        // 2 over the limit: acquire 3 (skip 2 = one pair), 3 over: still skip only 2.
        assertEquals(3, pacer.buffersToAcquire(2 * LatchPacer.MAX_BACKLOG + 2, paired = true))
        assertEquals(2, pacer.skipped)
        assertEquals(3, pacer.buffersToAcquire(2 * LatchPacer.MAX_BACKLOG + 3, paired = true))
        assertEquals(4, pacer.skipped)
    }

    @Test
    fun drainDropsTheHeldFrameAndUnblocksAcquiring() {
        val pacer = LatchPacer(LatchPacer.Pacing.VIDEO)
        assertEquals(Decision.HOLD, pacer.onAcquired(base + 3 * period, 1, base, period, base))
        assertEquals(0, pacer.buffersToAcquire(2), "held: nothing acquired")
        // Session stops running: the idle drain acquires and drops the queued buffers.
        pacer.onDrained(base + 5 * period, 2)
        assertEquals(2, pacer.drained)
        assertNull(pacer.held)
        assertNull(pacer.takeDueHeld(base + 10 * period, period, base + 10 * period), "the dropped held frame is never shown")
        // Frames again: the next new buffer is acquired and shown when due.
        assertEquals(1, pacer.buffersToAcquire(1))
        assertEquals(Decision.SHOW, pacer.onAcquired(base + 6 * period, 1, base + 6 * period, period, base))
    }

    @Test
    fun drainedTimestampCountsAsSeen() {
        val pacer = LatchPacer(LatchPacer.Pacing.IMMEDIATE)
        pacer.onDrained(base, 1)
        // updateTexImage with no new buffer re-delivers the drained one: a duplicate, not shown.
        assertEquals(Decision.DUPLICATE, pacer.onAcquired(base, 1, base + period, period, base))
        pacer.onDrained(base, 0)
        assertEquals(1, pacer.drained, "a drain of nothing changes nothing")
    }
}

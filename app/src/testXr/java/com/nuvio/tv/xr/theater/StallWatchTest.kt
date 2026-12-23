package com.nuvio.tv.xr.theater

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** HF17: the viewer hears once that the stream is too slow. */
class StallWatchTest {
    @Test
    fun severalStopsWithinTwoMinutes() {
        val w = StallWatch()
        for (t in listOf(0L, 60_000L, 130_000L, 200_000L, 290_000L)) {  // now and then
            w.onStall(t)
            assertFalse(w.starving(t, 0))
        }
        for (t in listOf(500_000L, 510_000L, 520_000L)) {
            w.onStall(t)
            assertFalse(w.starving(t, 0))
        }
        w.onStall(530_000)
        assertTrue(w.starving(530_000, 0))
        w.onStall(540_000)
        assertFalse(w.starving(540_000, 0), "once per film")
        w.reset()
        assertFalse(w.starving(541_000, 0))
    }

    @Test
    fun oneLongStop() {
        val w = StallWatch()
        w.onStall(0)
        assertFalse(w.starving(10_000, 10_000))
        assertTrue(w.starving(25_000, 25_000))
    }
}

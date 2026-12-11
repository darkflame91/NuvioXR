package com.nuvio.xr.runtime.diag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class VideoLatchStatsTest {

    @Test
    fun `30 fps stream latched by a 72 Hz loop`() {
        val start = 1_000_000_000L
        val stats = VideoLatchStats(start, warmupNs = 0)
        val frameNs = 33_333_333L
        for (i in 0 until 90) {
            val release = start + 500_000_000L + i * frameNs
            stats.onRelease(release)
            // Arrives 30 ms before its release time, latched 2 ms after arrival, shown 10 ms after the release time.
            stats.onLatch(release, release - 30_000_000L, release - 28_000_000L, release + 10_000_000L, 1)
        }
        val s = stats.summary()
        assertEquals(90, s.framesShown)
        assertEquals(90, s.buffersReleased)
        assertEquals(0, s.buffersNeverShown)
        assertEquals(30.0, assertNotNull(s.shownFps), 0.01)
        assertEquals(10.0, assertNotNull(s.avOffsetMs).p50, 1e-6)
        assertEquals(30.0, assertNotNull(s.arrivalLeadMs).p50, 1e-6)
        assertEquals(1.0, s.timestampMatchRatio)
        assertEquals(470.0, assertNotNull(s.firstFrameArrivalMs), 1e-6)
        assertEquals(510.0, assertNotNull(s.firstFrameDisplayMs), 1e-6)
    }

    @Test
    fun `replaced buffers and unknown timestamps are counted`() {
        val stats = VideoLatchStats(0, warmupNs = 0)
        stats.onRelease(100)
        stats.onLatch(timestampNs = 200, arrivalNs = 150, latchTimeNs = 160, displayNs = 250, framesConsumed = 3)
        val s = stats.summary()
        assertEquals(3, s.buffersConsumed)
        assertEquals(2, s.buffersNeverShown)
        assertEquals(0.0, s.timestampMatchRatio)
        assertNull(s.shownFps)
    }
}

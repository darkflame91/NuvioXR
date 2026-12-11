package com.nuvio.xr.runtime.diag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FrameStatsTest {

    private val period72 = 13_888_889L

    private fun samples(displayTimes: List<Long>, period: Long = period72, cpuNs: Long = 2_000_000) =
        displayTimes.map { FrameSampleData(it, period, cpuNs, 10_000_000, 1) }

    @Test
    fun `steady 72 Hz loop has no missed frames`() {
        val s = assertNotNull(FrameStatsAggregator.summarize(samples((0 until 721).map { it * period72 })))
        assertEquals(721, s.frames)
        assertEquals(72.0, s.refreshHz, 0.01)
        assertEquals(72.0, s.measuredFps, 0.01)
        assertEquals(0, s.missedFrames)
        assertEquals(1, s.maxGapPeriods)
        assertEquals(2.0, s.cpuMs.p50, 1e-9)
    }

    @Test
    fun `gaps count the skipped display slots`() {
        // Slots 0..9, then 12 (two skipped), then 13, then 17 (three skipped).
        val slots = (0L..9L) + listOf(12L, 13L, 17L)
        val s = assertNotNull(FrameStatsAggregator.summarize(samples(slots.map { it * period72 })))
        assertEquals(5, s.missedFrames)
        assertEquals(4, s.maxGapPeriods)
        assertEquals(100.0 * 5 / (12 + 5), s.missedPercent, 1e-9)
    }

    @Test
    fun `native flat array decodes five longs per sample`() {
        val list = FrameStatsAggregator.fromNative(longArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 99))
        assertEquals(2, list.size)
        assertEquals(FrameSampleData(6, 7, 8, 9, 10), list[1])
    }

    @Test
    fun `empty input gives no summary and distribution percentiles use nearest rank`() {
        assertNull(FrameStatsAggregator.summarize(emptyList()))
        assertNull(Distribution.of(emptyList()))
        val d = assertNotNull(Distribution.of((1..100).map { it.toDouble() }))
        assertEquals(50.5, d.mean, 1e-9)
        assertEquals(51.0, d.p50)
        assertEquals(96.0, d.p95)
        assertEquals(100.0, d.max)
    }
}

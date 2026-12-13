package com.nuvio.xr.runtime.diag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun `native flat array decodes six longs per sample`() {
        val list = FrameStatsAggregator.fromNative(longArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 99))
        assertEquals(2, list.size)
        assertEquals(FrameSampleData(7, 8, 9, 10, 11, 12), list[1])
        // flags 12 = DISCARDED | MULTIVIEW
        assertTrue(list[1].discarded && list[1].multiview && !list[1].focused && !list[1].shouldRender)
        assertTrue(list[0].focused && list[0].discarded && !list[0].multiview) // flags 6
    }

    @Test
    fun `pacing counters report not-rendered, discarded, over-budget frames and display time regressions`() {
        val render = FrameSampleData.FLAG_SHOULD_RENDER
        val list = listOf(
            FrameSampleData(0, period72, 2_000_000, 0, 1, render),
            FrameSampleData(period72, period72, 20_000_000, 0, 1, render or FrameSampleData.FLAG_DISCARDED),
            FrameSampleData(2 * period72, period72, 2_000_000, 0, 0, 0),
            FrameSampleData(2 * period72, period72, 2_000_000, 0, 1, render), // same display time again
            FrameSampleData(3 * period72, period72, 2_000_000, 0, 1, render),
        )
        val s = assertNotNull(FrameStatsAggregator.summarize(list))
        assertEquals(1, s.notRenderedFrames)
        assertEquals(1, s.discardedFrames)
        assertEquals(1, s.cpuOverBudgetFrames)
        assertEquals(1, s.displayTimeRegressions)
        assertEquals(0, s.missedFrames)
    }

    @Test
    fun `a pause longer than the threshold is not counted as missed frames`() {
        // 100 frames, a 60 s pause (headset asleep), 100 more frames.
        val first = (0L until 100L).map { it * period72 }
        val resumeAt = first.last() + 60_000_000_000L
        val second = (0L until 100L).map { resumeAt + it * period72 }
        val all = samples(first + second)
        val counted = assertNotNull(FrameStatsAggregator.summarize(all))
        assertTrue(counted.missedFrames > 4000)
        val paused = assertNotNull(FrameStatsAggregator.summarize(all, pauseGapNs = 1_000_000_000L))
        assertEquals(0, paused.missedFrames)
        assertEquals(1, paused.pauses)
        assertEquals(60_000.0, paused.pausedMs, 1e-6)
        assertEquals(72.0, paused.measuredFps, 0.01)
        assertEquals(1, paused.maxGapPeriods)
    }

    @Test
    fun `the previous batch's last sample closes the gap at the drain boundary`() {
        val first = samples((0L until 10L).map { it * period72 })
        // Next batch starts after 3 skipped slots (slot 13), then runs on.
        val second = samples((13L until 20L).map { it * period72 })
        val alone = assertNotNull(FrameStatsAggregator.summarize(second))
        assertEquals(0, alone.missedFrames)
        assertEquals(6, alone.intervals)
        val joined = assertNotNull(FrameStatsAggregator.summarize(second, previous = first.last()))
        assertEquals(7, joined.frames) // the previous sample is not counted as a frame
        assertEquals(7, joined.intervals)
        assertEquals(3, joined.missedFrames)
        assertEquals(4, joined.maxGapPeriods)
        assertEquals(72.0 * 7 / 10, joined.measuredFps, 0.01) // 7 intervals over 10 periods
    }

    @Test
    fun `totals fold batches without keeping frames`() {
        val totals = FrameStatsTotals(pauseGapNs = 1_000_000_000L)
        assertNull(totals.add(emptyList()))
        totals.add(samples((0L until 720L).map { it * period72 }))                     // 10 s
        totals.add(samples((721L until 1441L).map { it * period72 }))                  // 1 missed at the boundary
        val resume = 1440L * period72 + 30_000_000_000L                                 // 30 s asleep
        totals.add(samples((0L until 720L).map { resume + it * period72 }))
        assertEquals(3, totals.batches)
        assertEquals(2160, totals.frames)
        assertEquals(1, totals.missedFrames)
        assertEquals(1, totals.pauses)
        assertEquals(30_000.0, totals.pausedMs, 1e-3)
        assertEquals(2, totals.maxGapPeriods)
        assertEquals(72.0, totals.refreshHz, 0.01)
        assertEquals(72.0 * 2158 / 2159, totals.measuredFps, 0.05) // 2158 intervals over 2159 periods
        assertEquals(100.0 / 2159, totals.missedPercent, 1e-6)
        val map = totals.toMap()
        assertEquals(2160L, map["frames"])
        assertEquals(1, map["pauses"])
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

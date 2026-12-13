package com.nuvio.xr.runtime.diag

import com.nuvio.xr.runtime.diag.ResourceTrend.Point
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResourceTrendTest {

    private val minute = 60_000L

    @Test
    fun `slope is per hour by least squares`() {
        val points = (0..30).map { Point(it * minute, 100.0 + it * 0.5) } // 0.5 per minute = 30 per hour
        assertEquals(30.0, assertNotNull(ResourceTrend.slopePerHour(points)), 1e-9)
        assertNull(ResourceTrend.slopePerHour(points.take(1)))
        assertNull(ResourceTrend.slopePerHour(listOf(Point(5, 1.0), Point(5, 2.0))))
    }

    @Test
    fun `flat series with noise passes`() {
        val points = (0..30).map { Point(it * minute, 200.0 + if (it % 2 == 0) 3.0 else -3.0) }
        val v = assertNotNull(ResourceTrend.evaluate("pssMb", points, maxGrowth = 20.0, maxSlopePerHour = 20.0))
        assertTrue(v.ok, v.describe())
        assertTrue(v.slopeJudged)
        assertEquals(0.0, v.growth, 1e-9)
    }

    @Test
    fun `steady growth fails on slope and growth`() {
        val points = (0..30).map { Point(it * minute, 200.0 + it * 2.0) } // 120 MB/h
        val v = assertNotNull(ResourceTrend.evaluate("pssMb", points, maxGrowth = 20.0, maxSlopePerHour = 20.0))
        assertFalse(v.ok)
        assertEquals(120.0, assertNotNull(v.slopePerHour), 1e-6)
        assertEquals(56.0, v.growth, 1e-9) // median(last 3) 258 - median(first 3) 202
    }

    @Test
    fun `slope is not judged on a short run and edge medians ignore one outlier`() {
        val points = listOf(
            Point(0, 10.0), Point(10_000, 30.0), Point(20_000, 10.0), Point(30_000, 10.0),
            Point(40_000, 10.0), Point(50_000, 10.0), Point(60_000, 11.0),
        )
        val v = assertNotNull(ResourceTrend.evaluate("threads", points, maxGrowth = 2.0, maxSlopePerHour = 0.0))
        assertFalse(v.slopeJudged)
        assertTrue(v.ok, v.describe())
        assertEquals(30.0, v.max)
        assertTrue(v.describe().contains("not judged"))
    }

    @Test
    fun `counts with no allowed growth`() {
        val stable = (0..10).map { Point(it * minute, 7.0) }
        assertTrue(assertNotNull(ResourceTrend.evaluate("glTextures", stable, maxGrowth = 0.0)).ok)
        val leaking = (0..10).map { Point(it * minute, 7.0 + it) }
        val v = assertNotNull(ResourceTrend.evaluate("glTextures", leaking, maxGrowth = 0.0))
        assertFalse(v.ok)
        assertEquals("glTextures: 7 -> 17 (growth 8, limit 0, slope 60/h not judged)", v.describe())
        assertNull(ResourceTrend.evaluate("x", emptyList(), maxGrowth = 0.0))
    }

    @Test
    fun `proc status values parse without units`() {
        val status = "Name:\tcom.nuvio.tv\nVmRSS:\t  412345 kB\nThreads:\t87\nBad:\tx\n"
        assertEquals(412345L, ProcessStats.parseStatusValue(status, "VmRSS"))
        assertEquals(87L, ProcessStats.parseStatusValue(status, "Threads"))
        assertNull(ProcessStats.parseStatusValue(status, "Bad"))
        assertNull(ProcessStats.parseStatusValue(status, "VmSwap"))
    }
}

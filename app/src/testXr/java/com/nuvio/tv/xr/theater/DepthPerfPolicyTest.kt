package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.XrPerfLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DepthPerfPolicyTest {
    private val policy = DepthPerfPolicy(pauseMs = 1_000)

    private fun at(ms: Long, estimating: Boolean = true, playing: Boolean = true, thermal: Int = 0) =
        policy.update(estimating, playing, thermal, ms)

    @Test
    fun nothingIsAskedBeforeTheModelRan() {
        assertNull(at(0, estimating = false))
        assertNull(at(1, estimating = false, playing = false, thermal = 3))
    }

    @Test
    fun raisedOnceWhileTheModelRunsAndRestoredAfter() {
        assertEquals(XrPerfLevel.SUSTAINED_HIGH, at(0))
        assertNull(at(1_000))
        assertEquals(DepthPerfPolicy.REST, at(2_000, estimating = false))
        assertNull(at(3_000, estimating = false))
    }

    @Test
    fun restsAfterALongPauseOnlyAndRisesOnResume() {
        at(0)
        assertNull(at(100, playing = false))
        assertNull(at(1_099, playing = false))
        assertEquals(DepthPerfPolicy.REST, at(1_100, playing = false))
        assertEquals(XrPerfLevel.SUSTAINED_HIGH, at(1_200))
        assertNull(at(1_300, playing = false))  // a new pause counts anew
        assertNull(at(2_000, playing = false))
    }

    @Test
    fun moderateHeatDropsBack() {
        assertNull(at(0, thermal = 2))
        assertEquals(XrPerfLevel.SUSTAINED_HIGH, at(1, thermal = 1))
        assertEquals(DepthPerfPolicy.REST, at(2, thermal = 2))
        assertEquals(XrPerfLevel.SUSTAINED_HIGH, at(3, thermal = 0))
    }

    @Test
    fun theDebugOverrideChoosesTheLevel() {
        assertNull(policy.update(true, true, 0, 0, off = true))
        assertEquals(XrPerfLevel.BOOST, policy.update(true, true, 0, 1, level = XrPerfLevel.BOOST))
        assertEquals(DepthPerfPolicy.REST, policy.update(true, true, 0, 2, level = DepthPerfPolicy.REST))
        assertEquals(XrPerfLevel.SUSTAINED_HIGH, policy.update(true, true, 0, 3))
        assertEquals(DepthPerfPolicy.REST, policy.update(true, true, 0, 4, off = true))
    }

    @Test
    fun levelNamesParse() {
        assertEquals(XrPerfLevel.BOOST, XrPerfLevel.parse(" Boost "))
        assertEquals(XrPerfLevel.SUSTAINED_LOW, XrPerfLevel.parse("sustained_low"))
        assertNull(XrPerfLevel.parse("turbo"))
    }
}

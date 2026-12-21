package com.nuvio.tv.xr.mvstereo

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MvStereoWindowFilterTest {
    private val leftBase = MvStereoInfo(MvCodec.MVC, 23.976f, baseIsLeft = true)
    private val rightBase = MvStereoInfo(MvCodec.MVC, 23.976f, baseIsLeft = false)

    @Test
    fun secondViewIsTheNonBaseParity() {
        val (base, second) = MvStereoTiming.times(1_000_000L, baseIsLeft = true, offsetUs = 20_854L)
        assertFalse(MvStereoWindowFilter.isSecondView(leftBase, base))
        assertTrue(MvStereoWindowFilter.isSecondView(leftBase, second))
        val (rBase, rSecond) = MvStereoTiming.times(1_000_000L, baseIsLeft = false, offsetUs = 20_854L)
        assertFalse(MvStereoWindowFilter.isSecondView(rightBase, rBase))
        assertTrue(MvStereoWindowFilter.isSecondView(rightBase, rSecond))
    }

    @Test
    fun untaggedTracksAreNeverSkipped() {
        assertFalse(MvStereoWindowFilter.isSecondView(null, 1L))
        assertFalse(MvStereoWindowFilter.isSecondView(null, 2L))
    }
}

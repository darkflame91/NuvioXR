package com.nuvio.xr.runtime.depth

import kotlin.math.tan
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class DepthSynthTest {
    @Test
    fun scaledMultipliesTheShiftAndIgnoresBadFactors() {
        val s = SynthStereo(halfShift = 0.01f, convergence = 0.4f)
        assertEquals(0.02f, s.scaled(2f).halfShift, 1e-7f)
        assertEquals(0.4f, s.scaled(2f).convergence)
        assertEquals(s, s.scaled(1f))
        assertEquals(s, s.scaled(Float.NaN))
        assertEquals(s, s.scaled(0f))
    }

    @Test
    fun comfortRangeIsOneDegreeOfTheScreen() {
        val s = assertNotNull(SynthStereo.forScreen(screenWidthM = 3.3f, distanceM = 4f))
        val expected = 4f * tan(Math.toRadians(1.0)).toFloat() / 3.3f
        assertEquals(expected / 2f, s.halfShift, 1e-5f)
        assertEquals(0.5f, s.convergence)
    }

    @Test
    fun rangeIsCappedByDivergenceAndHardLimit() {
        // Huge, far screen: 1° would exceed the 63 mm uncrossed cap (c · P · W <= 0.063).
        val wide = assertNotNull(SynthStereo.forScreen(screenWidthM = 1.0f, distanceM = 20f))
        assertTrue(wide.halfShift * 2f <= SynthStereo.MAX_RANGE_FRACTION + 1e-6f)
        val cinema = assertNotNull(SynthStereo.forScreen(screenWidthM = 10f, distanceM = 60f))
        assertTrue(0.5f * cinema.halfShift * 2f * 10f <= SynthStereo.MAX_UNCROSSED_M + 1e-5f)
        assertNull(SynthStereo.forScreen(0f, 4f))
        assertNull(SynthStereo.forScreen(3f, Float.NaN))
    }

    @Test
    fun nearIsCrossedAndFarIsUncrossed() {
        val s = SynthStereo(halfShift = 0.01f, convergence = 0.5f)
        assertTrue(s.parallax(1f) < 0f)  // near: in front of the screen
        assertTrue(s.parallax(0f) > 0f)  // far: behind
        assertEquals(0f, s.parallax(0.5f))  // convergence: on the screen plane
        // Near point: left eye shifted right, right eye shifted left.
        assertTrue(s.eyeShift(1f, 0) > 0f && s.eyeShift(1f, 1) < 0f)
        assertEquals(s.parallax(0.2f), s.eyeShift(0.2f, 1) - s.eyeShift(0.2f, 0), 1e-7f)
    }

    @Test
    fun normalizeUsesRobustPercentiles() {
        val values = FloatArray(101) { it.toFloat() }
        values[100] = 1e9f  // outlier above the 98th percentile
        val n = DepthPostProcess.normalize(values)
        assertEquals(0f, n[0])
        assertEquals(1f, n[100])
        assertTrue(n[50] in 0.45f..0.55f)
        assertTrue(DepthPostProcess.normalize(FloatArray(10) { 3f }).all { it == 0.5f })
        assertEquals(0f, DepthPostProcess.normalize(floatArrayOf(Float.NaN, 0f, 1f, 2f))[0])
    }

    @Test
    fun temporalSmoothingBlendsAndResetsOnCut() {
        val w = 8
        val h = 4
        val pp = DepthPostProcess(alpha = 0.5f, cutThreshold = 0.25f, blurRadius = 0)
        val ramp = FloatArray(w * h) { (it % w).toFloat() }
        val first = pp.process(ramp, w, h)
        // Small change (left half nudged): blended halfway, not taken as it is.
        val nudged = FloatArray(w * h) { if (it % w == 1) 2f else (it % w).toFloat() }
        val second = pp.process(nudged, w, h)
        val target = DepthPostProcess.quantize(DepthPostProcess.normalize(nudged), w, h)
        val v1 = first.nearness(1, 0)
        val v2 = second.nearness(1, 0)
        val vt = target.nearness(1, 0)
        assertEquals((v1 + vt) / 2f, v2, 1f / 255f + 1e-4f)
        // Cut (inverted ramp): taken as it is.
        val inverted = FloatArray(w * h) { (w - 1 - it % w).toFloat() }
        val third = pp.process(inverted, w, h)
        assertEquals(1f, third.nearness(0, 0))
        assertEquals(0f, third.nearness(w - 1, 0))
    }

    @Test
    fun blurKeepsConstantsAndPriorIsNearAtTheBottom() {
        val flat = FloatArray(12) { 0.3f }
        assertTrue(DepthPostProcess.boxBlur(flat, 4, 3, 2).all { kotlin.math.abs(it - 0.3f) < 1e-6f })
        val prior = DepthPostProcess.groundPlanePrior(4, 5)
        assertTrue(prior.nearness(0, 4) > prior.nearness(0, 0))
        // GL order: the bottom row first.
        val up = prior.bottomUpBytes()
        assertEquals(prior.bytes[4 * 4], up[0])
    }
}

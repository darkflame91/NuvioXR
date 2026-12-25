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
        val pp = DepthPostProcess(alpha = 0.5f, cutThreshold = 0.25f, blurRadius = 0, growX = 0, growY = 0)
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
    fun growNearWidensTheNearSideOnly() {
        val w = 9
        val h = 5
        val dot = FloatArray(w * h).also { it[2 * w + 4] = 1f }
        val grown = DepthPostProcess.growNear(dot, w, h, 2, 1)
        for (y in 0 until h) for (x in 0 until w) {
            val inside = kotlin.math.abs(x - 4) <= 2 && kotlin.math.abs(y - 2) <= 1
            assertEquals(if (inside) 1f else 0f, grown[y * w + x], "$x,$y")
        }
        assertTrue(DepthPostProcess.growNear(dot, w, h, 0, 0).contentEquals(dot))
        // At the frame's corner nothing is read outside the map.
        val corner = DepthPostProcess.growNear(FloatArray(w * h).also { it[0] = 1f }, w, h, 2, 1)
        assertEquals(6, corner.count { it == 1f })
    }

    /** BL53: a near object keeps its full nearness up to its own edge; before, its rim got background depth. */
    @Test
    fun nearObjectKeepsItsDepthUpToItsEdge() {
        val w = 40
        val h = 10
        val raw = FloatArray(w * h) { if (it % w in 15..24) 5f else 1f }
        val pp = DepthPostProcess()
        val new = pp.process(raw, w, h)
        for (x in 15..24) assertEquals(1f, new.nearness(x, 5), "column $x")
        assertEquals(0f, new.nearness(10, 5))
        assertEquals(0f, new.nearness(29, 5))
        // The old way, without a trace of the new map after the switch.
        pp.oldEdges = true
        val old = pp.process(raw, w, h)
        assertEquals(0.6f, old.nearness(15, 5), 0.01f)
        assertEquals(0.4f, old.nearness(14, 5), 0.01f)
    }

    /** At 100 % depth neighbouring texels never swap places, so the shader's fixed point has one solution (ZD-4). */
    @Test
    fun warpStaysInOrderAtDefaultDepth() {
        val w = 384
        val h = 6
        val raw = FloatArray(w * h) { if (it % w in 150..230) 5f else 1f }
        val map = DepthPostProcess().process(raw, w, h)
        val synth = assertNotNull(SynthStereo.forScreen(3.3f, 4f))
        for (x in 1 until w) {
            val step = kotlin.math.abs(synth.eyeShift(map.nearness(x, 3), 1) - synth.eyeShift(map.nearness(x - 1, 3), 1))
            assertTrue(step * w < 1f, "column $x moves ${step * w} texels")
        }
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

    /** BL52: the faster smoothing gives what sorting and the plain sums gave. */
    @Test
    fun fastSmoothingEqualsThePlainOne() {
        val random = java.util.Random(7)
        val w = 61
        val h = 37
        val v = FloatArray(w * h) { if (it % 5 == 0) 0.25f else random.nextFloat() }  // many equal values
        val sorted = v.sortedArray()
        for (k in listOf(0, 1, 45, w * h / 2, w * h - 2, w * h - 1)) {
            assertEquals(sorted[k], DepthPostProcess.select(v.copyOf(), 0, v.size - 1, k), "rank $k")
        }
        for (r in listOf(1, 2, 3, 40)) {
            val fast = DepthPostProcess.boxBlur(v, w, h, r)
            for (y in listOf(0, 1, h / 2, h - 1)) for (x in listOf(0, 3, w / 2, w - 1)) {
                var sum = 0.0
                for (j in -r..r) for (i in -r..r) sum += v[(y + j).coerceIn(0, h - 1) * w + (x + i).coerceIn(0, w - 1)]
                assertEquals((sum / ((2 * r + 1) * (2 * r + 1))).toFloat(), fast[y * w + x], 1e-5f, "r $r at $x,$y")
            }
        }
    }

    /** BL52: the widescreen model's map is finer, so the same smoothing takes more texels. */
    @Test
    fun smoothingCoversTheSamePartOfThePictureAtEverySize() {
        fun softEdge(w: Int, h: Int): Float {
            val raw = FloatArray(w * h) { if (it % w > w / 2) 5f else 1f }
            val map = DepthPostProcess.forWidth(w).process(raw, w, h)
            return (0 until w).count { map.nearness(it, h / 2) in 0.01f..0.99f } / w.toFloat()
        }
        assertEquals(softEdge(384, 224), softEdge(512, 288), 0.003f)
    }
}

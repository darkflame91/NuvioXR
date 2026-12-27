package com.nuvio.xr.runtime.math

import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** P3.6 (D108): the depth range around the screen plane. */
class DepthRangeTest {
    private val eyes = 0.063f

    /** Parallax (share of the width) of a point [behindM] behind a screen [distanceM] away, and back. */
    private fun parallax(behindM: Float, widthM: Float, distanceM: Float) = eyes * behindM / (distanceM + behindM) / widthM
    private fun behind(parallax: Float, widthM: Float, distanceM: Float) = distanceM * parallax * widthM / (eyes - parallax * widthM)

    /** Where a point of the film is seen, metres from the viewer; the frame's own move included. */
    private fun seenM(r: DepthRange?, parallax: Float, w: Float, d: Float, shiftM: Float = 0f): Float {
        val shown = r?.map(parallax) ?: parallax
        val moved = 2 * (shiftM + (r?.frameShiftM(w) ?: 0f)) / w
        return d * eyes / (eyes - (shown - moved) * w)
    }

    private val screens = listOf(6.64f to 5.25f, 3.98f to 2.5f, 2.4f to 2.5f, 1f to 1f, 14.8f to 11.25f, 7.2f to 7f, 3.8f to 3.6f)

    private fun range(gain: Float, widthM: Float, distanceM: Float, shiftM: Float = 0f) =
        DepthRange.forFilm(gain, widthM, distanceM, eyes, shiftM)

    @Test
    fun `flatter - the user's example, to the centimetre`() {
        // A 1 m in front of the screen, B on it, C 1 m behind it; the user's screen, 5.25 m away.
        val (w, d) = 6.64f to 5.25f
        for ((gain, wanted) in mapOf(0f to 0f, 0.5f to 0.5f)) {
            val r = assertNotNull(range(gain, w, d))
            for (z in listOf(-1f, 0f, 1f)) {
                assertEquals(z * wanted, behind(r.map(parallax(z, w, d)), w, d), 0.01f, "gain $gain, $z m")
            }
            assertEquals(0f, r.frameShiftM(w), "the frame stays on the screen")
        }
        assertNull(range(1f, w, d), "0 on the slider: as filmed")
    }

    @Test
    fun `deeper - infinity stays and everything up to the frame comes nearer by the same factor`() {
        for ((w, d) in screens) for (asked in listOf(1.1f, 1.5f, 2f)) {
            val r = assertNotNull(range(asked, w, d))
            assertTrue(r.gain > 1f && r.gain <= asked, "$w m: ${r.gain}")
            for (z in listOf(0f, 0.2f * d, d, 5 * d)) {
                assertEquals((d + z) / r.gain, seenM(r, parallax(z, w, d), w, d), (d + z) * 0.002f, "$asked on $w m, $z m behind")
            }
            // The eyes' way between two layers, as an angle: gain times as filmed.
            val far = r.farShare * 0.9f
            assertEquals(far * r.gain, r.map(far) - r.map(0f), 1e-6f)
            for (beyond in listOf(1f, 1.7f, 4f)) {
                val p = r.farShare * beyond
                assertEquals(p, r.map(p) - 2 * r.frameShiftM(w) / w, 1e-6f, "infinity and beyond: exactly as filmed")
            }
        }
        assertEquals(2f, range(2f, 6.64f, 5.25f)!!.gain, "the user's large screen: all of it")
        assertEquals(1.69f, range(2f, 3.98f, 2.5f)!!.gain, 0.01f)
    }

    @Test
    fun `the frame of a deeper film turns the eyes by 1 degree at most, the film's own shift included`() {
        for ((w, d) in screens) {
            val shift = maxOf(0f, (0.01f - eyes / w) * w / 2)
            val r = assertNotNull(range(2f, w, d, shift))
            val turn = Math.toDegrees((2.0 * (shift + r.frameShiftM(w))) / d)
            assertTrue(turn < if (d < 1.5f) 1.05 else 1.01, "$w m at $d m: $turn")
            assertTrue(r.gain >= 1.25f)
        }
        // Every step is the same part of the whole.
        for ((w, d) in screens) {
            val whole = range(2f, w, d)!!.gain - 1f
            for (level in 1..10) assertEquals(whole * level / 10, range(1f + level / 10f, w, d)!!.gain - 1f, 1e-5f)
        }
    }

    @Test
    fun `what is in front of the frame is never flattened, and very near things only go with it`() {
        for ((w, d) in screens) {
            val r = assertNotNull(range(2f, w, d))
            val limit = r.nearLimit / (1 - r.nearLimit) * r.farShare
            assertEquals(-limit * (1 + (r.gain - 1) / 2), r.map(-limit), 1e-5f, "half of the gain at the limit")
            var last = r.map(0f)
            for (i in 1..400) {
                val p = -limit * i / 50
                val q = r.map(p)
                assertTrue(last - q >= limit / 50 * 0.86f, "$w m at $p: layers stay at least as far apart as filmed, almost")
                assertTrue(p - q in -1e-7f..limit * 0.51f, "$w m at $p: $q")
                last = q
            }
        }
    }

    @Test
    fun `steady from the nearest to the farthest point, for every step and screen`() {
        for ((w, d) in listOf(6.64f to 5.25f, 2.4f to 2.5f, 1f to 1f, 14.8f to 11f)) for (level in -10..10) {
            val r = range(1f + level / 10f, w, d) ?: continue
            var last = Float.NEGATIVE_INFINITY
            for (i in -80..80) {
                val p = i / 1000f
                val q = r.map(p)
                assertTrue(q >= last - 1e-7f, "$level on $w m at $p: $q after $last")
                assertTrue(if (p < 0) q <= 1e-7f else q >= -1e-7f, "never through the frame")
                if (level > 0) assertTrue(abs(q) >= abs(p) - 1e-6f, "deeper is never flatter") else assertTrue(abs(q) <= abs(p) + 1e-7f)
                last = q
            }
        }
    }

    @Test
    fun `nothing jumps from one step to the next`() {
        for ((w, d) in screens) for (i in -60..60) {
            val p = i / 1000f
            // As the eyes see it, the frame's move included.
            val steps = (-10..10).map { level ->
                val r = range(1f + level / 10f, w, d)
                (r?.map(p) ?: p) - 2 * (r?.frameShiftM(w) ?: 0f) / w
            }
            if (p >= 0) {
                for ((a, b) in steps.take(11).zipWithNext()) assertTrue(b - a <= p * 0.2f + 1e-6f, "$w m, $p: $a to $b")
            } else {  // in metres: close to the eyes a small distance is a large parallax
                val metres = steps.take(11).map { behind(it, w, d) }
                for ((a, b) in metres.zipWithNext()) assertTrue(a - b <= d * 0.1f + 0.001f, "$w m, $p: $a to $b m")
            }
            // Above 0: ten equal steps towards the viewer, the first one like the others.
            val whole = steps[10] - steps[20]
            for ((a, b) in steps.drop(10).zipWithNext()) assertEquals(whole / 10, a - b, 2e-6f, "$w m, $p")
            assertTrue(whole >= -1e-6f)
            assertEquals(0f, steps.first(), 0f)
        }
    }

    @Test
    fun `more depth never turns the eyes outwards`() {
        for ((w, d) in screens) {
            val r = assertNotNull(range(2f, w, d))
            for (i in -200..600) {
                val p = r.farShare * i / 100f
                assertTrue(r.map(p) - 2 * r.frameShiftM(w) / w <= p + 1e-6f, "$w m at $p")
            }
        }
    }

    @Test
    fun `a film that floats nearer keeps its own infinity`() {
        val (w, d) = 14.8f to 11.25f
        val shift = (0.01f - eyes / w) * w / 2  // as FilmPosition: 1 % is parallel
        val r = assertNotNull(range(2f, w, d, shift))
        assertEquals(0.01f, r.farShare, 1e-5f)
        assertEquals(0f, r.map(0f))
        for (p in listOf(0f, 0.002f, 0.005f, 0.009f)) {
            assertEquals(seenM(null, p, w, d, shift) / r.gain, seenM(r, p, w, d, shift), 0.05f, "$p")
        }
        val flat = assertNotNull(range(0.5f, w, d, shift))
        val plane = seenM(null, 0f, w, d, shift)
        assertEquals((seenM(null, 0.002f, w, d, shift) - plane) / 2, seenM(flat, 0.002f, w, d, shift) - plane, 0.02f)
    }

    @Test
    fun `a layer in front moves with the film's depth`() {
        val (w, d) = 6.64f to 5.25f
        val shift = eyes / 2 * 1f / (d - 1f)  // 1 m in front
        assertEquals(0f, range(0f, w, d)!!.eyeShiftM(shift, w), 1e-6f)
        val r = range(2f, w, d)!!
        assertEquals(-r.map(-2 * shift / w) * w / 2, r.eyeShiftM(shift, w), 1e-7f)
        assertTrue(r.eyeShiftM(shift, w) > shift * 1.9f)
    }

    @Test
    fun `nonsense changes nothing`() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -1f)) {
            assertNull(range(2f, bad, 5f))
            assertNull(range(2f, 5f, bad))
        }
        assertNull(range(Float.NaN, 5f, 5f))
        assertTrue(range(2f, 5f, 5f)!!.map(Float.NaN).isNaN())
    }
}

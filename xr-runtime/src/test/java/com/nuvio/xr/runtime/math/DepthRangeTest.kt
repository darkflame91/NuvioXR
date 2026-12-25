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

    private fun range(gain: Float, widthM: Float, distanceM: Float, shiftM: Float = 0f) =
        DepthRange.forFilm(gain, widthM, distanceM, eyes, shiftM)

    @Test
    fun `the user's example, to the centimetre`() {
        // A 1 m in front of the screen, B on it, C 1 m behind it; the user's screen, 5.25 m away.
        val (w, d) = 6.64f to 5.25f
        for ((gain, wanted) in mapOf(0f to 0f, 0.5f to 0.5f, 1.5f to 1.5f, 2f to 2f)) {
            val r = assertNotNull(range(gain, w, d))
            for (z in listOf(-1f, 0f, 1f)) {
                assertEquals(z * wanted, behind(r.map(parallax(z, w, d)), w, d), 0.01f, "gain $gain, $z m")
            }
        }
        assertNull(range(1f, w, d), "0 on the slider: as filmed")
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
                assertTrue(if (p < 0) q <= 1e-7f else q >= -1e-7f, "never through the screen")
                if (level > 0) assertTrue(abs(q) >= abs(p) - 1e-6f, "deeper is never flatter") else assertTrue(abs(q) <= abs(p) + 1e-7f)
                last = q
            }
        }
    }

    @Test
    fun `nothing jumps from one step to the next`() {
        for ((w, d) in listOf(6.64f to 5.25f, 2.4f to 2.5f)) for (i in -60..60) {
            val p = i / 1000f
            val steps = (-10..10).map { range(1f + it / 10f, w, d)?.map(p) ?: p }
            if (p >= 0) {
                for ((a, b) in steps.zipWithNext()) assertTrue(b - a <= p * 0.2f + 1e-6f, "$w m, $p: $a to $b")
            } else {  // in metres: close to the eyes a small distance is a large parallax
                val metres = steps.map { behind(it, w, d) }
                for ((a, b) in metres.zipWithNext()) assertTrue(a - b <= d * 0.1f + 0.001f, "$w m, $p: $a to $b m")
            }
            assertEquals(0f, steps.first(), 0f)
        }
    }

    @Test
    fun `more depth never turns the eyes outwards, and stays comfortable in front`() {
        for ((w, d) in listOf(6.64f to 5.25f, 2.4f to 2.5f, 1.2f to 1.5f)) {
            val r = assertNotNull(range(2f, w, d))
            for (i in 0..99) assertTrue(r.map(r.farShare * i / 100f) < r.farShare)
            assertEquals(r.farShare * 1.7f, r.map(r.farShare * 1.7f), "what is beyond infinity in the film stays")
            // Never more than a third of the way is left, unless the film itself is nearer.
            for (i in 1..50) {
                val z = behind(r.map(-i / 1000f), w, d)
                val asFilmed = behind(-i / 1000f, w, d)
                assertTrue(z >= -d * 2 / 3 - 0.001f || z >= asFilmed - 0.001f, "$z m from $asFilmed m at $w m")
            }
        }
    }

    @Test
    fun `a film that floats nearer keeps its own plane and its own infinity`() {
        val (w, d) = 14.8f to 11f
        val shift = (0.01f - eyes / w) * w / 2  // as FilmPosition: 1 % is parallel
        val r = assertNotNull(range(2f, w, d, shift))
        assertEquals(0.01f, r.farShare, 1e-5f)
        assertEquals(0f, r.map(0f))
        // On the retina: what the viewer sees = parallax minus the shift; distances from the film's plane double.
        val plane = behind(-2 * shift / w, w, d)
        for (p in listOf(-0.002f, 0.002f, 0.005f)) {
            val before = behind(p - 2 * shift / w, w, d) - plane
            val after = behind(r.map(p) - 2 * shift / w, w, d) - plane
            assertEquals(2 * before, after, abs(before) * 0.01f, "$p")
        }
    }

    @Test
    fun `a layer in front moves with the film's depth`() {
        val (w, d) = 6.64f to 5.25f
        val shift = eyes / 2 * 1f / (d - 1f)  // 1 m in front
        assertEquals(0f, range(0f, w, d)!!.eyeShiftM(shift, w), 1e-6f)
        val twice = range(2f, w, d)!!.eyeShiftM(shift, w)
        assertEquals(-2f, behind(-2 * twice / w, w, d), 0.01f)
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

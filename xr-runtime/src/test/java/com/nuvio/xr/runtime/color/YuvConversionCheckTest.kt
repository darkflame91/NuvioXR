package com.nuvio.xr.runtime.color

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YuvConversionCheckTest {

    private val hdr = XrVideoColor(XrVideoColor.Transfer.PQ, XrVideoColor.Primaries.BT2020, bitDepth = 10)

    /** Samples as the native diagnostic writes them, the "driver" converting with [driver] (8-bit read-back). */
    private fun samples(driver: XrVideoColor, chroma: Double, seed: Int = 1): FloatArray {
        val random = Random(seed)
        val u = ColorMath.uniforms(driver, XrToneMapping.DEFAULT)
        val out = FloatArray(64 * 6)
        fun q(v: Double) = (Math.round(v.coerceIn(0.0, 1.0) * 255) / 255.0).toFloat()
        for (i in 0 until 64) {
            val yuv = doubleArrayOf(0.2 + 0.6 * random.nextDouble(), 0.5 + chroma * (random.nextDouble() - 0.5), 0.5 + chroma * (random.nextDouble() - 0.5))
            val rgb = ColorMath.yuvToRgb(yuv, u)
            for (c in 0..2) out[i * 6 + c] = q(rgb[c])
            for (c in 0..2) out[i * 6 + 3 + c] = q(yuv[c])
        }
        return out
    }

    @Test
    fun identifiesTheDriverConversion() {
        val asBt2020 = YuvConversionCheck.classify(samples(hdr, 0.4), hdr)
        assertEquals("bt2020-limited", asBt2020.best)
        assertFalse(asBt2020.ambiguous)
        assertEquals(true, asBt2020.implicitMatchesExpected)

        val asBt709 = YuvConversionCheck.classify(samples(hdr.copy(primaries = XrVideoColor.Primaries.BT709), 0.4), hdr)
        assertEquals("bt709-limited", asBt709.best)
        assertEquals(false, asBt709.implicitMatchesExpected)

        val full = YuvConversionCheck.classify(samples(hdr.copy(primaries = XrVideoColor.Primaries.BT601, range = XrVideoColor.Range.FULL), 0.4), hdr)
        assertEquals("bt601-full", full.best)
    }

    @Test
    fun greyFramesAreAmbiguous() {
        val grey = YuvConversionCheck.classify(samples(hdr, 0.0), hdr)
        assertTrue(grey.ambiguous)
        assertNull(grey.implicitMatchesExpected)
    }

    @Test
    fun noYuvTargetMeansNoVerdict() {
        val raw = samples(hdr, 0.4)
        for (i in 0 until 64) for (c in 3..5) raw[i * 6 + c] = -1f
        val result = YuvConversionCheck.classify(raw, hdr)
        assertNull(result.best)
        assertTrue(result.ambiguous)
        assertEquals(64, result.samples)
    }
}

package com.nuvio.xr.runtime.depth

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class DepthPacerTest {
    @Test
    fun fastInferenceIsCappedAtTheMaximumRate() {
        val pacer = DepthPacer(maxHz = 15f, duty = 0.5f)
        val mode = pacer.record(20f)  // the warm-up run still gets paced
        assertEquals(DepthPacer.Mode.NORMAL, mode)
        // 20 ms run: the duty wait is 20 ms, the rate cap 66.7 - 20 = 46 ms -> period ~66 ms (15 Hz).
        assertEquals(46L, pacer.delayMs(20f, mode))
    }

    @Test
    fun typicalInferenceKeepsTheDutyCycle() {
        val pacer = DepthPacer()  // 60 % duty
        repeat(5) { pacer.record(100f) }
        val mode = pacer.mode()
        assertEquals(DepthPacer.Mode.NORMAL, mode)
        assertEquals(66L, pacer.delayMs(100f, mode))  // 100 ms run + 66 ms wait = 6 Hz
    }

    @Test
    fun slowMeanOrModerateThermalLowersTheDuty() {
        val pacer = DepthPacer()
        repeat(6) { pacer.record(300f) }
        assertEquals(DepthPacer.Mode.SLOW, pacer.mode())
        assertEquals(609L, pacer.delayMs(300f, DepthPacer.Mode.SLOW))  // 300 * (1 / 0.33 - 1)
        val cool = DepthPacer()
        assertEquals(DepthPacer.Mode.SLOW, cool.record(50f, thermalStatus = DepthPacer.THERMAL_MODERATE))
    }

    @Test
    fun verySlowOrSevereThermalDegradesWithCooldown() {
        val pacer = DepthPacer(cooldownMs = 30_000L)
        repeat(4) { pacer.record(700f) }
        assertEquals(DepthPacer.Mode.DEGRADED, pacer.mode())
        assertEquals(30_000L, pacer.delayMs(700f, DepthPacer.Mode.DEGRADED))
        pacer.reset()
        assertEquals(DepthPacer.Mode.NORMAL, pacer.mode())
        assertEquals(DepthPacer.Mode.DEGRADED, DepthPacer().record(10f, thermalStatus = DepthPacer.THERMAL_SEVERE))
    }

    @Test
    fun oneSlowWarmUpRunDoesNotDegrade() {
        val pacer = DepthPacer()
        assertEquals(DepthPacer.Mode.NORMAL, pacer.record(2_000f))  // warm-up: not recorded
        repeat(3) { assertEquals(DepthPacer.Mode.NORMAL, pacer.record(80f)) }
        assertEquals(80f, pacer.meanMs)
    }

    @Test
    fun rgbaBecomesPlanarRgbInUnitRange() {
        // 2 x 1 pixels: (255, 0, 128, 7) and (1, 254, 0, 255); alpha ignored.
        val rgba = byteArrayOf(255.toByte(), 0, 128.toByte(), 7, 1, 254.toByte(), 0, 255.toByte())
        val out = FloatArray(6)
        DepthTensor.rgbaToPlanarRgb(rgba, 2, 1, out)
        val expected = floatArrayOf(1f, 1 / 255f, 0f, 254 / 255f, 128 / 255f, 0f)
        for (i in expected.indices) assertEquals(expected[i], out[i], 1e-6f, "index $i")
        assertTrue(out.all { it in 0f..1f })
    }
}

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

    /** BL52: the time a picture takes to arrive is part of the pause, not added to it. */
    @Test
    fun anEarlyRequestShortensTheWaitNotThePause() {
        val pacer = DepthPacer()
        assertEquals(26L, pacer.delayMs(100f, DepthPacer.Mode.NORMAL, captureMs = 40f))  // 66 - 40
        assertEquals(0L, pacer.delayMs(20f, DepthPacer.Mode.NORMAL, captureMs = 60f))
        assertEquals(pacer.cooldownMs, pacer.delayMs(100f, DepthPacer.Mode.DEGRADED, captureMs = 40f))
    }

    @Test
    fun aLargerInputMayTakeLongerBeforeItCountsAsSlow() {
        fun modeAt(ms: Float, w: Int, h: Int): DepthPacer.Mode {
            val pacer = DepthPacer.forModel(w * h, DepthPacer.DEFAULT_DUTY, DepthPacer.DEFAULT_MAX_HZ)
            repeat(5) { pacer.record(ms) }
            return pacer.mode()
        }
        assertEquals(DepthPacer.Mode.SLOW, modeAt(300f, 384, 224))
        assertEquals(DepthPacer.Mode.DEGRADED, modeAt(550f, 384, 224))
        assertEquals(DepthPacer.Mode.NORMAL, modeAt(300f, 512, 288))
        assertEquals(DepthPacer.Mode.SLOW, modeAt(550f, 512, 288))
        assertEquals(DepthPacer.Mode.DEGRADED, modeAt(700f, 512, 288))
    }

    /** BL52 b: the graphics chip's model takes R, G, B side by side. */
    @Test
    fun rgbaBecomesInterleavedRgb() {
        val rgba = byteArrayOf(-1, 0, 0, 9, 0, -1, 0, 9, /* second row */ 0, 0, -1, 9, 51, 102, -103, 9)
        val out = FloatArray(2 * 2 * 3)
        DepthTensor.rgbaToInterleavedRgb(rgba, 2, 2, out)
        assertEquals(listOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0.2f, 0.4f, 0.6f), out.toList())
    }

    /** BL52 b: it gives each 2x2 block as four values. */
    @Test
    fun packedMapsAreUnpacked() {
        val width = 4
        val rows = 6
        val map = FloatArray(width * rows) { it.toFloat() }
        val packed = FloatArray(width * rows) { i ->
            val block = i / 4
            val x = block % (width / 2) * 2 + i % 4 % 2
            val y = block / (width / 2) * 2 + i % 4 / 2
            map[y * width + x]
        }
        assertEquals(map.toList(), FloatArray(width * rows).also { DepthTensor.unpack2x2(packed, width, rows, it) }.toList())
    }

    /** BL52 b: with half of the duty the pause makes the inferences half as frequent. */
    @Test
    fun aSmallerShareMakesTheRateLower() {
        val pacer = DepthPacer(maxHz = 15f, duty = 0.5f)
        assertEquals(100L, pacer.delayMs(100f, DepthPacer.Mode.NORMAL))
        assertEquals(300L, pacer.delayMs(100f, DepthPacer.Mode.NORMAL, share = 0.5f))
        assertEquals(270L, pacer.delayMs(100f, DepthPacer.Mode.NORMAL, captureMs = 30f, share = 0.5f))
    }

    @Test
    fun noShareMakesThePauseLongerThanASecond() {
        val pacer = DepthPacer(maxHz = 15f, duty = 0.5f)
        assertEquals(1_000L, pacer.delayMs(100f, DepthPacer.Mode.NORMAL, share = 0.05f))
        assertEquals(1_000L, pacer.delayMs(300f, DepthPacer.Mode.NORMAL, captureMs = 30f, share = 0.1f))
        // A model that is slow by itself keeps its own pause.
        assertEquals(1_200L, pacer.delayMs(1_200f, DepthPacer.Mode.NORMAL))
        assertEquals(1_200L, pacer.delayMs(1_200f, DepthPacer.Mode.NORMAL, share = 0.1f))
    }

    @Test
    fun aFailedGraphicsChipHandsOverToTheProcessor() {
        val cpu = DepthModelSpec("a.onnx", "A int8")
        val gpu = DepthModelSpec("b.tflite", "B", runtime = DepthRuntime.GPU, processor = cpu)
        assertEquals(gpu, gpu.orProcessor(failed = false))
        assertEquals(cpu, gpu.orProcessor(failed = true))
        assertEquals(cpu, cpu.orProcessor(failed = true))
    }

    @Test
    fun tuningIsParsedAndCanBeTakenBack() {
        val t = DepthTuning.parse("threads=3, nice=9,cpus=0xF0,spin=1,duty=80,hz=20,early=0,oldedges=1", DepthTuning.DEFAULT)
        assertEquals(DepthTuning(3, 9, 0xF0, true, 0.8f, 20f, false, true), t)
        assertEquals(DepthTuning(3, null, 0xF0, true, 0.8f, 20f, false, true), DepthTuning.parse("nice=default", t!!))
        assertEquals(DepthTuning.DEFAULT, DepthTuning.parse("default", t))
        assertEquals(DepthTuning(share = 0.1f), DepthTuning.parse("share=10", DepthTuning.DEFAULT))
        for (bad in listOf("threads=9", "threads=x", "threads", "speed=1", "duty=0")) {
            assertEquals(null, DepthTuning.parse(bad, DepthTuning.DEFAULT), bad)
        }
    }

    @Test
    fun liveStatsCoverTheLastSeconds() {
        val live = DepthLiveStats()
        live.set("A", DepthLiveStats.State.LOADING, 0)
        assertTrue(live.snapshot(10).mapsPerSecond.isNaN())
        for (i in 0..50) live.add(inferMs = if (i < 30) 500f else 100f, totalMs = 120f, slowed = false, nowMs = 1_000L + i * 200)
        val now = live.snapshot(11_000)
        assertEquals(DepthLiveStats.State.RUNNING, now.state)
        assertEquals(5f, now.mapsPerSecond, 0.01f)
        assertEquals(120f, now.totalMs, 0.01f)
        assertTrue(live.snapshot(11_000).inferMs in 100f..200f)
        assertEquals(DepthLiveStats.State.WAITING, live.snapshot(14_500).state)
        assertEquals(0f, live.snapshot(14_500).mapsPerSecond)
        live.set("A", DepthLiveStats.State.RESTING, 15_000)
        assertEquals(DepthLiveStats.State.RESTING, live.snapshot(30_000).state, "a rest is not a pause")
        live.add(90f, 100f, slowed = true, nowMs = 46_000)
        assertEquals(DepthLiveStats.State.SLOWED, live.snapshot(46_100).state)
        live.set("B", DepthLiveStats.State.LOADING, 47_000)
        assertEquals("B", live.snapshot(47_100).model)
        assertTrue(live.snapshot(47_100).inferMs.isNaN(), "another model starts over")
    }
}

package com.nuvio.tv.xr.env

import com.nuvio.tv.xr.env.LoadGuard.Step
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class LoadGuardTest {
    private val period = 13_888_889L  // 72 Hz

    private inner class Run(val guard: LoadGuard = LoadGuard()) {
        var now = 1_000_000_000_000L
        var glow = false
        var scene = false
        var visible = true

        /** Runs until the first step or [seconds]; every [missEvery]th frame comes one period late (0 = none). */
        fun run(seconds: Float, missEvery: Int = 0, periods: Int = 2): Step? {
            val end = now + (seconds * 1e9).toLong()
            var n = 0
            while (now < end) {
                n++
                now += if (missEvery > 0 && n % missEvery == 0) period * periods else period
                guard.onFrame(now, period, visible, glow, scene)?.let { return it }
            }
            return null
        }
    }

    @Test
    fun givesUpOneThingAfterTheOther() {
        val r = Run().apply { glow = true; scene = true }
        var from = r.now
        fun took() = ((r.now - from) / 1e9f).also { from = r.now }
        assertEquals(Step.GLOW_OFF, r.run(60f, missEvery = 10))
        assertEquals(8f, took(), 0.1f)
        assertTrue(r.guard.missedShare in 0.08f..0.1f, "${r.guard.missedShare}")
        r.glow = false
        assertEquals(Step.LIGHTER_SCENE, r.run(60f, missEvery = 10))
        assertEquals(8f, took(), 0.1f)
        assertEquals(Step.SCENE_OFF, r.run(60f, missEvery = 10))
        assertEquals(8f, took(), 0.1f)
        // Chosen again: the lighter quality is already in use, so there is only one step left.
        r.scene = false
        r.run(1f)
        r.scene = true
        assertEquals(Step.SCENE_OFF, r.run(60f, missEvery = 2))
    }

    @Test
    fun aGlowAloneIsTheOnlyThingToGiveUp() {
        val r = Run().apply { glow = true }
        assertEquals(Step.GLOW_OFF, r.run(20f, missEvery = 2))
        r.glow = false
        assertNull(r.run(60f, missEvery = 2))
    }

    @Test
    fun nothingHappensWithSceneAndGlowOff() {
        assertNull(Run().run(120f, missEvery = 1))
    }

    @Test
    fun fewMissesAndSingleStopsAreFine() {
        val r = Run().apply { scene = true }
        assertNull(r.run(60f))
        assertNull(r.run(60f, missEvery = 25), "4 %")
        repeat(5) { assertNull(r.run(5f, missEvery = 200, periods = 40), "one stop of half a second") }
        assertEquals(Step.LIGHTER_SCENE, r.run(20f, missEvery = 18), "5.3 %")
    }

    @Test
    fun startsAnewAfterReadySleepAndFilmChange() {
        val r = Run().apply { scene = true }
        assertNull(r.run(2.8f, missEvery = 2), "a scene that just appeared")
        assertNull(r.run(5f), "and what was missed then does not count later")
        r.now += 60_000_000_000L
        assertNull(r.run(2.8f, missEvery = 2), "after sleep")
        r.guard.settle()
        assertNull(r.run(7.5f, missEvery = 2), "new film: 3 s and a whole window")
        assertEquals(Step.LIGHTER_SCENE, r.run(1f, missEvery = 2))
        r.visible = false
        assertNull(r.run(60f, missEvery = 2), "system menu, or a scene still loading")
        r.visible = true
        assertNull(r.run(7.5f, missEvery = 2))
        assertEquals(Step.SCENE_OFF, r.run(1f, missEvery = 2))
    }

    @Test
    fun aSeekAndBufferingAreNoOverloadButPlayingIs() {
        val r = Run().apply { scene = true }
        var position = 60_000L
        fun play(seconds: Int, step: Long = 100, buffering: Boolean = false): Step? {
            repeat(seconds * 10) {
                position += step
                r.guard.onPlayer(position, buffering)
                r.run(0.1f, missEvery = 3)?.let { return it }
            }
            return null
        }
        assertNull(play(7))
        position += 10_000
        assertNull(play(7), "a seek forward")
        position -= 10_000
        assertNull(play(7), "and back")
        assertNull(play(60, step = 0, buffering = true), "the stream is slow, not the headset")
        assertNull(play(7))
        assertEquals(Step.LIGHTER_SCENE, play(2))
        assertEquals(Step.SCENE_OFF, play(9, step = 200), "double speed is no seek")
    }

    @Test
    fun sleepAndDisplayTimeJumpsAreNoMissAtAnyRate() {
        for (hz in listOf(36, 60, 72, 90)) {
            val guard = LoadGuard()
            val period = 1_000_000_000L / hz
            var now = 1_000_000_000L
            repeat(hz * 60) { i ->
                now += when (i % (hz * 4)) {
                    0 -> 30_000_000_000L  // slept
                    hz -> -period  // the runtime corrects its prediction
                    2 * hz -> 5 * period
                    else -> period
                }
                assertNull(guard.onFrame(now, period, true, glow = true, scene = true), "$hz Hz")
            }
            repeat(hz * 60) { i ->
                now += if (i % hz == 0) 5 * period else period + (if (i % 2 == 0) period / 4 else -period / 4)
                assertNull(guard.onFrame(now, period, true, glow = true, scene = true), "$hz Hz, uneven")
            }
        }
    }

    @Test
    fun aChangedRefreshRateIsNoMiss() {
        val guard = LoadGuard()
        var now = 1_000_000_000L
        repeat(120 * 20) { now += 8_333_333; assertNull(guard.onFrame(now, 8_333_333, true, glow = false, scene = true)) }
        repeat(72 * 20) { now += period; assertNull(guard.onFrame(now, period, true, glow = false, scene = true)) }
    }

    /** BL52 b: the depth model's own guard ([com.nuvio.xr.runtime.depth.DepthYield]) leaves out the same moments. */
    @Test
    fun saysWhenThePlayerIsBusy() {
        val guard = LoadGuard()
        guard.onPlayer(60_000L, buffering = false)
        assertFalse(guard.onPlayer(60_200L, buffering = false))
        assertTrue(guard.onPlayer(60_200L, buffering = true))
        assertTrue(guard.onPlayer(90_000L, buffering = false), "a seek")
        assertFalse(guard.onPlayer(90_100L, buffering = false))
    }
}

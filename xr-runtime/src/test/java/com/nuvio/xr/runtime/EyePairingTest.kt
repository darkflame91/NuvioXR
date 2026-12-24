package com.nuvio.xr.runtime

import kotlin.math.roundToLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EyePairingTest {
    private val left = EyeTagRing.LEFT
    private val right = EyeTagRing.RIGHT

    /** A released eye frame: presentation time, release (display) time, and when its buffer reaches the queue. */
    private class Frame(val ptsNs: Long, val releaseNs: Long, val arrivalNs: Long, val eye: Int)

    /** Producer queue, texture and display of one screen, driven by [run]. */
    private class Screen(val lead: Int = EyeTagRing.LEFT, val pairRate: Float = FPS / 2) : EyePairSequencer.Port {
        val ring = EyeTagRing()
        val tagger = EyePairTagger()
        val trace = EyePairTrace()
        val queue = ArrayDeque<Long>()
        val shown = mutableListOf<Pair<Int, Long>>()
        var hidden = false
        var texture = 0L
        val seq = EyePairSequencer(this)

        override fun queued() = queue.size
        override fun acquire(): Long? = queue.removeFirstOrNull()?.also { texture = it }
        override fun tagOf(timestampNs: Long) = ring.tagOf(timestampNs)
        override fun tagAfter(timestampNs: Long) = ring.tagAfter(timestampNs)
        override fun hide() { hidden = true }
        override fun show(timestampNs: Long, eye: Int, pair: Long, acquiredNs: Long) {
            assertEquals(texture, timestampNs, "shows what the texture holds")
            hidden = false
            shown += eye to pair
            trace.onShown(eye, pair)
        }
        override fun flush() = assertTrue(!hidden)

        fun release(f: Frame) {
            ring.put(f.releaseNs, f.eye, tagger.pairOf(f.ptsNs / 1000, f.eye, lead, pairRate))
            queue += f.releaseNs
        }

        fun run(frames: List<Frame>, hz: Double, endNs: Long, predictNs: Long = 38_000_000L) {
            val period = (1e9 / hz).roundToLong()
            val pending = ArrayDeque(frames)
            var n = 0L
            while (n * period < endNs) {
                val display = START + n * period
                val now = display - predictNs
                while (pending.isNotEmpty() && pending.first().arrivalNs <= now) release(pending.removeFirst())
                seq.step(display, period, now, lead)
                trace.endFrame()
                n++
            }
        }
    }

    /** ExoPlayer-like release: up to 50 ms early on a 10 ms loop, release times snapped to the display's vsyncs. */
    private fun stream(count: Int, hz: Double, fps: Double = FPS.toDouble(), seed: Int = 1): List<Frame> {
        val rnd = Random(seed)
        val vsync = 1e9 / hz
        var last = 0L
        return (0 until count).map { i ->
            val t = 60_000_000L + (i * 1e9 / fps).roundToLong()
            val snapped = START + (((t + rnd.nextLong(-300_000, 300_000)) / vsync).roundToLong() * vsync).roundToLong() + 6_900_000L
            val arrival = maxOf(last, START + t - 50_000_000L + rnd.nextLong(0, 11_000_000))
            last = arrival
            Frame(t, snapped, arrival, i % 2)
        }
    }

    private fun gaps(s: Screen, eye: String) = s.trace.summary().substringAfter("gaps$eye={").substringBefore("}")

    @Test
    fun `film at 72 Hz changes both eyes together every third display frame`() {
        for (seed in 1..20) {
            val s = Screen()
            s.run(stream(960, 72.0, seed = seed), 72.0, 21_000_000_000L)
            assertEquals(0, s.trace.splitFrames, s.trace.summary())
            assertEquals(480, s.seq.pairs)
            assertEquals(0, s.seq.orphans + s.seq.solos + s.seq.skipped)
            assertEquals(gaps(s, "L"), gaps(s, "R"))
            val uneven = gaps(s, "L").split(",").filterNot { it.startsWith("3:") }.sumOf { it.substringAfter(":").toInt() }
            assertTrue(uneven <= 4, "cadence ${s.trace.summary()}")
        }
    }

    @Test
    fun `film at 90 Hz stays paired with gaps of three and four`() {
        val s = Screen()
        s.run(stream(960, 90.0), 90.0, 21_000_000_000L)
        assertEquals(0, s.trace.splitFrames)
        assertEquals(480, s.seq.pairs)
        assertTrue(gaps(s, "L").split(",").all { it.substringBefore(":").toInt() in 2..5 }, s.trace.summary())
    }

    @Test
    fun `a dropped eye costs its picture but never splits the eyes or shifts later pairs`() {
        for (dropped in 100..101) {
            val s = Screen()
            s.run(stream(400, 72.0).filterIndexed { i, _ -> i != dropped }, 72.0, 9_000_000_000L)
            assertEquals(0, s.trace.splitFrames, s.trace.summary())
            assertEquals(199, s.seq.pairs)
            assertEquals(1, s.seq.orphans)
        }
    }

    @Test
    fun `losing a partner and the next lead does not pair two pictures`() {
        val s = Screen()
        s.run(stream(400, 72.0).filterIndexed { i, _ -> i != 101 && i != 102 }, 72.0, 9_000_000_000L)
        assertEquals(0, s.trace.splitFrames)
        assertEquals(198, s.seq.pairs)
        assertEquals(2, s.seq.orphans)
    }

    @Test
    fun `lost counts pictures, not eyes`() {
        fun lost(frames: List<Frame>) = Screen().also { it.run(frames, 72.0, 9_000_000_000L) }.let { it.seq.lost to it.seq.orphans }
        val all = stream(400, 72.0)
        assertEquals(0L to 0L, lost(all))
        assertEquals(1L to 1L, lost(all.filterIndexed { i, _ -> i != 101 }))
        // HF22: the decoder puts out both eyes of one picture two pictures apart: neither can be matched.
        val moved = all.toMutableList().apply { add(205, removeAt(201)) }
        assertEquals(1L to 2L, lost(moved.mapIndexed { i, f -> Frame(f.ptsNs, all[i].releaseNs, all[i].arrivalNs, f.eye) }))
    }

    @Test
    fun `a stream that only delivers one eye keeps playing in 2D`() {
        for (eye in 0..1) {
            val s = Screen()
            s.run(stream(960, 72.0).filterIndexed { i, _ -> i < 200 || i % 2 == eye }, 72.0, 20_000_000_000L)
            assertTrue(s.seq.solos > 40, "eye $eye: ${s.seq.solos}")
            assertEquals(0, s.trace.splitFrames)
        }
    }

    @Test
    fun `a single frame after a paused seek goes to both eyes and its partner completes it`() {
        for (eye in 0..1) {
            val s = Screen()
            val frames = stream(4, 72.0).drop(eye)
            s.run(frames.take(1), 72.0, 1_000_000_000L)
            assertEquals(listOf(EyeTagRing.NONE), s.shown.map { it.first })
            s.queue.clear()
            frames.drop(1).forEach(s::release)
            var t = START + 2_000_000_000L
            var completions = 0
            repeat(6) {
                if (s.seq.step(t, 13_888_889L, t, left) && s.seq.completedOnly) completions++
                t += 13_888_889L
            }
            val rest = s.shown.drop(1).map { it.first }
            assertEquals(if (eye == left) listOf(right, left, right) else listOf(left, right), rest)
            // RV11: completing the picture that both eyes already show is not a new picture.
            assertEquals(if (eye == left) 1 else 0, completions)
        }
    }

    @Test
    fun `a right base view leads its pairs`() {
        val s = Screen(lead = right)
        s.run(stream(400, 72.0).drop(1), 72.0, 9_000_000_000L)
        assertEquals(0, s.trace.splitFrames)
        assertEquals(199, s.seq.pairs)
        assertEquals(listOf(right, left), s.shown.take(2).map { it.first })
    }

    @Test
    fun `a backlog after a stall is caught up in whole pairs`() {
        val s = Screen()
        val stall = START + 3_000_000_000L
        s.run(stream(400, 72.0).map { f ->
            if (f.arrivalNs in stall..stall + 300_000_000L) Frame(f.ptsNs, f.releaseNs, stall + 300_000_000L, f.eye) else f
        }, 72.0, 9_000_000_000L)
        assertEquals(0, s.trace.splitFrames, s.trace.summary())
        assertTrue(s.seq.skipped > 0)
        assertTrue(s.seq.pairs > 185, "${s.seq.pairs}")
    }

    @Test
    fun `untagged frames show on both eyes`() {
        val s = Screen()
        s.queue += 5L
        assertTrue(s.seq.step(START, 13_888_889L, START, left))
        assertEquals(listOf(EyeTagRing.NONE), s.shown.map { it.first })
    }

    private companion object {
        const val START = 1_000_000_000_000L
        const val FPS = 47.952045f
    }
}

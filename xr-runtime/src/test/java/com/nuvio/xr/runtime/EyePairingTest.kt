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

    /** 50 pictures with both eyes, then the [next] frames, seen by steps of one display frame: what was shown, and after how long. */
    private fun afterAPicture(next: List<Pair<Frame, Long>>, forNs: Long = 1_000_000_000L, seekNs: Long = Long.MAX_VALUE): List<Pair<Int, Long>> {
        val s = Screen()
        s.run(stream(100, 72.0), 72.0, 3_000_000_000L)
        assertEquals(50, s.seq.pairs)
        val pending = ArrayDeque(next)
        val start = START + 5_000_000_000L
        val out = mutableListOf<Pair<Int, Long>>()
        var t = 0L
        while (t < forNs) {
            while (pending.isNotEmpty() && pending.first().second <= t) s.release(pending.removeFirst().first)
            if (seekNs in t - 13_888_888L..t) s.ring.breakPair()
            val before = s.shown.size
            s.seq.step(start + t, 13_888_889L, start + t, left)
            s.shown.drop(before).forEach { out += it.first to t }
            t += 13_888_889L
        }
        return out
    }

    @Test
    fun `after a seek the picture before stays until both eyes of the new one are there`() {
        val base = START + 5_000_000_000L
        fun lead(at: Long) = Frame(90_000_000_000L, base + at, 0, left) to at
        fun partner(at: Long) = Frame(90_020_854_000L, base + 20_854_000L, 0, right) to at
        // The partner 0.26 s late, as when it waited for the sound to start (BL18).
        val late = afterAPicture(listOf(lead(0), partner(260_000_000L)))
        assertEquals(listOf(left, right), late.map { it.first })
        assertTrue(late.all { it.second in 260_000_000L..275_000_000L }, "$late")
        // At once: no delay beyond its own time.
        val soon = afterAPicture(listOf(lead(0), partner(10_000_000L)))
        assertEquals(listOf(left, right), soon.map { it.first })
        assertTrue(soon.all { it.second <= 28_000_000L }, "$soon")
    }

    @Test
    fun `a seek between the eyes never shows the first one, also when the new position loads slowly`() {
        val base = START + 5_000_000_000L
        val old = Frame(50_000_000_000L, base + 40_000_000L, 0, left) to 0L
        for (loadNs in listOf(150_000_000L, 300_000_000L, 2_000_000_000L)) {
            val new = listOf(Frame(90_000_000_000L, base + loadNs, 0, left) to loadNs, Frame(90_020_854_000L, base + loadNs + 20_854_000L, 0, right) to loadNs + 10_000_000L)
            val shown = afterAPicture(listOf(old) + new, 3_000_000_000L, seekNs = 20_000_000L)
            assertEquals(listOf(left, right), shown.map { it.first }, "$loadNs")
            assertTrue(shown.all { it.second - loadNs in 0..42_000_000L }, "$shown")
        }
    }

    @Test
    fun `a seek after both eyes were released still shows them`() {
        val base = START + 5_000_000_000L
        val shown = afterAPicture(listOf(Frame(50_000_000_000L, base + 40_000_000L, 0, left) to 0L, Frame(50_020_854_000L, base + 60_854_000L, 0, right) to 0L), seekNs = 14_000_000L)
        assertEquals(listOf(left, right), shown.map { it.first })
    }

    @Test
    fun `many seeks do not push the tags of waiting frames out, and untagged video gets none`() {
        val ring = EyeTagRing(4)
        ring.breakPair()
        assertTrue(!ring.hasTags)
        ring.put(1, left, 7)
        repeat(10) { ring.breakPair() }
        assertEquals(7L, ring.tagOf(1)?.pair)
        assertEquals(EyeTagRing.BROKEN, ring.tagAfter(1)?.pair)
        ring.put(2, left, 8)
        assertEquals(null, ring.tagAfter(2))
    }

    @Test
    fun `a second view that never comes holds the picture for half a second at most`() {
        val base = START + 5_000_000_000L
        for (eye in 0..1) {
            val next = List(2) { i -> Frame(90_000_000_000L + i * 5_000_000_000L, base + i * 700_000_000L, 0, eye) to i * 700_000_000L }
            val shown = afterAPicture(next, 1_000_000_000L)
            assertEquals(listOf(EyeTagRing.NONE, EyeTagRing.NONE), shown.map { it.first })
            assertTrue(shown[0].second in EyePairSequencer.PARTNER_NS..EyePairSequencer.PARTNER_NS + 14_000_000L)
            assertTrue(shown[1].second - 700_000_000L <= EyePairSequencer.SOLO_NS + 28_000_000L, "2D by now: the short wait")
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

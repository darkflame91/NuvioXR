package com.nuvio.xr.bitstream.disc

import com.nuvio.xr.bitstream.disc.DependentViewReader.Step
import java.util.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class DependentViewTest {
    private val frame = 3753L

    /** Access units of about [size] bytes, a B picture between every two others, as decoded. */
    private fun units(count: Int, size: Int, type: Int, seed: Int) = Random(seed.toLong()).let { random ->
        List(count) { i ->
            val shown = if (i == 0) 0 else if (i % 2 == 1) i + 1 else i - 1
            val body = ByteArray(size / 2 + random.nextInt(size)) { (1 + random.nextInt(255)).toByte() }
            TestClip.Unit(90_000 + shown * frame, byteArrayOf(0, 0, 0, 1, type.toByte()) + body)
        }
    }

    private val delimiter = byteArrayOf(0, 0, 0, 1, 24, 0x10)
    private fun withDelimiters(units: List<TestClip.Unit>) = units.map { TestClip.Unit(it.pts, delimiter + it.data) }

    private fun assertUnits(expected: List<TestClip.Unit>, actual: List<DependentUnit>) {
        assertEquals(expected.map { it.pts }, actual.map { it.pts })
        // Without the delimiter the unit starts at the three bytes of its start code.
        expected.zip(actual).forEach { (e, a) -> assertContentEquals(e.data.copyOfRange(1, e.data.size), a.data) }
    }

    @Test
    fun `demuxes access units from portions of any size`() {
        val units = units(40, 3000, 20, 1)
        val clip = TestClip.m2ts(0x1015, 0x20, withDelimiters(units))
        for (portion in listOf(1, 191, 192, 5000, clip.size)) {
            val demuxer = DependentViewDemuxer()
            val out = ArrayList<DependentUnit>()
            for (at in clip.indices step portion) {
                demuxer.push(clip, at, minOf(portion, clip.size - at))
                while (true) out += demuxer.poll() ?: break
            }
            assertEquals(39, out.size)
            demuxer.finish()
            while (true) out += demuxer.poll() ?: break
            assertUnits(units, out)
            assertEquals(setOf(0x20), demuxer.streamTypes)
        }
    }

    @Test
    fun `random damage in a clip never throws`() {
        val clip = TestClip.m2ts(0x1012, 0x20, units(20, 3000, 20, 1))
        val random = Random(3)
        repeat(2000) {
            val bad = clip.copyOf().also { b -> repeat(200) { b[random.nextInt(b.size)] = random.nextInt().toByte() } }
            DependentViewDemuxer().apply { push(bad, 0, bad.size); finish(); while (poll() != null) Unit }
        }
    }

    // --- Reading next to the base view ---

    private class Disc(val test: TestUdfImage, val base: UdfFile, val dependent: UdfFile, val units: List<TestClip.Unit>, val positions: List<Long>)

    private fun disc(interleaved: Boolean, count: Int = 1200): Disc {
        val units = units(count, 6000, 20, 7)
        val dependent = TestClip.m2ts(0x1012, 0x20, withDelimiters(units))
        val base = ByteArray(dependent.size * 3 / 2)
        val test = TestUdfImage()
        fun data(b: ByteArray) = TestUdfImage.Data(b.size.toLong()) { at, into -> b.copyInto(into, 0, at.toInt(), minOf(b.size, at.toInt() + into.size)) }
        if (interleaved) test.interleaved("a.m2ts", data(base), 768, "b.m2ts", data(dependent), 512, null)
        else test.file("a.m2ts", data(base)).file("b.m2ts", data(dependent))
        val image = UdfImage.open(test.build().reader())
        val starts = (dependent.indices step 192).filter { dependent[it + 5].toInt() == 0x50 && dependent[it + 6].toInt() == 0x12 }.map { it.toLong() }
        return Disc(test, image.file("a.m2ts")!!, image.file("b.m2ts")!!, units, starts)
    }

    /** Reads the base view in portions from [basePosition] and the second view as far as it goes each time. */
    private fun play(disc: Disc, basePosition: Long, limit: Int, prepare: (DependentViewReader) -> Unit): Pair<List<DependentUnit>, List<Pair<Long, Long>>> {
        val opener = disc.test.opener()
        val skipped = SkippedData()
        val reader = DependentViewReader(disc.dependent, null, opener, skipped)
        prepare(reader)
        val base = UdfFileStream(disc.base, null, opener, basePosition, Long.MAX_VALUE, skipped = skipped)
        val out = ArrayList<DependentUnit>()
        val buffer = ByteArray(65536)
        var ended = false
        while (out.size < limit && !ended) {
            if (base.remaining > 0) base.read(buffer, 0, buffer.size)
            while (out.size < limit) {
                val step = reader.step(mayWait = base.remaining > 0)
                while (true) out += reader.poll() ?: break
                if (step == Step.WAIT) break
                if (step == Step.END) { ended = true; break }
                if (base.remaining > 0 && opener.requests.size > 1 && step == Step.DATA) break
            }
        }
        base.close()
        reader.release()
        return out to opener.requests
    }

    @Test
    fun `interleaved views cost one short request more, and every byte is right`() {
        val disc = disc(interleaved = true)
        assertTrue(disc.dependent.extents.size > 5)
        val (units, requests) = play(disc, 0, Int.MAX_VALUE) { it.start(0) }
        assertUnits(disc.units, units)
        assertEquals(2, requests.size, requests.toString())
        assertEquals(512 * 2048L, requests.minOf { it.second })
    }

    @Test
    fun `views apart from each other take a request each`() {
        val (units, requests) = disc(interleaved = false).let { disc -> play(disc, 0, Int.MAX_VALUE) { it.start(0) }.also { assertUnits(disc.units, it.first) } }
        assertEquals(1200, units.size)
        assertEquals(2, requests.size, requests.toString())
    }

    @Test
    fun `starts at an access unit with and without clip information`() {
        for (interleaved in listOf(true, false)) {
            val disc = disc(interleaved)
            val wanted = 600
            val pts = disc.units[wanted].pts
            val at = disc.positions[wanted]
            val base = at * 3 / 2 / 192 * 192
            val clipTicks = 1200 * frame
            val exact = play(disc, base, 60) { it.startAt(pts, at, 0.5, clipTicks) }
            assertUnits(disc.units.subList(wanted, wanted + 60), exact.first.take(60))
            assertTrue(exact.second.size <= 2, exact.second.toString())
            // No clip information, wrong clip information, and a clip that is a tenth as long as was said.
            for ((hint, ticks) in listOf(null to clipTicks, disc.positions[30] to clipTicks, null to clipTicks * 10, null to 0L)) {
                val (units, requests) = play(disc, base, 80) { it.startAt(pts, hint, 0.45, ticks) }
                val first = disc.units.indexOfFirst { it.pts == units[0].pts }
                assertTrue(first in wanted - 60..wanted, "$interleaved $hint $ticks: $first")
                assertUnits(disc.units.subList(first, first + 80), units.take(80))
                assertTrue(requests.size <= 10, requests.toString())
            }
        }
    }

    @Test
    fun `skipped data is bounded, handed out once and dropped behind the reader`() {
        val data = SkippedData(maxBytes = 300)
        for (i in 0 until 4) data.put(1000L + i * 100, ByteArray(100) { i.toByte() })
        val out = ByteArray(250)
        assertEquals(0, data.take(1000, out, 0, 250)) // The oldest went.
        assertEquals(60, data.take(1240, out, 0, 250))
        assertEquals(2, out[0])
        assertEquals(0, data.take(1150, out, 0, 250))
        assertEquals(100, data.take(1300, out, 0, 250))
        assertEquals(0, data.take(1400, out, 0, 250))
        assertTrue(!data.wanted)
        data.claim("new"); data.giveUp("old")
        assertTrue(data.wanted)
        val stream = Any()
        data.reading(stream, 10, 20)
        assertTrue(data.willReach(10) && data.willReach(19) && !data.willReach(20) && !data.willReach(9))
        data.stopped(Any()); assertTrue(data.willReach(10))
        data.stopped(stream); assertTrue(!data.willReach(10))
    }

    // --- Playlists ---

    @Test
    fun `finds the second views of a playlist and which eye the base view is`() {
        val items = listOf("00001" to 100L, "00003" to 200L, "00005" to 300L)
        val stereo = StereoPlaylist.parse(TestClip.mpls(items, mapOf(0 to "00002", 2 to "00006"), baseIsRight = true))
        assertEquals(mapOf(0 to "00002", 2 to "00006"), stereo.dependentClips)
        assertTrue(stereo.baseIsRight)
        val flat = StereoPlaylist.parse(TestClip.mpls(items))
        assertTrue(flat.dependentClips.isEmpty() && !flat.baseIsRight)
        assertTrue(StereoPlaylist.parse(ByteArray(3)).dependentClips.isEmpty())
        assertNull(StereoPlaylist.parse(ByteArray(300) { -1 }).dependentClips[0])
    }

    @Test
    fun `damaged playlists never throw`() {
        val good = TestClip.mpls(List(5) { "0000$it" to 100L }, (0 until 5).associateWith { "0001$it" })
        val random = Random(5)
        repeat(20_000) {
            val bad = good.copyOf(if (it % 4 == 0) random.nextInt(good.size) else good.size)
            if (bad.isNotEmpty()) repeat(1 + random.nextInt(4)) { bad[random.nextInt(bad.size)] = if (random.nextBoolean()) -1 else random.nextInt().toByte() }
            StereoPlaylist.parse(bad)
        }
    }
}

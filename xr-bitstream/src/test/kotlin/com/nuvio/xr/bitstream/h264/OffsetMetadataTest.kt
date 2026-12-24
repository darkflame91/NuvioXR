package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.NalFraming
import com.nuvio.xr.bitstream.disc.DependentViewDemuxer
import com.nuvio.xr.bitstream.h264.OffsetTimeline.PgOffset
import com.nuvio.xr.bitstream.h264.TestOffsets.NONE
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

class OffsetMetadataTest {
    private val frameUs = 1_001_000 / 24.0

    @Test
    fun `values, sign and undefined`() {
        val m = assertNotNull(OffsetMetadata.parse(TestOffsets.nal(listOf(listOf(4, 0, 0x85), listOf(NONE, 127, 0xFF)), pts = 0x1_8765_4321)))
        assertEquals(listOf(0x1_8765_4321, 1L, 2L, 3L), listOf(m.pts, m.frameRateCode.toLong(), m.sequences.toLong(), m.frames.toLong()))
        assertEquals(listOf(4, 0, -5), List(3) { m.offset(0, it) })
        assertEquals(listOf(null, 127, -127), List(3) { m.offset(1, it) })
        assertNull(m.offset(2, 0))
        assertNull(m.offset(0, 3))
        assertEquals(frameUs, m.frameUs)
    }

    @Test
    fun `runs of zero carry emulation prevention bytes`() {
        val nal = TestOffsets.nal(listOf(List(20) { 0 }, List(20) { if (it == 19) 3 else 0 }))
        assertTrue(com.nuvio.xr.bitstream.Rbsp.countEmulationPreventionBytes(nal) > 5)
        val m = assertNotNull(OffsetMetadata.parse(nal))
        assertEquals(List(20) { 0 }, List(20) { m.offset(0, it) })
        assertEquals(3, m.offset(1, 19))
    }

    @Test
    fun `nesting forms`() {
        val values = listOf(listOf(7))
        // An operation point with view 1 (as a disc has it), one listed view, not nested, and behind another message.
        for (nesting in listOf(byteArrayOf(0xC0.toByte(), 0x10), byteArrayOf(0x20, 0x08), null)) {
            assertEquals(7, OffsetMetadata.parse(TestOffsets.nal(values, nesting = nesting))?.offset(0, 0), nesting?.toList().toString())
        }
        assertEquals(7, OffsetMetadata.parse(TestOffsets.nal(values, before = TestOffsets.message(1, ByteArray(300) { 9 })))?.offset(0, 0))
        // 32 sequences of 24 pictures: sizes of several bytes.
        assertEquals(31, OffsetMetadata.parse(TestOffsets.nal(List(32) { s -> List(24) { s } }))?.offset(31, 23))
    }

    @Test
    fun `damaged or other data is nothing`() {
        val nal = TestOffsets.nal(listOf(List(12) { 5 }, List(12) { 6 }))
        for (length in 0 until nal.size - 1) assertNull(OffsetMetadata.parse(nal.copyOf(length)), "cut to $length")
        for (at in nal.indices) for (bit in 0..7) OffsetMetadata.parse(nal.copyOf().also { it[at] = (it[at].toInt() xor (1 shl bit)).toByte() })
        assertNull(OffsetMetadata.parse(TestOffsets.nal(listOf(listOf(5)), name = "MDPM")))
        assertNull(OffsetMetadata.parse(byteArrayOf(5) + nal.drop(1)))
        assertEquals(0, OffsetMetadata.parse(TestOffsets.nal(emptyList()))?.sequences)
    }

    private fun timeline(table: Map<Int, PgOffset>? = null) = OffsetTimeline(table)
    private fun time(frame: Int, base: Long = 1_000_000) = base + Math.round(frame * frameUs)

    /** A group in decoding order I B B P B B …: [lead] pictures are shown before the first decoded one. */
    private fun OffsetTimeline.group(first: Int, values: List<List<Int>>, lead: Int = 2, base: Long = 1_000_000) {
        val frames = values.first().size
        val order = listOf(lead) + (0 until lead) + (lead + 1 until frames)
        order.forEachIndexed { i, f ->
            onAccessUnit(listOf(byteArrayOf(1, 2), byteArrayOf(20, 3)) + if (i == 0) listOf(TestOffsets.nal(values)) else emptyList(), time(first + f, base))
        }
    }

    @Test
    fun `values belong to pictures in display order`() {
        val t = timeline()
        t.group(0, listOf(List(12) { it }))
        t.group(12, listOf(List(10) { 20 + it }), lead = 0)
        for (f in 0 until 22) for (jitter in listOf(-900L, 0L, 900L, 20_854L)) {
            assertEquals(if (f < 12) f else 8 + f, t.offsetAt(0, time(f) + jitter), "picture $f + $jitter us")
        }
        assertNull(t.offsetAt(0, time(-1)))
        assertNull(t.offsetAt(0, time(22)))
        assertNull(t.offsetAt(1, time(3)))
    }

    @Test
    fun `seeks read groups again, earlier or with a gap`() {
        val t = timeline()
        t.group(100, listOf(List(12) { 1 }))
        t.group(0, listOf(List(12) { 2 }))
        t.group(100, listOf(List(12) { 3 }))
        assertEquals(listOf(2, null, 3, 3), listOf(0, 50, 100, 111).map { t.offsetAt(0, time(it)) })
        assertEquals(3, t.groupCount)
    }

    @Test
    fun `keeps a bounded number of groups near the newest`() {
        val t = OffsetTimeline(maxGroups = 5)
        repeat(20) { t.group(it * 12, listOf(List(12) { _ -> it })) }
        assertNull(t.offsetAt(0, time(0)))
        assertEquals(listOf(15, 19), listOf(15, 19).map { t.offsetAt(0, time(it * 12 + 5)) })
    }

    @Test
    fun `sequence from the playlist`() {
        val t = timeline(mapOf(0x1200 to PgOffset(1), 0x1201 to PgOffset(0xFF)))
        t.group(0, listOf(List(12) { 3 }, List(12) { 9 }, List(12) { NONE }))
        assertEquals(listOf(1, null, null, null), listOf(0x1200, 0x1201, 0x1202, null).map(t::sequenceFor))
        assertEquals(listOf(true, true, false, false), listOf(0, 1, 2, 0xFF).map(t::hasValues))
        assertEquals(3, t.sequences)
    }

    @Test
    fun `without a playlist only an unambiguous sequence counts`() {
        val none = List(12) { NONE }
        val t = timeline()
        assertNull(t.sequenceFor(null))
        t.group(0, listOf(none, none))
        assertNull(t.sequenceFor(null))
        assertFalse(t.hasValues(0))
        t.group(12, listOf(none, List(12) { 4 }))
        assertEquals(1, t.sequenceFor(null))
        t.group(24, listOf(List(12) { 5 }, List(12) { 5 }))
        assertEquals(1, t.sequenceFor(null))
        t.group(36, listOf(List(12) { 5 }, List(12) { 6 }))
        assertNull(t.sequenceFor(null))
        t.group(48, listOf(none, List(12) { 6 }))
        assertNull(t.sequenceFor(null), "stays undecided")
    }

    /** Real discs: the metadata's own time is that of the first picture shown, and it covers exactly the group. */
    @Test
    fun `real 3D clips`() {
        val media = File(System.getenv("XR_TEST_MEDIA") ?: "${System.getProperty("user.home")}/NuvioXR-test-media/media", "ext/ffmpeg_3D_small-00000.ssif")
        assumeTrue(media.exists())
        val demuxer = DependentViewDemuxer()
        val bytes = media.readBytes()
        val t = timeline()
        var checked = 0
        var expected: OffsetMetadata? = null
        var times = ArrayList<Long>()
        fun check() = expected?.let { m ->
            assertEquals(m.pts, times.min())
            assertEquals(m.frames, times.size)
            for (pts in times) assertEquals(4, t.offsetAt(0, pts * 100 / 9), "at $pts")
            checked++
        }
        demuxer.push(bytes, 0, bytes.size)
        demuxer.finish()
        while (true) {
            val unit = demuxer.poll() ?: break
            val nals = NalFraming.splitAnnexB(unit.data)
            nals.firstNotNullOfOrNull(OffsetMetadata::parse)?.let { m ->
                check()
                expected = m
                times = ArrayList()
            }
            times += unit.pts
            t.onAccessUnit(nals, unit.pts * 100 / 9)
        }
        assertTrue(checked >= 2, "groups checked: $checked")
        assertEquals(2, t.sequences)
        assertEquals(0, t.sequenceFor(null))
    }
}

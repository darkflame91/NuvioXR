package com.nuvio.xr.bitstream.hevc

import com.nuvio.xr.bitstream.ParseResult
import com.nuvio.xr.bitstream.Rbsp
import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The fast escape / unescape and the slice path that never unescapes the slice data give the same bytes as the plain
 * one.
 */
class HevcSliceCopyTest {
    /** The byte-by-byte definitions (H.265 §7.3.1.1, §7.4.2). */
    private fun plainUnescape(nal: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        var zeros = 0
        for (b in nal) {
            if (zeros >= 2 && b.toInt() == 3) { zeros = 0; continue }
            out += b
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private fun plainEscape(rbsp: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        var zeros = 0
        for (b in rbsp) {
            if (zeros >= 2 && (b.toInt() and 0xFF) <= 3) { out += 3.toByte(); zeros = 0 }
            out += b
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        if (zeros >= 2) out += 3.toByte()
        return out.toByteArray()
    }

    /** Random bytes with many zeros and small values, so emulation prevention happens all the time. */
    private fun hostile(rnd: Random, size: Int): ByteArray = ByteArray(size) {
        when (rnd.nextInt(6)) { 0, 1, 2 -> 0; 3 -> rnd.nextInt(5).toByte(); else -> rnd.nextInt(256).toByte() }
    }

    @Test fun escapeAndUnescapeMatchTheDefinition() {
        val rnd = Random(17)
        repeat(20_000) {
            val data = hostile(rnd, rnd.nextInt(40))
            assertContentEquals(plainEscape(data), Rbsp.escape(data))
            assertContentEquals(plainUnescape(data), Rbsp.unescape(data))
            assertContentEquals(data, Rbsp.unescape(Rbsp.escape(data)))
            val from = rnd.nextInt(data.size + 1)
            val to = from + rnd.nextInt(data.size - from + 1)
            assertContentEquals(plainEscape(data.copyOfRange(from, to)), Rbsp.escape(data, from, to))
            assertContentEquals(plainUnescape(data.copyOfRange(from, to)), Rbsp.unescape(data, from, to))
        }
        assertContentEquals(plainEscape(ByteArray(5000)), Rbsp.escape(ByteArray(5000))) // output grows past the first guess
    }

    @Test fun slicesKeepTheirDataByteForByte() {
        val rnd = Random(5)
        var checked = 0
        for (item in MvHevcMedia.items) {
            val stream = MvHevcMedia.fixtureStream(item)
            val sets = HevcParameterSets()
            for (nal in stream.allNals) {
                val unit = HevcNalUnit.parse(nal)
                if (unit.header.type in 32..34) { sets.accept(unit).getOrThrow(); continue }
                if (!HevcNalType.isSlice(unit.header.type)) continue
                val head = HevcSliceSegment.parse(unit, sets).getOrThrow()
                // The fixture's slices are cut after the header: put data of our own there, zeros at the boundary included.
                val rbsp = unit.rbsp.copyOf(head.dataOffset) + hostile(rnd, 1 + rnd.nextInt(3000)) + 0x80.toByte()
                val bytes = HevcNalUnit.toBytes(unit.header, rbsp)
                val plain = HevcSliceSegment.parse(HevcNalUnit.parse(bytes), sets).getOrThrow()
                val fast = HevcSliceSegment.parse(bytes, unit.header, sets).getOrThrow()
                assertEquals(plain.header, fast.header)
                assertEquals(plain.dataOffset, fast.dataOffset)
                val changed = if (plain.header.dependentSliceSegment) plain.header else plain.header.copy(sliceQpDelta = plain.header.sliceQpDelta + 1)
                val newNal = unit.header.copy(temporalIdPlus1 = 1)
                val ctx = { id: Int -> sets.sliceContext(id, unit.header.layerId) }
                assertContentEquals(plain.toNal(ctx), fast.toNal(ctx))
                assertContentEquals(bytes, fast.toNal(ctx))
                assertContentEquals(plain.toNal(ctx, changed, newNal), fast.toNal(ctx, changed, newNal))
                assertContentEquals(plain.rbsp, fast.rbsp)
                checked++
            }
        }
        assertTrue(checked > 100, "$checked slices")
    }

    @Test fun aCutSliceHeaderIsStillMalformed() {
        val stream = MvHevcMedia.fixtureStream(MvHevcMedia.items[0])
        val sets = HevcParameterSets()
        stream.configNals.forEach { sets.accept(HevcNalUnit.parse(it)) }
        val nal = stream.accessUnits.flatten().last { HevcNalType.isSlice(HevcNalHeader.parse(it).type) }
        val cut = nal.copyOf(4)
        assertTrue(HevcSliceSegment.parse(cut, HevcNalHeader.parse(cut), sets) is ParseResult.Malformed)
    }
}

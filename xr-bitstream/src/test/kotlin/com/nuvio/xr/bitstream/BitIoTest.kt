package com.nuvio.xr.bitstream

import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BitIoTest {
    private fun bits(s: String): ByteArray {
        val w = BitWriter()
        s.filter { it == '0' || it == '1' }.forEach { w.writeBit(it - '0') }
        return w.toByteArray()
    }

    private fun written(block: BitWriter.() -> Unit): String {
        val w = BitWriter().apply(block)
        val r = BitReader(w.toByteArray(), bitLength = w.bitLength)
        return (0 until w.bitLength).joinToString("") { r.readBit().toString() }
    }

    @Test fun fixedLengthReadsAcrossBytes() {
        val r = BitReader(byteArrayOf(0b1010_1100.toByte(), 0b0101_0011, 0xFF.toByte(), 0, 0x12, 0x34, 0x56, 0x78, 0x9A.toByte()))
        assertEquals(0b101, r.readBits(3))
        assertEquals(0b0_1100_0101, r.readBits(9))
        assertEquals(0b0011, r.readBits(4))
        assertTrue(r.byteAligned)
        assertEquals(0xFF00_1234L, r.readBitsLong(32))
        assertEquals(0x56789AL, r.readBitsLong(24))
        assertEquals(0, r.bitsLeft)
        assertFailsWith<BitstreamException> { r.readBit() }
    }

    @Test fun expGolombCodes() {
        // Table 9-2 / 9-3 of H.265: codeNum -> bit string, and se(v) mapping.
        val ue = listOf(0 to "1", 1 to "010", 2 to "011", 3 to "00100", 6 to "00111", 7 to "0001000", 254 to "000000011111111")
        for ((v, code) in ue) {
            assertEquals(code, written { writeUe(v) }, "ue($v)")
            assertEquals(v, BitReader(bits(code), bitLength = code.length).readUe())
        }
        val se = listOf(0 to "1", 1 to "010", -1 to "011", 2 to "00100", -2 to "00101", 3 to "00110")
        for ((v, code) in se) {
            assertEquals(code, written { writeSe(v) }, "se($v)")
            assertEquals(v, BitReader(bits(code), bitLength = code.length).readSe())
        }
        assertEquals(0xFFFFFFFEL, BitReader(BitWriter().apply { writeUe(0xFFFFFFFEL) }.toByteArray()).readUeLong())
        assertFailsWith<BitstreamException> { BitReader(ByteArray(5)).readUeLong() } // 32+ leading zeros
    }

    @Test fun randomRoundTrip() {
        val rnd = Random(42)
        val ops = List(2000) { rnd.nextInt(4) to rnd.nextLong() }
        val w = BitWriter()
        val expected = ops.map { (op, x) ->
            when (op) {
                0 -> { val n = 1 + (x ushr 58).toInt() % 32; val v = x and ((1L shl n) - 1); w.writeBits(v, n); v }
                1 -> { val v = x and 0xFFFFFL; w.writeUe(v); v }
                2 -> { val v = (x % 100000).toInt(); w.writeSe(v); v.toLong() }
                else -> { val v = x and 1; w.writeBit(v.toInt()); v }
            }
        }
        val r = BitReader(w.toByteArray(), bitLength = w.bitLength)
        ops.forEachIndexed { i, (op, x) ->
            val got = when (op) {
                0 -> r.readBitsLong(1 + (x ushr 58).toInt() % 32)
                1 -> r.readUeLong()
                2 -> r.readSe().toLong()
                else -> r.readBit().toLong()
            }
            assertEquals(expected[i], got, "op $i")
        }
        assertEquals(0, r.bitsLeft)
    }

    @Test fun writerRejectsValuesThatDoNotFit() {
        assertFailsWith<IllegalArgumentException> { BitWriter().writeBits(8, 3) }
        assertFailsWith<IllegalArgumentException> { BitWriter().writeBits(-1, 4) }
        assertFailsWith<IllegalArgumentException> { BitWriter().writeUe(-1) }
    }

    @Test fun trailingBitsAndMoreRbspData() {
        // payload 101, then rbsp_trailing_bits 1 0000
        val rbsp = bits("1011 0000")
        val r = BitReader(rbsp)
        r.readBits(3)
        assertFalse(r.moreRbspData())
        r.readRbspTrailingBits()
        val r2 = BitReader(bits("1011 0000"))
        r2.readBits(2)
        assertTrue(r2.moreRbspData())
        assertFailsWith<BitstreamException> { BitReader(bits("1010 0001")).apply { readBits(3) }.readRbspTrailingBits() } // stop bit then a 1
        assertFailsWith<BitstreamException> { BitReader(bits("1011 0000 0000 0001")).apply { readBits(3) }.readRbspTrailingBits() } // extra non-zero byte
        // HF5: trailing zero bytes (Annex B trailing_zero_8bits left in an hvcC NAL unit) are accepted and consumed.
        BitReader(bits("1011 0000 0000 0000 0000 0000")).apply { readBits(3); readRbspTrailingBits(); assertEquals(24, position) }
        assertEquals("11000000", written { writeBits(1, 1); writeRbspTrailingBits() })
        assertTrue(BitWriter().apply { writeBits(5, 3); writeRbspTrailingBits() }.byteAligned)
    }

    @Test fun bitStringsCopyUnalignedBits() {
        val src = BitReader(bits("1 0110 1011 1100 1"))
        src.readBit()
        val s = src.readBitString(13)
        assertEquals("BitString(0110101111001)", s.toString())
        val w = BitWriter()
        w.writeBits(1, 3)
        w.writeBitString(s)
        assertEquals("001" + "0110101111001", written { writeBits(1, 3); writeBitString(s) })
        assertEquals(s, BitString(bits("0110 1011 1100 1111"), 13)) // unused bits ignored
        assertContentEquals(byteArrayOf(0x12, 0x34), BitWriter().apply { writeBytes(byteArrayOf(0x12, 0x34)) }.toByteArray())
    }

    @Test fun ceilLog2Values() {
        assertEquals(listOf(0, 0, 1, 2, 2, 3, 3, 3, 3, 4), (0..9).map { ceilLog2(it) })
    }
}

class NalTest {
    private fun b(vararg x: Int) = ByteArray(x.size) { x[it].toByte() }

    @Test fun emulationPrevention() {
        val cases = listOf(
            b(0, 0, 0) to b(0, 0, 3, 0),
            b(0, 0, 1) to b(0, 0, 3, 1),
            b(0, 0, 2, 0, 0, 3) to b(0, 0, 3, 2, 0, 0, 3, 3),
            b(0, 0, 4) to b(0, 0, 4),
            b(1, 0, 0) to b(1, 0, 0, 3), // cabac_zero_words at the end
            b(0, 0, 0, 0) to b(0, 0, 3, 0, 0, 3),
        )
        for ((rbsp, nal) in cases) {
            assertContentEquals(nal, Rbsp.escape(rbsp), "escape ${rbsp.toList()}")
            assertContentEquals(rbsp, Rbsp.unescape(nal), "unescape ${nal.toList()}")
        }
        val rnd = Random(7)
        repeat(500) {
            val rbsp = ByteArray(rnd.nextInt(1, 64)) { (if (rnd.nextInt(3) == 0) rnd.nextInt(4) else 0).toByte() }
            val nal = Rbsp.escape(rbsp)
            assertContentEquals(rbsp, Rbsp.unescape(nal))
            for (i in 0 until nal.size - 2) {
                assertFalse(nal[i].toInt() == 0 && nal[i + 1].toInt() == 0 && nal[i + 2] in 0..2, "start code emulation in escaped data")
            }
        }
    }

    @Test fun annexBSplitting() {
        val stream = b(0, 0, 0, 1, 0x40, 1, 0xAA, 0, 0, 1, 0x42, 1, 0, 0, 3, 1, 0, 0, 0, 0, 0, 1, 0x44, 1, 0x80)
        val nals = NalFraming.splitAnnexB(stream)
        assertEquals(3, nals.size)
        assertContentEquals(b(0x40, 1, 0xAA), nals[0])
        assertContentEquals(b(0x42, 1, 0, 0, 3, 1), nals[1]) // trailing_zero_8bits dropped
        assertContentEquals(b(0x44, 1, 0x80), nals[2])
        assertEquals(nals.map { it.toList() }, NalFraming.splitAnnexB(NalFraming.joinAnnexB(nals)).map { it.toList() })
        assertEquals(0, NalFraming.splitAnnexB(b(1, 2, 3)).size)
    }

    @Test fun lengthPrefixedSplitting() {
        val nals = listOf(b(0x40, 1, 2), b(0x42, 1), ByteArray(300) { 7 })
        for (size in listOf(2, 4)) {
            val sample = NalFraming.joinLengthPrefixed(nals, size)
            assertEquals(nals.map { it.toList() }, NalFraming.splitLengthPrefixed(sample, size).map { it.toList() })
        }
        assertEquals(listOf(listOf<Byte>(9)), NalFraming.splitLengthPrefixed(b(1, 9), 1).map { it.toList() })
        assertFailsWith<BitstreamException> { NalFraming.splitLengthPrefixed(b(0, 0, 0, 5, 1, 2), 4) }
        assertFailsWith<BitstreamException> { NalFraming.splitLengthPrefixed(b(0, 0, 0), 4) }
    }
}

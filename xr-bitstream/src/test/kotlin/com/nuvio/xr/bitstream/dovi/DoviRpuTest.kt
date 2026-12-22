package com.nuvio.xr.bitstream.dovi

import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DoviRpuTest {
    @Test fun iptRpuKeepsCurvesAndMatrices() {
        val nal = TestRpu.nal(
            0, true, TestRpu.IPT_YCC, TestRpu.IPT_LMS, 2, maxPq = 2081,
            pivots = listOf(listOf(0, 300, 1023), listOf(0, 1023), listOf(0, 1023)),
            poly = listOf(listOf(listOf(-0.25, 1.5, 0.125), listOf(0.1, 0.9, 0.0)), listOf(listOf(0.0, 1.0, 0.0)), listOf(listOf(0.5, -0.75, 0.25))),
        )
        val r = DoviRpu.Parser().parse(nal)
        assertTrue(r.isIpt)
        assertTrue(r.crcOk)
        assertTrue(r.fullRange)
        assertEquals(10, r.blBits)
        assertContentEquals(intArrayOf(0, 300, 1023), r.pivots[0])
        assertEquals(-0.25, r.poly[0][0][0], 1e-6)
        assertEquals(1.5, r.poly[0][0][1], 1e-6)
        assertEquals(-0.75, r.poly[2][0][1], 1e-6)
        assertContentEquals(TestRpu.IPT_YCC, r.dm!!.rawYcc)
        assertContentEquals(TestRpu.IPT_LMS, r.dm!!.rawLms)
        assertEquals(0.5, r.dm!!.yccOffset[1], 1e-9)
        assertEquals(2081, r.dm!!.sourceMaxPq)
    }

    @Test fun profile8RpuIsNotIpt() {
        assertFalse(DoviRpu.Parser().parse(TestRpu.nal(1, false, TestRpu.YCC_2020, TestRpu.LMS_2020, 0)).isIpt)
    }

    @Test fun damagedRpuIsRefusedOrFailsItsCrc() {
        val nal = TestRpu.nal(0, true, TestRpu.IPT_YCC, TestRpu.IPT_LMS, 2)
        assertFailsWith<DoviRpu.Bad> { DoviRpu.Parser().parse(nal.copyOf(20)) }
        val flipped = nal.copyOf().also { it[nal.size - 12] = (it[nal.size - 12].toInt() xor 0x10).toByte() }
        assertFalse(DoviRpu.Parser().parse(flipped).crcOk)
    }
}

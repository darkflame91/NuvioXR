package com.nuvio.tv.xr.disc

import com.nuvio.tv.xr.disc.ViewPairing.Result
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class ViewPairingTest {
    private val pairing = ViewPairing(maxHeld = 10)
    private fun base(vararg times: Long) = times.forEach { pairing.addBase(BaseUnit(it, 0, byteArrayOf((it / 1000).toByte()))) }
    private fun dependent(vararg times: Long) = times.forEach { pairing.addDependent(it, byteArrayOf((it / 1000).toByte())) }

    /** What comes out: "1000" for a pair, "1000?" for a base unit alone. */
    private fun drain() = generateSequence { pairing.next() }.map {
        when (it) {
            is Result.Pair -> "${it.base.timeUs}".also { _ -> assertEquals(it.base.data[0], it.dependent[0]) }
            is Result.Single -> "${it.base.timeUs}?"
        }
    }.toList()

    @Test
    fun `pairs by time in decoding order, whichever view is ahead`() {
        base(1000, 4000, 2000)
        assertNull(pairing.next())
        dependent(1000)
        assertEquals(listOf("1000"), drain())
        dependent(4011, 2000, 3000)
        assertEquals(listOf("4000", "2000"), drain())
        base(3000)
        assertEquals(listOf("3000"), drain())
        assertNull(pairing.waiting)
    }

    @Test
    fun `drops units of the second view from before the start`() {
        dependent(1000, 4000, 2000, 7000)
        base(7000)
        assertEquals(listOf("7000"), drain())
    }

    @Test
    fun `a base unit without its second view comes out alone once that is certain`() {
        base(1000, 4000)
        dependent(4000)
        assertEquals(listOf("1000?", "4000"), drain())
        base(5000)
        assertNull(pairing.next())
        dependent(*LongArray(10) { 90_000L + it * 1000 })
        assertEquals(listOf("5000?"), drain())
        base(200_000)
        pairing.dependentEnded = true
        assertEquals(listOf("200000?"), drain())
        pairing.clear()
        base(1000)
        assertNull(pairing.next())
    }

    @Test
    fun `holds a bounded number of bytes`() {
        val large = ByteArray(8 shl 20)
        val pairing = ViewPairing()
        repeat(80) { pairing.addDependent(it * 1000L, large) }
        pairing.addBase(BaseUnit(0, 0, large)) // Its second view had to go.
        pairing.addBase(BaseUnit(79_000, 0, large))
        assertTrue(pairing.next() is Result.Single)
        assertTrue(pairing.next() is Result.Pair)
        assertNull(pairing.next())
    }

    @Test
    fun `holds a bounded number of units`() {
        base(*LongArray(10) { it * 1000L })
        assertNull(pairing.next())
        assertEquals(true, pairing.isFarAhead)
        base(*LongArray(40) { (10 + it) * 1000L })
        assertEquals(11, drain().size)
        pairing.clear()
        dependent(*LongArray(1000) { it * 1000L })
        base(995_000)
        assertEquals(listOf("995000"), drain())
    }
}

package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.input.ActiveHand.Hand
import com.nuvio.xr.runtime.input.ActiveHand.Sample
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ActiveHandTest {
    private val idle = Sample(tracked = true, pressStarted = false)
    private val press = Sample(tracked = true, pressStarted = true)
    private val gone = Sample(tracked = false, pressStarted = false)
    private val ms = 1_000_000L

    @Test
    fun `right is preferred at start, left if only left is tracked`() {
        assertEquals(Hand.RIGHT, ActiveHand().update(idle, idle, false, 0))
        assertEquals(Hand.LEFT, ActiveHand().update(idle, gone, false, 0))
        assertNull(ActiveHand().update(gone, gone, false, 0))
    }

    @Test
    fun `a press on the other hand switches, unless a press is in progress`() {
        val a = ActiveHand()
        a.update(idle, idle, false, 0)
        assertEquals(Hand.RIGHT, a.update(press, idle, locked = true, 10 * ms), "locked during a pointer press")
        assertEquals(Hand.LEFT, a.update(press, idle, locked = false, 20 * ms))
        assertEquals(Hand.LEFT, a.update(idle, idle, false, 30 * ms), "stays without new presses")
        assertEquals(Hand.RIGHT, a.update(idle, press, false, 40 * ms))
    }

    @Test
    fun `losing tracking switches to the tracked hand after the timeout`() {
        val a = ActiveHand()
        a.update(idle, idle, false, 0)
        assertEquals(Hand.RIGHT, a.update(idle, gone, false, 100 * ms))
        assertEquals(Hand.RIGHT, a.update(idle, gone, false, 599 * ms))
        assertEquals(Hand.LEFT, a.update(idle, gone, false, 600 * ms))
    }

    @Test
    fun `tracking that comes back in time keeps the hand`() {
        val a = ActiveHand()
        a.update(idle, idle, false, 0)
        a.update(idle, gone, false, 100 * ms)
        a.update(idle, idle, false, 400 * ms)
        assertEquals(Hand.RIGHT, a.update(idle, gone, false, 800 * ms))
        assertEquals(Hand.RIGHT, a.update(idle, gone, false, 1_200 * ms))
        assertEquals(Hand.LEFT, a.update(idle, gone, false, 1_300 * ms))
    }

    @Test
    fun `no switch to an untracked hand`() {
        val a = ActiveHand()
        a.update(idle, idle, false, 0)
        assertEquals(Hand.RIGHT, a.update(gone, gone, false, 2_000 * ms))
    }

    @Test
    fun `lost tracking while a press is held switches only after the release`() {
        val a = ActiveHand()
        a.update(idle, idle, false, 0)
        a.update(idle, gone, true, 100 * ms)
        assertEquals(Hand.RIGHT, a.update(idle, gone, true, 700 * ms), "no switch while locked, even past the timeout")
        assertEquals(Hand.LEFT, a.update(idle, gone, false, 800 * ms), "switch once released and still untracked")
    }
}

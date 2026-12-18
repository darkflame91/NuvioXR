package com.nuvio.tv.xr.input

import android.view.KeyEvent
import com.nuvio.xr.runtime.input.ActiveHand.Hand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XrImmersiveButtonsTest {
    private val none = XrHandButtons.NONE

    private fun XrKeyOut.short() = Triple(action, keyCode, repeatCount)

    @Test
    fun `A off the panel is DPAD_CENTER with a long press after the timeout`() {
        val b = XrImmersiveButtons(longPressTimeoutMs = 400)
        val a = XrHandButtons(primary = true, rayOnPanel = false)
        assertEquals(listOf(Triple(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0)), b.update(none, a, 0).map { it.short() })
        assertEquals(emptyList(), b.update(none, a, 399))
        val long = b.update(none, a, 400).single()
        assertEquals(Triple(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 1), long.short())
        assertEquals(KeyEvent.FLAG_LONG_PRESS, long.flags)
        assertEquals(0L, long.downTimeMs)
        assertEquals(emptyList(), b.update(none, a, 900), "only one long-press repeat")
        val up = b.update(none, none, 950).single()
        assertEquals(Triple(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0), up.short())
        assertEquals(0, up.flags)
        assertFalse(b.pointerButton(Hand.RIGHT))
    }

    @Test
    fun `A on the panel belongs to the pointer and sends no key`() {
        val b = XrImmersiveButtons()
        val x = XrHandButtons(primary = true, rayOnPanel = true)
        assertTrue(b.primaryPressStarts(Hand.LEFT, x))
        assertEquals(emptyList(), b.update(x, none, 0))
        assertFalse(b.primaryPressStarts(Hand.LEFT, x), "already down")
        assertTrue(b.pointerButton(Hand.LEFT))
        assertFalse(b.pointerButton(Hand.RIGHT))
        assertTrue(b.pointerButton(Hand.LEFT), "stays the pointer's even if the ray leaves")
        b.update(x.copy(rayOnPanel = false), none, 10)
        assertTrue(b.pointerButton(Hand.LEFT))
        assertEquals(emptyList(), b.update(none, none, 900), "no key on release either")
        assertFalse(b.pointerButton(Hand.LEFT))
        assertFalse(b.pointerButton(null))
    }

    @Test
    fun `B and Y are BACK down and up, from either hand`() {
        val b = XrImmersiveButtons()
        val back = XrHandButtons(secondary = true)
        assertEquals(listOf(Triple(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)), b.update(back, none, 0).map { it.short() })
        assertEquals(emptyList(), b.update(back, none, 500))
        assertEquals(listOf(Triple(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0)), b.update(none, none, 600).map { it.short() })
        assertEquals(KeyEvent.ACTION_DOWN, b.update(none, back, 700).single().action)
    }

    @Test
    fun `stick holds a D-pad key with repeats and releases it`() {
        val b = XrImmersiveButtons()
        val up = XrHandButtons(stickY = 0.9f)
        assertEquals(Triple(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP, 0), b.update(none, up, 0).single().short())
        var t = 0L
        val repeats = ArrayList<XrKeyOut>()
        while (t < 600) { t += 11; repeats += b.update(none, up, t) }
        // frames every 11 ms; repeat after 400 ms, then every 120 ms: 407 and 527 (647 is after the loop)
        assertEquals(listOf(1, 2), repeats.map { it.repeatCount })
        assertTrue(repeats.all { it.downTimeMs == 0L && it.action == KeyEvent.ACTION_DOWN })
        val release = b.update(none, XrHandButtons(stickY = 0.05f), t + 11).single()
        assertEquals(Triple(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP, 0), release.short())
    }

    @Test
    fun `stick direction change releases the old key before pressing the new one`() {
        val b = XrImmersiveButtons()
        b.update(XrHandButtons(stickX = 0.9f), none, 0)
        val out = b.update(XrHandButtons(stickY = -0.9f), none, 11).map { it.short() }
        assertEquals(listOf(
            Triple(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT, 0),
            Triple(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, 0),
        ), out)
    }

    @Test
    fun `small stick deflection does nothing`() {
        val b = XrImmersiveButtons()
        for (t in 0L..500L step 11) assertEquals(emptyList(), b.update(XrHandButtons(stickX = 0.3f), none, t))
    }

    @Test
    fun `cancelAll ends held keys with FLAG_CANCELED and a held button does not press again`() {
        val b = XrImmersiveButtons()
        val held = XrHandButtons(primary = true, secondary = true, stickX = -0.9f)
        assertEquals(3, b.update(held, none, 0).size)
        val canceled = b.cancelAll(100)
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_LEFT),
            canceled.map { it.keyCode }.toSet())
        assertTrue(canceled.all { it.action == KeyEvent.ACTION_UP && it.flags == KeyEvent.FLAG_CANCELED })
        val after = b.update(held.copy(stickX = 0f), none, 200)
        assertEquals(emptyList(), after, "A and B still held: no new press, no stray UP")
        assertEquals(emptyList(), b.update(none, none, 300))
        assertEquals(KeyEvent.ACTION_DOWN, b.update(XrHandButtons(secondary = true), none, 400).single().action)
    }
}

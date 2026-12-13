package com.nuvio.tv.xr.pointer

import android.view.InputDevice
import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrControllerMappingTest {

    @Test
    fun `probe f stick source is a stick, mouse wheel is not`() {
        assertTrue(XrControllerMapping.isStickScroll(0x2))
        assertFalse(XrControllerMapping.isStickScroll(InputDevice.SOURCE_MOUSE))
    }

    @Test
    fun `stick and mouse wheel are pointer scrolls, rotary and joystick are not`() {
        assertTrue(XrControllerMapping.isPointerScroll(0x2)) // Quest stick, probe f
        assertTrue(XrControllerMapping.isPointerScroll(InputDevice.SOURCE_MOUSE))
        assertTrue(XrControllerMapping.isPointerScroll(InputDevice.SOURCE_TOUCHPAD or InputDevice.SOURCE_MOUSE))
        assertFalse(XrControllerMapping.isPointerScroll(InputDevice.SOURCE_ROTARY_ENCODER))
        assertFalse(XrControllerMapping.isPointerScroll(InputDevice.SOURCE_JOYSTICK))
        assertFalse(XrControllerMapping.isPointerScroll(InputDevice.SOURCE_UNKNOWN))
    }

    @Test
    fun `touch moves notify the player only once a real drag started`() {
        val move = XrPointerAction.MOVE
        assertFalse(XrControllerMapping.shouldNotifyPlayerOnTouch(move, XrTapClassifier.Decision.HOLD))
        assertTrue(XrControllerMapping.shouldNotifyPlayerOnTouch(move, XrTapClassifier.Decision.START_PASS_THROUGH))
        assertTrue(XrControllerMapping.shouldNotifyPlayerOnTouch(move, XrTapClassifier.Decision.PASS_THROUGH))
        assertFalse(XrControllerMapping.shouldNotifyPlayerOnTouch(XrPointerAction.UP, XrTapClassifier.Decision.TAP))
        assertFalse(XrControllerMapping.shouldNotifyPlayerOnTouch(XrPointerAction.DOWN, XrTapClassifier.Decision.HOLD))
    }

    @Test
    fun `button table`() {
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, XrControllerMapping.mapKey(KeyEvent.KEYCODE_BUTTON_A))
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, XrControllerMapping.mapKey(KeyEvent.KEYCODE_BUTTON_X))
        assertEquals(KeyEvent.KEYCODE_BACK, XrControllerMapping.mapKey(KeyEvent.KEYCODE_BUTTON_B))
        assertEquals(KeyEvent.KEYCODE_BACK, XrControllerMapping.mapKey(KeyEvent.KEYCODE_BUTTON_Y))
        assertNull(XrControllerMapping.mapKey(KeyEvent.KEYCODE_BACK))
        assertNull(XrControllerMapping.mapKey(KeyEvent.KEYCODE_DPAD_UP))
    }
}

class XrScrollActivityGateTest {

    @Test
    fun `first event passes, then at most one per interval`() {
        val g = XrScrollActivityGate(intervalMs = 250L)
        assertTrue(g.onScroll(1_000L))
        for (t in 1_011L until 1_250L step 11L) assertFalse(g.onScroll(t), "t=$t")
        assertTrue(g.onScroll(1_250L))
        assertFalse(g.onScroll(1_261L))
    }

    @Test
    fun `a new stick push after a pause passes at once`() {
        val g = XrScrollActivityGate(intervalMs = 250L)
        assertTrue(g.onScroll(0L))
        assertTrue(g.onScroll(5_000L))
    }

    @Test
    fun `a clock going backwards does not block it`() {
        val g = XrScrollActivityGate(intervalMs = 250L)
        assertTrue(g.onScroll(5_000L))
        assertTrue(g.onScroll(100L))
        assertFalse(g.onScroll(200L))
    }
}

class XrStickRepeaterTest {

    @Test
    fun `inside the dead zone nothing fires`() {
        val r = XrStickRepeater()
        assertNull(r.onScroll(0.02f, 0.05f, 0))
        assertNull(r.onScroll(0.0f, 0.09f, 50)) // 0.36 < 0.4 engage
    }

    @Test
    fun `push fires once, then repeats after the initial delay at the repeat interval`() {
        val r = XrStickRepeater()
        assertEquals(XrStickDirection.DOWN, r.onScroll(0f, -0.2f, 0))
        var t = 50L
        while (t < 400) { assertNull(r.onScroll(0f, -0.2f, t)); t += 50 }
        assertEquals(XrStickDirection.DOWN, r.onScroll(0f, -0.2f, 400))
        assertNull(r.onScroll(0f, -0.2f, 450))
        assertEquals(XrStickDirection.DOWN, r.onScroll(0f, -0.2f, 520))
    }

    @Test
    fun `dominant axis wins and direction change fires at once`() {
        val r = XrStickRepeater()
        assertEquals(XrStickDirection.RIGHT, r.onScroll(0.2f, 0.1f, 0))
        assertEquals(XrStickDirection.UP, r.onScroll(0.05f, 0.2f, 50))
        assertEquals(XrStickDirection.LEFT, r.onScroll(-0.2f, 0.0f, 100))
    }

    @Test
    fun `hysteresis keeps a held stick between release and engage`() {
        val r = XrStickRepeater()
        assertEquals(XrStickDirection.UP, r.onScroll(0f, 0.2f, 0))
        assertNull(r.onScroll(0f, 0.07f, 50)) // 0.28: still held, no repeat yet
        assertNull(r.onScroll(0f, 0.03f, 100)) // 0.12 < release: let go
        assertEquals(XrStickDirection.UP, r.onScroll(0f, 0.2f, 150)) // new push fires at once
    }

    @Test
    fun `an idle gap counts as release`() {
        val r = XrStickRepeater()
        assertEquals(XrStickDirection.LEFT, r.onScroll(-0.2f, 0f, 0))
        assertEquals(XrStickDirection.LEFT, r.onScroll(-0.2f, 0f, 1_000))
    }

    @Test
    fun `invert flags flip the direction`() {
        val r = XrStickRepeater(invertVertical = true)
        assertEquals(XrStickDirection.DOWN, r.onScroll(0f, 0.2f, 0))
    }

    @Test
    fun `diagonal wobble does not drop a held direction`() {
        val r = XrStickRepeater()
        assertEquals(XrStickDirection.RIGHT, r.onScroll(0.2f, 0f, 0))
        // vertical now dominates but stays below engage (0.4 = 0.1): held RIGHT axis still above release
        assertNull(r.onScroll(0.06f, 0.08f, 50))
        // no new press after a wobble; repeat timing continues from the original press
        assertEquals(XrStickDirection.RIGHT, r.onScroll(0.2f, 0.05f, 400))
        // a clear switch (above engage) fires the new direction at once
        assertEquals(XrStickDirection.UP, r.onScroll(0.02f, 0.2f, 450))
    }
}

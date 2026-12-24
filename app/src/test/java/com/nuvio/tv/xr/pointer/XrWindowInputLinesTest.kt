package com.nuvio.tv.xr.pointer

import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Event shapes from probe f (2026-12-13): 1048578 = right controller, 1048577 = left. */
class XrWindowInputLinesTest {
    private val right = 1048578
    private val left = 1048577
    private val touch = 0x1002
    private val lines = XrWindowInputLines("activity")

    @Test
    fun `a back press names the hand that points`() {
        assertEquals("pointer device=RIGHT_CONTROLLER source=0x1002 buttons=none window=activity",
            lines.motion(MotionEvent.ACTION_HOVER_MOVE, right, touch, 0, 0))
        assertEquals("key down KEYCODE_BACK device=-1 source=0x2002 pointing=RIGHT_CONTROLLER window=activity",
            lines.key(KeyEvent.ACTION_DOWN, "KEYCODE_BACK", -1, 0x2002))
        assertEquals("pointer device=RIGHT_CONTROLLER source=0x1002 buttons=BACK window=activity",
            lines.motion(MotionEvent.ACTION_HOVER_MOVE, right, touch, MotionEvent.BUTTON_BACK, 10))
        assertNull(lines.motion(MotionEvent.ACTION_HOVER_MOVE, right, touch, MotionEvent.BUTTON_BACK, 20))
        assertNotNull(lines.motion(MotionEvent.ACTION_HOVER_MOVE, right, touch, 0, 30), "released")
    }

    @Test
    fun `hovering and dragging are quiet, presses and a hand change are not`() {
        assertNotNull(lines.motion(MotionEvent.ACTION_HOVER_ENTER, right, touch, 0, 0))
        repeat(50) { assertNull(lines.motion(MotionEvent.ACTION_HOVER_MOVE, right, touch, 0, it * 11L)) }
        assertNull(lines.motion(MotionEvent.ACTION_HOVER_EXIT, right, touch, MotionEvent.BUTTON_PRIMARY, 560))
        assertEquals("touch down device=RIGHT_CONTROLLER source=0x1002 buttons=PRIMARY window=activity",
            lines.motion(MotionEvent.ACTION_DOWN, right, touch, MotionEvent.BUTTON_PRIMARY, 561))
        repeat(50) { assertNull(lines.motion(MotionEvent.ACTION_MOVE, right, touch, MotionEvent.BUTTON_PRIMARY, 570L + it)) }
        assertNotNull(lines.motion(MotionEvent.ACTION_UP, right, touch, 0, 700))
        assertNotNull(lines.motion(MotionEvent.ACTION_HOVER_MOVE, left, touch, 0, 800))
    }

    @Test
    fun `a held stick is one line`() {
        assertNotNull(lines.motion(MotionEvent.ACTION_SCROLL, -1, 0x2, 0, 0))
        repeat(200) { assertNull(lines.motion(MotionEvent.ACTION_SCROLL, -1, 0x2, 0, 11L * (it + 1))) }
        assertNotNull(lines.motion(MotionEvent.ACTION_SCROLL, -1, 0x2, 0, 5000))
    }

    @Test
    fun `typed characters are not logged`() {
        assertNull(lines.key(KeyEvent.ACTION_DOWN, null, 3, 0x101))
    }

    @Test
    fun `unknown buttons and devices keep their numbers`() {
        assertEquals("PRIMARY+0x100", XrWindowInputLines.buttonNames(0x101))
        assertEquals("7", XrWindowInputLines.deviceName(7))
    }
}

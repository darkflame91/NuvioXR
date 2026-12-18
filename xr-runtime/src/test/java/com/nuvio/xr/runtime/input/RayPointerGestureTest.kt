package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.input.PanelHitMapper.Target
import com.nuvio.xr.runtime.input.PanelPointer.Action
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RayPointerGestureTest {
    private val ms = 1_000_000L
    private fun at(x: Float, y: Float) = Target.Inside(x, y)
    private fun g() = RayPointerGesture(pressSlopPx = 30f)
    private fun RayPointerGesture.step(t: Target, trigger: Float, time: Long, button: Boolean = false) =
        update(t, trigger, button, time * ms)

    @Test
    fun `hover, press and release at the same spot is DOWN then UP`() {
        val p = g()
        assertEquals(listOf(Action.HOVER_MOVE), p.step(at(100f, 100f), 0f, 0).map { it.action })
        assertEquals(emptyList(), p.step(at(100.2f, 100f), 0f, 10), "sub-pixel hover jitter dropped")
        val down = p.step(at(100f, 100f), 0.9f, 20).single()
        assertEquals(Action.DOWN, down.action)
        assertTrue(p.pressed)
        assertFalse(p.hovering)
        val up = p.step(at(100f, 100f), 0.1f, 30).single()
        assertEquals(Action.UP, up.action)
        assertEquals(100f, up.x)
    }

    @Test
    fun `DOWN lands where the trigger started moving, not at the dip`() {
        val p = g()
        p.step(at(100f, 100f), 0f, 0)
        p.step(at(100f, 100f), 0.2f, 10) // latch here
        p.step(at(105f, 110f), 0.4f, 20)
        val down = p.step(at(110f, 120f), 0.7f, 30).single()
        assertEquals(Action.DOWN, down.action)
        assertEquals(100f, down.x)
        assertEquals(100f, down.y)
    }

    @Test
    fun `jitter inside the press slop sends no MOVE, so a tap stays a tap`() {
        val p = g()
        p.step(at(100f, 100f), 0.9f, 0)
        assertEquals(emptyList(), p.step(at(120f, 110f), 0.9f, 10))
        assertEquals(emptyList(), p.step(at(80f, 90f), 0.9f, 20))
        val up = p.step(at(110f, 100f), 0f, 30).single()
        assertEquals(Action.UP, up.action)
        assertEquals(100f, up.x, "UP at the DOWN point while within slop")
    }

    @Test
    fun `drag past the slop moves with the ray and releases at the last point`() {
        val p = g()
        p.step(at(100f, 300f), 0.9f, 0)
        val first = p.step(at(100f, 250f), 0.9f, 10).single()
        assertEquals(Action.MOVE, first.action)
        assertEquals(250f, first.y)
        assertEquals(Action.MOVE, p.step(at(100f, 240f), 0.9f, 20).single().action)
        assertEquals(emptyList(), p.step(at(100.3f, 240f), 0.9f, 30), "sub-pixel move dropped")
        val up = p.step(at(100f, 230f), 0.2f, 40)
        assertEquals(listOf(Action.MOVE, Action.UP), up.map { it.action })
        assertEquals(230f, up.last().y)
    }

    @Test
    fun `trigger hysteresis keeps the press between thresholds`() {
        val p = g()
        p.step(at(10f, 10f), 0.7f, 0)
        assertEquals(emptyList(), p.step(at(10f, 10f), 0.4f, 10))
        assertTrue(p.pressed)
        assertEquals(Action.UP, p.step(at(10f, 10f), 0.3f, 20).single().action)
    }

    @Test
    fun `a button press presses at the current point and releases with the button`() {
        val p = g()
        p.step(at(10f, 10f), 0.2f, 0) // trigger resting slightly: latch must not apply to a button press
        p.step(at(50f, 10f), 0.2f, 10)
        val down = p.step(at(50f, 10f), 0.2f, 20, button = true).single()
        assertEquals(Action.DOWN, down.action)
        assertEquals(50f, down.x)
        assertEquals(Action.UP, p.step(at(50f, 10f), 0f, 30, button = false).single().action)
    }

    @Test
    fun `drag slightly off the edge clamps, far off cancels`() {
        val p = g()
        p.step(at(500f, 1070f), 0.9f, 0)
        assertEquals(Action.MOVE, p.step(at(600f, 1070f), 0.9f, 10).single().action)
        val clamped = p.step(Target.Outside(700f, 1079f, 0.1f), 0.9f, 20).single()
        assertEquals(Action.MOVE, clamped.action)
        assertEquals(1079f, clamped.y)
        assertEquals(Action.CANCEL, p.step(Target.Outside(800f, 1079f, 0.3f), 0.9f, 30).single().action)
        assertFalse(p.pressed)
        assertEquals(listOf(Action.HOVER_MOVE), p.step(at(800f, 1000f), 0.9f, 40).map { it.action },
            "still held after the cancel: hover only, no new DOWN")
        p.step(at(800f, 1000f), 0f, 50)
        assertEquals(Action.DOWN, p.step(at(800f, 1000f), 0.9f, 60).single().action)
    }

    @Test
    fun `a lost ray cancels after the timeout, a short loss does not`() {
        val p = g()
        p.step(at(100f, 100f), 0.9f, 0)
        assertEquals(emptyList(), p.step(Target.Miss, 0.9f, 100))
        assertEquals(emptyList(), p.step(Target.Miss, 0.9f, 350))
        assertEquals(emptyList(), p.step(at(100f, 100f), 0.9f, 360), "back in time")
        p.step(Target.Miss, 0.9f, 400)
        assertEquals(emptyList(), p.step(Target.Miss, 0.9f, 699))
        assertEquals(Action.CANCEL, p.step(Target.Miss, 0.9f, 700).single().action)
    }

    @Test
    fun `release while the ray is briefly lost is an UP at the last point`() {
        val p = g()
        p.step(at(100f, 100f), 0.9f, 0)
        val up = p.step(Target.Miss, 0f, 50).single()
        assertEquals(Action.UP, up.action)
        assertEquals(100f, up.x)
    }

    @Test
    fun `a press that starts off the panel never becomes a DOWN`() {
        val p = g()
        assertEquals(emptyList(), p.step(Target.Miss, 0.9f, 0))
        assertEquals(listOf(Action.HOVER_MOVE), p.step(at(10f, 10f), 0.9f, 10).map { it.action })
        assertFalse(p.pressed)
        p.step(at(10f, 10f), 0f, 20)
        assertEquals(Action.DOWN, p.step(at(10f, 10f), 0.9f, 30).single().action)
    }

    @Test
    fun `leaving the panel while hovering sends HOVER_EXIT once`() {
        val p = g()
        p.step(at(10f, 10f), 0f, 0)
        assertEquals(Action.HOVER_EXIT, p.step(Target.Outside(0f, 10f, 0.05f), 0f, 10).single().action)
        assertEquals(emptyList(), p.step(Target.Miss, 0f, 20))
    }

    @Test
    fun `cancel ends a press with CANCEL and a hover with HOVER_EXIT`() {
        val p = g()
        p.step(at(10f, 10f), 0.9f, 0)
        assertEquals(Action.CANCEL, p.cancel(10 * ms).single().action)
        assertEquals(emptyList(), p.cancel(20 * ms))
        assertEquals(listOf(Action.HOVER_MOVE), p.step(at(10f, 10f), 0.9f, 30).map { it.action }, "held: no DOWN")
        assertEquals(Action.HOVER_EXIT, p.cancel(40 * ms).single().action)
        p.step(at(10f, 10f), 0f, 50)
        assertEquals(Action.DOWN, p.step(at(10f, 10f), 0.9f, 60).last().action)
    }

    @Test
    fun `fast pull with a dip beyond the slop still presses at the original latch`() {
        val p = g()
        p.step(at(100f, 100f), 0.2f, 0) // latch here
        p.step(at(160f, 100f), 0.3f, 50) // dip > slop, latch younger than 150 ms
        p.step(at(200f, 100f), 0.4f, 100)
        val down = p.step(at(210f, 100f), 0.7f, 140).single()
        assertEquals(Action.DOWN, down.action)
        assertEquals(100f, down.x)
        assertEquals(100f, down.y)
    }

    @Test
    fun `partial pull while moving - DOWN lands at the recent point`() {
        val p = g()
        p.step(at(100f, 100f), 0.2f, 0) // latch here
        p.step(at(200f, 100f), 0.3f, 100) // moved, but the latch is still young
        p.step(at(300f, 100f), 0.4f, 200) // old latch, moved > slop: re-latch here
        val down = p.step(at(310f, 100f), 0.7f, 250).single()
        assertEquals(Action.DOWN, down.action)
        assertEquals(300f, down.x)
        assertEquals(100f, down.y)
    }

    @Test
    fun `small jitter within the slop keeps the original latch`() {
        val p = g()
        p.step(at(100f, 100f), 0.2f, 0)
        p.step(at(115f, 105f), 0.3f, 10)
        p.step(at(90f, 95f), 0.4f, 20)
        val down = p.step(at(120f, 110f), 0.7f, 30).single()
        assertEquals(100f, down.x)
        assertEquals(100f, down.y)
    }

    @Test
    fun `cancel while idle only arms the release wait, the press that switches hands does not click`() {
        val p = g()
        assertEquals(emptyList(), p.cancel(0))
        assertEquals(listOf(Action.HOVER_MOVE), p.step(at(10f, 10f), 0.9f, 10).map { it.action }, "held after cancel: no DOWN")
        assertEquals(emptyList(), p.step(at(10f, 10f), 0.9f, 20))
        p.step(at(10f, 10f), 0f, 30)
        assertEquals(Action.DOWN, p.step(at(10f, 10f), 0.9f, 40).single().action)
    }
}

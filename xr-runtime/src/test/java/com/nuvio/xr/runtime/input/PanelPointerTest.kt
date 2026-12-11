package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.input.PanelPointer.Action
import com.nuvio.xr.runtime.math.QuadHit
import com.nuvio.xr.runtime.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PanelPointerTest {

    private fun hit(u: Float, v: Float) = QuadHit(u, v, 1f, Vec3.ZERO, u in 0f..1f && v in 0f..1f)

    @Test
    fun `hover then press and release at the same spot gives DOWN and UP`() {
        val p = PanelPointer(1000, 500)
        assertEquals(listOf(Action.HOVER_MOVE), p.update(hit(0.5f, 0.5f), 0f, 1).map { it.action })
        assertEquals(emptyList(), p.update(hit(0.5f, 0.5f), 0.2f, 2))
        val down = p.update(hit(0.5f, 0.5f), 0.9f, 3).single()
        assertEquals(Action.DOWN, down.action)
        assertEquals(500f, down.x)
        assertEquals(250f, down.y)
        assertTrue(p.pressed)
        assertEquals(emptyList(), p.update(hit(0.5f, 0.5f), 0.5f, 4), "hysteresis: 0.5 keeps the press")
        val up = p.update(hit(0.5f, 0.5f), 0.1f, 5).single()
        assertEquals(Action.UP, up.action)
        assertEquals(500f, up.x)
    }

    @Test
    fun `drag emits moves and clamps to the panel when the ray leaves it`() {
        val p = PanelPointer(1000, 500)
        p.update(hit(0.2f, 0.5f), 1f, 1)
        val move = p.update(hit(0.6f, 0.5f), 1f, 2).single()
        assertEquals(Action.MOVE, move.action)
        assertEquals(600f, move.x)
        val clamped = p.update(hit(1.4f, -0.2f), 1f, 3).single()
        assertEquals(999f, clamped.x)
        assertEquals(0f, clamped.y)
        // Ray lost entirely: no event, release happens at the last position.
        assertEquals(emptyList(), p.update(null, 1f, 4))
        val up = p.update(null, 0f, 5).single()
        assertEquals(Action.UP, up.action)
        assertEquals(999f, up.x)
    }

    @Test
    fun `no press starts outside the panel and hover exits once`() {
        val p = PanelPointer(1000, 500)
        assertEquals(emptyList(), p.update(hit(1.2f, 0.5f), 1f, 1))
        p.update(hit(0.3f, 0.3f), 0f, 2)
        assertEquals(listOf(Action.HOVER_EXIT), p.update(null, 0f, 3).map { it.action })
        assertEquals(emptyList(), p.update(null, 0f, 4))
    }

    @Test
    fun `move and release in the same frame keep their order`() {
        val p = PanelPointer(1000, 500)
        p.update(hit(0.2f, 0.2f), 1f, 1)
        assertEquals(listOf(Action.MOVE, Action.UP), p.update(hit(0.4f, 0.2f), 0f, 2).map { it.action })
    }

    @Test
    fun `cancel releases a press once`() {
        val p = PanelPointer(1000, 500)
        p.update(hit(0.2f, 0.2f), 1f, 1)
        assertEquals(Action.UP, p.cancel(2)?.action)
        assertEquals(null, p.cancel(3))
    }
}

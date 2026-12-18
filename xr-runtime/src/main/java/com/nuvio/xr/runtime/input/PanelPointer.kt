package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.QuadHit
import kotlin.math.abs

/**
 * Turns per-frame (ray hit on a UI panel, trigger value) samples into pointer events in panel pixels: trigger press
 * on the panel → DOWN, movement while pressed → MOVE (clamped to the panel, so a drag can leave the edge), release
 * → UP. Without the trigger: HOVER_MOVE / HOVER_EXIT. Pure logic (JVM-tested); the Android adapter turns events into
 * MotionEvents for the panel's view tree. Seed of the P2.5 immersive input (curved panels map the hit first).
 */
class PanelPointer(
    val widthPx: Int,
    val heightPx: Int,
    private val pressThreshold: Float = 0.6f,
    private val releaseThreshold: Float = 0.35f,
    private val moveSlopPx: Float = 0.5f,
) {
    /** CANCEL is never produced here; P2.5's [RayPointerGesture] uses it to end a press without a click. */
    enum class Action { DOWN, MOVE, UP, CANCEL, HOVER_MOVE, HOVER_EXIT }

    data class Event(val action: Action, val x: Float, val y: Float, val timeNs: Long)

    var pressed: Boolean = false
        private set
    private var hovering = false
    private var lastX = 0f
    private var lastY = 0f

    /** [hit]: this frame's ray hit on the panel plane (null = no intersection). */
    fun update(hit: QuadHit?, trigger: Float, timeNs: Long): List<Event> {
        val events = ArrayList<Event>(2)
        if (pressed) {
            if (hit != null) {
                val x = clampX(hit.pixelX(widthPx))
                val y = clampY(hit.pixelY(heightPx))
                if (abs(x - lastX) > moveSlopPx || abs(y - lastY) > moveSlopPx) {
                    lastX = x
                    lastY = y
                    events += Event(Action.MOVE, x, y, timeNs)
                }
            }
            if (trigger <= releaseThreshold) {
                pressed = false
                events += Event(Action.UP, lastX, lastY, timeNs)
            }
            return events
        }
        if (hit == null || !hit.inside) {
            if (hovering) {
                hovering = false
                events += Event(Action.HOVER_EXIT, lastX, lastY, timeNs)
            }
            return events
        }
        val x = clampX(hit.pixelX(widthPx))
        val y = clampY(hit.pixelY(heightPx))
        if (trigger >= pressThreshold) {
            hovering = false
            pressed = true
            lastX = x
            lastY = y
            events += Event(Action.DOWN, x, y, timeNs)
        } else if (!hovering || abs(x - lastX) > moveSlopPx || abs(y - lastY) > moveSlopPx) {
            hovering = true
            lastX = x
            lastY = y
            events += Event(Action.HOVER_MOVE, x, y, timeNs)
        }
        return events
    }

    /** Ends a press without a click target (e.g. the panel is hidden): returns the UP to dispatch, if any. */
    fun cancel(timeNs: Long): Event? {
        if (!pressed) return null
        pressed = false
        return Event(Action.UP, lastX, lastY, timeNs)
    }

    private fun clampX(x: Float) = x.coerceIn(0f, (widthPx - 1).toFloat())
    private fun clampY(y: Float) = y.coerceIn(0f, (heightPx - 1).toFloat())
}

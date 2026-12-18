package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.input.PanelHitMapper.Target
import com.nuvio.xr.runtime.input.PanelPointer.Action
import com.nuvio.xr.runtime.input.PanelPointer.Event
import kotlin.math.abs
import kotlin.math.hypot

/**
 * P2.5 pointer gesture for the immersive controls panel (ARCHITECTURE-input.md §5.9.1, D66): turns one hand's
 * per-frame (mapped hit, trigger, A/X) samples into panel pointer events. Successor of [PanelPointer] (kept for the
 * probes); the panel's tap layer then classifies tap / drag / long press exactly as in the 2D window.
 *
 * - Hover: HOVER_MOVE while on the panel and not pressed (moves under [hoverSlopPx] are dropped), HOVER_EXIT on leaving.
 * - Press: trigger ≥ [pressThreshold] (release ≤ [releaseThreshold]) or [update]'s `button` (A/X routed to the pointer).
 *   A press only starts on the panel; one that starts off it is ignored until released.
 * - DOWN lands at the point latched when the trigger first passed [prePressThreshold], so the pull's dip does not move
 *   the click; a latch older than [latchMaxAgeNs] is renewed when the ray is more than [pressSlopPx] from it (a slow pull while
 *   aiming), a younger one is kept (the dip of a normal pull; buttons press at once: current point).
 * - No MOVE until the pointer is more than [pressSlopPx] from the DOWN point (jitter never turns a tap or hold into a
 *   drag); then MOVEs follow the ray, clamped to the panel edge while outside it by at most [dragMargin] of its size.
 * - CANCEL when the ray is further outside, lost for [lostTimeoutNs], or [cancel] is called (panel hidden / disposed,
 *   session unfocused, hand switch); afterwards nothing presses again until the input is released.
 *
 * Pure (JVM-tested); render thread in practice. Times in ns.
 */
class RayPointerGesture(
    private val pressSlopPx: Float,
    private val pressThreshold: Float = 0.6f,
    private val releaseThreshold: Float = 0.35f,
    private val prePressThreshold: Float = 0.15f,
    private val dragMargin: Float = 0.25f,
    private val lostTimeoutNs: Long = 300_000_000L,
    private val hoverSlopPx: Float = 0.5f,
    private val moveSlopPx: Float = 0.5f,
    private val latchMaxAgeNs: Long = 150_000_000L,
) {
    /** A DOWN was sent and no UP/CANCEL yet. */
    var pressed: Boolean = false
        private set

    /** Hover events were sent and no HOVER_EXIT yet. */
    var hovering: Boolean = false
        private set

    private var triggerHeld = false
    /** Input is held but must be released before a new press (started off the panel, or canceled). */
    private var awaitRelease = false
    private var latched = false
    private var latchX = 0f
    private var latchY = 0f
    private var latchTimeNs = 0L
    private var downX = 0f
    private var downY = 0f
    private var slopExceeded = false
    private var lastX = 0f
    private var lastY = 0f
    private var lostSinceNs = NOT_LOST

    fun update(target: Target, trigger: Float, button: Boolean, timeNs: Long): List<Event> {
        triggerHeld = if (triggerHeld) trigger > releaseThreshold else trigger >= pressThreshold
        val held = triggerHeld || button
        val events = ArrayList<Event>(2)
        if (pressed) {
            updatePressed(target, held, timeNs, events)
            return events
        }
        if (awaitRelease) {
            if (!held) awaitRelease = false
            latched = false
            hover(target, timeNs, events)
            return events
        }
        if (target !is Target.Inside) {
            latched = false
            hover(target, timeNs, events)
            if (held) awaitRelease = true
            return events
        }
        if (trigger >= prePressThreshold) {
            if (!latched || (timeNs - latchTimeNs > latchMaxAgeNs &&
                    hypot(target.x - latchX, target.y - latchY) > pressSlopPx)
            ) {
                // First point of the pull, or an old latch the ray moved away from (slow pull while aiming).
                latched = true
                latchTimeNs = timeNs
                latchX = target.x
                latchY = target.y
            }
        } else {
            latched = false
        }
        if (held) {
            val x = if (triggerHeld && latched) latchX else target.x
            val y = if (triggerHeld && latched) latchY else target.y
            latched = false
            hovering = false
            pressed = true
            slopExceeded = false
            lostSinceNs = NOT_LOST
            downX = x; downY = y; lastX = x; lastY = y
            events += Event(Action.DOWN, x, y, timeNs)
            return events
        }
        hover(target, timeNs, events)
        return events
    }

    /** Ends the gesture without a click (panel hidden or disposed, session unfocused, hand switch). */
    fun cancel(timeNs: Long): List<Event> {
        latched = false
        return when {
            pressed -> {
                pressed = false
                awaitRelease = true
                listOf(Event(Action.CANCEL, lastX, lastY, timeNs))
            }
            hovering -> {
                hovering = false
                awaitRelease = true
                listOf(Event(Action.HOVER_EXIT, lastX, lastY, timeNs))
            }
            else -> {
                awaitRelease = true
                emptyList()
            }
        }
    }

    private fun updatePressed(target: Target, held: Boolean, timeNs: Long, events: MutableList<Event>) {
        val point: Pair<Float, Float>? = when (target) {
            is Target.Inside -> target.x to target.y
            is Target.Outside -> if (target.overshoot > dragMargin) {
                cancelPress(timeNs, events, held)
                return
            } else target.x to target.y
            Target.Miss -> null
        }
        if (point == null) {
            if (lostSinceNs == NOT_LOST) lostSinceNs = timeNs
            if (timeNs - lostSinceNs >= lostTimeoutNs) {
                cancelPress(timeNs, events, held)
                return
            }
        } else {
            lostSinceNs = NOT_LOST
            val (x, y) = point
            if (!slopExceeded) {
                if (hypot(x - downX, y - downY) > pressSlopPx) {
                    slopExceeded = true
                    lastX = x; lastY = y
                    events += Event(Action.MOVE, x, y, timeNs)
                }
            } else if (abs(x - lastX) > moveSlopPx || abs(y - lastY) > moveSlopPx) {
                lastX = x; lastY = y
                events += Event(Action.MOVE, x, y, timeNs)
            }
        }
        if (!held) {
            pressed = false
            events += Event(Action.UP, lastX, lastY, timeNs)
        }
    }

    private fun cancelPress(timeNs: Long, events: MutableList<Event>, held: Boolean) {
        pressed = false
        awaitRelease = held
        events += Event(Action.CANCEL, lastX, lastY, timeNs)
    }

    private fun hover(target: Target, timeNs: Long, events: MutableList<Event>) {
        if (target is Target.Inside) {
            if (!hovering || abs(target.x - lastX) > hoverSlopPx || abs(target.y - lastY) > hoverSlopPx) {
                hovering = true
                lastX = target.x; lastY = target.y
                events += Event(Action.HOVER_MOVE, target.x, target.y, timeNs)
            }
        } else if (hovering) {
            hovering = false
            events += Event(Action.HOVER_EXIT, lastX, lastY, timeNs)
        }
    }

    private companion object {
        const val NOT_LOST = Long.MIN_VALUE
    }
}

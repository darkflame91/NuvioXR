package com.nuvio.tv.xr.pointer

import android.view.InputDevice
import android.view.KeyEvent
import kotlin.math.abs

/** D-pad direction a controller stick is held in. */
enum class XrStickDirection(val keyCode: Int) {
    UP(KeyEvent.KEYCODE_DPAD_UP),
    DOWN(KeyEvent.KEYCODE_DPAD_DOWN),
    LEFT(KeyEvent.KEYCODE_DPAD_LEFT),
    RIGHT(KeyEvent.KEYCODE_DPAD_RIGHT),
}

/**
 * Pure mapping rules for controller input in the 2D window (task P1.3; notes:REQUIREMENTS
 * "Controller input", probe f in notes:2026-12-12-session1).
 */
object XrControllerMapping {

    /** Whether touch [action] with classifier [decision] should count as "the user is moving the pointer" for the player controls. */
    fun shouldNotifyPlayerOnTouch(action: XrPointerAction, decision: XrTapClassifier.Decision): Boolean =
        (action == XrPointerAction.MOVE || action == XrPointerAction.POINTER_DOWN) &&
            (decision == XrTapClassifier.Decision.START_PASS_THROUGH ||
                decision == XrTapClassifier.Decision.PASS_THROUGH)

    /**
     * Quest controllers in the 2D window deliver thumbsticks as `ACTION_SCROLL` from a "Virtual" device with
     * source 0x2 (`SOURCE_CLASS_POINTER` only, tool UNKNOWN), AXIS_VSCROLL/AXIS_HSCROLL in about -0.25..0.25.
     * A real mouse wheel has `SOURCE_MOUSE` (0x2002) and keeps scrolling natively.
     */
    fun isStickScroll(source: Int): Boolean =
        source and InputDevice.SOURCE_MOUSE != InputDevice.SOURCE_MOUSE

    /**
     * Key remap. Y already arrives as KEYCODE_BACK. A, X and B were NOT delivered as key events in probe f
     * (no distinct event for A/X; B at most a pointer click), so these entries only matter on runtimes or
     * devices that do send gamepad key codes. Null = leave the key alone.
     */
    fun mapKey(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_X -> KeyEvent.KEYCODE_DPAD_CENTER
        KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_Y -> KeyEvent.KEYCODE_BACK
        else -> null
    }
}

/**
 * Turns the stream of stick SCROLL events into discrete D-pad presses: a press when the stick leaves the
 * dead zone, then, if still held, one more after [initialDelayMs] and every [repeatMs] after that. Driven
 * only by incoming events (no timers); [idleGapMs] without an event counts as release.
 *
 * Deflection = |axis| / [fullScale] (probe f saw at most 0.25). Sign convention is Android's wheel one
 * (VSCROLL > 0 = up, HSCROLL > 0 = right; confirmed by probe f); flip [invertVertical]/[invertHorizontal] if the device says otherwise.
 */
class XrStickRepeater(
    private val engage: Float = 0.4f,
    private val release: Float = 0.2f,
    private val initialDelayMs: Long = 400L,
    private val repeatMs: Long = 120L,
    private val idleGapMs: Long = 250L,
    private val fullScale: Float = 0.25f,
    private val invertVertical: Boolean = false,
    private val invertHorizontal: Boolean = false,
) {
    private var active: XrStickDirection? = null
    private var nextFireAt = 0L
    private var lastEventAt = Long.MIN_VALUE

    /** Returns the direction to press for this event, or null. */
    fun onScroll(horizontal: Float, vertical: Float, timeMs: Long): XrStickDirection? {
        if (lastEventAt != Long.MIN_VALUE && timeMs - lastEventAt > idleGapMs) reset()
        lastEventAt = timeMs
        val dx = (if (invertHorizontal) -horizontal else horizontal) / fullScale
        val dy = (if (invertVertical) -vertical else vertical) / fullScale
        val horizontalDominant = abs(dx) > abs(dy)
        val magnitude = if (horizontalDominant) abs(dx) else abs(dy)
        var direction = if (horizontalDominant) {
            if (dx > 0) XrStickDirection.RIGHT else XrStickDirection.LEFT
        } else {
            if (dy > 0) XrStickDirection.UP else XrStickDirection.DOWN
        }
        val held = active
        if (held != null && direction != held && magnitude < engage) {
            // Wobble: the new direction is not strong enough to switch. Keep the held one while its own
            // axis (projected, so the opposite sign counts as negative) stays above the release level.
            val along = when (held) {
                XrStickDirection.UP -> dy
                XrStickDirection.DOWN -> -dy
                XrStickDirection.RIGHT -> dx
                XrStickDirection.LEFT -> -dx
            }
            if (along >= release) direction = held
        }
        val threshold = if (active == direction) release else engage
        if (magnitude < threshold && active != direction) {
            reset()
            lastEventAt = timeMs
            return null
        }
        if (active == direction && direction != null && heldAlong(direction, dx, dy) < release) {
            reset()
            lastEventAt = timeMs
            return null
        }
        if (direction != active) {
            active = direction
            nextFireAt = timeMs + initialDelayMs
            return direction
        }
        if (timeMs >= nextFireAt) {
            nextFireAt = timeMs + repeatMs
            return direction
        }
        return null
    }

    private fun heldAlong(d: XrStickDirection, dx: Float, dy: Float): Float = when (d) {
        XrStickDirection.UP -> dy
        XrStickDirection.DOWN -> -dy
        XrStickDirection.RIGHT -> dx
        XrStickDirection.LEFT -> -dx
    }

    fun reset() {
        active = null
        nextFireAt = 0L
        lastEventAt = Long.MIN_VALUE
    }
}

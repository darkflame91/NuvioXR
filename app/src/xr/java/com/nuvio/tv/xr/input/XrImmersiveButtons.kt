package com.nuvio.tv.xr.input

import android.view.KeyEvent
import com.nuvio.tv.xr.pointer.XrStickRepeater
import com.nuvio.xr.runtime.input.ActiveHand.Hand

/** One hand's buttons for a frame (OpenXR actions, P2.5b): A or X = [primary], stick −1..1 (y up). B and Y: [XrFaceButtons]. */
data class XrHandButtons(
    val primary: Boolean = false,
    val stickX: Float = 0f,
    val stickY: Float = 0f,
    /** This hand's ray is on the controls panel (`PanelHitMapper.Target.Inside`). */
    val rayOnPanel: Boolean = false,
    /** False: the controller is gone (OH3), which is not a release. */
    val active: Boolean = true,
) {
    companion object {
        val NONE = XrHandButtons()
    }
}

/** A key event to send to the panel window ([KeyEvent] fields; P2.5b builds the KeyEvent). */
data class XrKeyOut(
    val action: Int,
    val keyCode: Int,
    val repeatCount: Int,
    val flags: Int,
    val downTimeMs: Long,
    val eventTimeMs: Long,
)

/**
 * P2.5 immersive button and stick mapping (ARCHITECTURE-input.md §5.9.1, D32, D66). Both hands always act:
 * - A / X: a press whose hand's ray is on the panel belongs to the pointer ([pointerButton]: the gesture presses
 *   there, and the tap layer turns it into a click, long press or focus-select); otherwise DPAD_CENTER DOWN, a DOWN
 *   repeat 1 with FLAG_LONG_PRESS after [longPressTimeoutMs], UP on release (a TV remote's OK).
 * - B / Y are not here: [XrFaceButtons] (P6.6).
 * - Stick: a held D-pad key per hand from [XrStickRepeater] (fed every frame, full scale 1): DOWN repeat 0 when a
 *   direction engages, DOWN repeat n at each repeat, UP on release or direction change.
 * [cancelAll] ends every held key with FLAG_CANCELED (session unfocused, theater left), a controller that is gone
 * ([XrHandButtons.active]) its own; a button still held then
 * does not press again until released. Pure (JVM-tested); one instance per theater, render thread.
 */
class XrImmersiveButtons(
    private val longPressTimeoutMs: Long = DEFAULT_LONG_PRESS_MS,
    newRepeater: () -> XrStickRepeater = { XrStickRepeater(fullScale = 1f) },
) {
    private class HandState(val repeater: XrStickRepeater) {
        var primaryDown = false
        var primaryToPointer = false
        var centerDownAt = NONE
        var centerLongSent = false
        var dpadKey = 0
        var dpadDownAt = NONE
        var dpadRepeat = 0
    }

    private val left = HandState(newRepeater())
    private val right = HandState(newRepeater())

    private fun state(hand: Hand) = if (hand == Hand.LEFT) left else right

    /** Whether A/X on [hand] goes down this frame (for `ActiveHand.Sample.pressStarted`); call before [update]. */
    fun primaryPressStarts(hand: Hand, buttons: XrHandButtons): Boolean = buttons.primary && !state(hand).primaryDown

    /** Whether [hand]'s A/X is held as a pointer press (the `button` input of `RayPointerGesture.update`). */
    fun pointerButton(hand: Hand?): Boolean = hand != null && state(hand).let { it.primaryDown && it.primaryToPointer }

    fun update(leftButtons: XrHandButtons, rightButtons: XrHandButtons, timeMs: Long): List<XrKeyOut> {
        val out = ArrayList<XrKeyOut>(2)
        updateHand(left, leftButtons, timeMs, out)
        updateHand(right, rightButtons, timeMs, out)
        return out
    }

    fun cancelAll(timeMs: Long): List<XrKeyOut> {
        val out = ArrayList<XrKeyOut>(2)
        for (s in listOf(left, right)) cancelHand(s, timeMs, out)
        return out
    }

    private fun cancelHand(s: HandState, timeMs: Long, out: MutableList<XrKeyOut>) {
        if (s.centerDownAt != NONE) out += up(KeyEvent.KEYCODE_DPAD_CENTER, s.centerDownAt, timeMs, canceled = true)
        if (s.dpadKey != 0) out += up(s.dpadKey, s.dpadDownAt, timeMs, canceled = true)
        s.centerDownAt = NONE
        s.centerLongSent = false
        s.dpadKey = 0
        s.dpadDownAt = NONE
        s.primaryToPointer = false
        s.repeater.reset()
    }

    private fun updateHand(s: HandState, b: XrHandButtons, timeMs: Long, out: MutableList<XrKeyOut>) {
        if (!b.active) {
            cancelHand(s, timeMs, out)
            return
        }
        // A / X
        if (b.primary && !s.primaryDown) {
            s.primaryDown = true
            if (b.rayOnPanel) {
                s.primaryToPointer = true
            } else {
                s.primaryToPointer = false
                s.centerDownAt = timeMs
                s.centerLongSent = false
                out += XrKeyOut(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0, 0, timeMs, timeMs)
            }
        } else if (b.primary) {
            if (s.centerDownAt != NONE && !s.centerLongSent && timeMs - s.centerDownAt >= longPressTimeoutMs) {
                s.centerLongSent = true
                out += XrKeyOut(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 1, KeyEvent.FLAG_LONG_PRESS,
                    s.centerDownAt, timeMs)
            }
        } else if (s.primaryDown) {
            s.primaryDown = false
            s.primaryToPointer = false
            if (s.centerDownAt != NONE) out += up(KeyEvent.KEYCODE_DPAD_CENTER, s.centerDownAt, timeMs)
            s.centerDownAt = NONE
            s.centerLongSent = false
        }
        // Stick → held D-pad key
        val fired = s.repeater.onScroll(b.stickX, b.stickY, timeMs)
        val heldKey = s.repeater.held?.keyCode ?: 0
        if (s.dpadKey != 0 && s.dpadKey != heldKey) {
            out += up(s.dpadKey, s.dpadDownAt, timeMs)
            s.dpadKey = 0
            s.dpadDownAt = NONE
        }
        if (fired != null) {
            if (s.dpadKey == fired.keyCode) {
                s.dpadRepeat++
            } else {
                s.dpadKey = fired.keyCode
                s.dpadDownAt = timeMs
                s.dpadRepeat = 0
            }
            out += XrKeyOut(KeyEvent.ACTION_DOWN, fired.keyCode, s.dpadRepeat, 0, s.dpadDownAt, timeMs)
        }
    }

    private fun up(keyCode: Int, downAt: Long, timeMs: Long, canceled: Boolean = false) =
        XrKeyOut(KeyEvent.ACTION_UP, keyCode, 0, if (canceled) KeyEvent.FLAG_CANCELED else 0, downAt, timeMs)

    companion object {
        /** Android's default long-press timeout; P2.5b passes `ViewConfiguration.getLongPressTimeout()`. */
        const val DEFAULT_LONG_PRESS_MS = 400L
        private const val NONE = Long.MIN_VALUE
    }
}

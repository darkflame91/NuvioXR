package com.nuvio.tv.xr.input

import com.nuvio.xr.runtime.input.ControllerFrame
import com.nuvio.xr.runtime.input.HandInput

/**
 * P6.6: B and Y in the theater, each by itself, from the OpenXR actions. Released = BACK, whatever the other controller does
 * (asleep, missing, on the table), wherever the ray points and whether or not there is a controls panel; only losing focus or
 * that controller itself (OH3: off, or put down for bare hands) ends a press without BACK. A button already held when the
 * theater (or its focus) starts counts only after it was released. A and X: [XrImmersiveButtons]. Pure (JVM-tested), render
 * thread.
 */
class XrFaceButtons {
    enum class Button { Y, B }

    private enum class State { WAIT_RELEASE, UP, DOWN }

    private val states = Array(Button.entries.size) { State.WAIT_RELEASE }

    /** The buttons whose release is a BACK in this frame. */
    fun update(frame: ControllerFrame, focused: Boolean): List<Button> {
        val y = released(Button.Y, frame.left, focused)
        val b = released(Button.B, frame.right, focused)
        return when {
            y && b -> listOf(Button.Y, Button.B)
            y -> listOf(Button.Y)
            b -> listOf(Button.B)
            else -> emptyList()
        }
    }

    private fun released(button: Button, input: HandInput, focused: Boolean): Boolean {
        val before = states[button.ordinal]
        states[button.ordinal] = when {
            !focused -> State.WAIT_RELEASE
            !input.active -> State.UP  // a sleeping controller wakes with the press, which counts
            !input.secondary -> State.UP
            before == State.UP -> State.DOWN
            else -> before
        }
        return focused && input.active && !input.secondary && before == State.DOWN
    }
}

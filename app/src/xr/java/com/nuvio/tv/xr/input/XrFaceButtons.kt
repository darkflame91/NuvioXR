package com.nuvio.tv.xr.input

import com.nuvio.xr.runtime.input.ActiveHand.Hand
import com.nuvio.xr.runtime.input.ControllerFrame

/**
 * P6.6: the A/B/X/Y presses of both controllers in the theater, per hand, from the OpenXR actions. B or Y released = BACK
 * ([Output.backs]), whatever the other controller does (asleep, missing, on the table), wherever the ray points and
 * whether or not there is a controls panel; only losing focus or that
 * controller itself (OH3: off, or put down for bare hands) ends a press without BACK. [Output.pressed] is for the log.
 * A button already held when the theater (or its focus) starts counts only after it was released. Pure (JVM-tested),
 * render thread.
 */
class XrFaceButtons {
    enum class Button(val hand: Hand, val isBack: Boolean) {
        X(Hand.LEFT, false),
        Y(Hand.LEFT, true),
        A(Hand.RIGHT, false),
        B(Hand.RIGHT, true),
    }

    data class Output(val pressed: List<Button>, val backs: List<Button>) {
        companion object {
            val NONE = Output(emptyList(), emptyList())
        }
    }

    private enum class State { WAIT_RELEASE, UP, DOWN }

    private val states = Array(BUTTONS.size) { State.WAIT_RELEASE }

    fun update(frame: ControllerFrame, focused: Boolean): Output {
        if (!focused) {
            states.fill(State.WAIT_RELEASE)
            return Output.NONE
        }
        var pressed: MutableList<Button>? = null
        var backs: MutableList<Button>? = null
        for (i in BUTTONS.indices) {
            val button = BUTTONS[i]
            val input = if (button.hand == Hand.LEFT) frame.left else frame.right
            if (!input.active) {
                states[i] = State.UP  // a sleeping controller wakes with the press, which counts
                continue
            }
            val held = if (button.isBack) input.secondary else input.primary
            when {
                held && states[i] == State.UP -> {
                    states[i] = State.DOWN
                    pressed = (pressed ?: ArrayList(1)).apply { add(button) }
                }
                !held -> {
                    if (button.isBack && states[i] == State.DOWN) backs = (backs ?: ArrayList(1)).apply { add(button) }
                    states[i] = State.UP
                }
            }
        }
        return if (pressed == null && backs == null) Output.NONE else Output(pressed.orEmpty(), backs.orEmpty())
    }

    private companion object {
        val BUTTONS = Button.entries
    }
}

package com.nuvio.tv.xr.input

import com.nuvio.tv.xr.input.XrFaceButtons.Button
import com.nuvio.tv.xr.input.XrFaceButtons.Output
import com.nuvio.xr.runtime.input.ActiveHand.Hand
import com.nuvio.xr.runtime.input.ControllerFrame
import com.nuvio.xr.runtime.input.HandInput
import com.nuvio.xr.runtime.math.Pose
import kotlin.test.Test
import kotlin.test.assertEquals

class XrFaceButtonsTest {
    private val asleep = HandInput.NONE

    private fun hand(primary: Boolean = false, secondary: Boolean = false, tracked: Boolean = true) =
        HandInput(active = true, poseValid = tracked, aim = Pose.IDENTITY, trigger = 0f, primary = primary, secondary = secondary)

    private fun XrFaceButtons.step(left: HandInput = asleep, right: HandInput = asleep, focused: Boolean = true) =
        update(ControllerFrame(left, right), focused)

    @Test
    fun `B is back on release with the left controller missing`() {
        val b = XrFaceButtons()
        assertEquals(Output.NONE, b.step(right = hand()))
        assertEquals(Output(listOf(Button.B), emptyList()), b.step(right = hand(secondary = true)))
        assertEquals(Output.NONE, b.step(right = hand(secondary = true)), "held")
        assertEquals(Output(emptyList(), listOf(Button.B)), b.step(right = hand()))
        assertEquals(Hand.RIGHT, Button.B.hand)
        assertEquals(Output.NONE, b.step(right = hand()), "once per press")
    }

    @Test
    fun `B works while the left controller is the tracked one`() {
        val b = XrFaceButtons()
        val table = hand()
        b.step(left = table, right = hand(tracked = false))
        b.step(left = table, right = hand(secondary = true, tracked = false))
        assertEquals(listOf(Button.B), b.step(left = table, right = hand(tracked = false)).backs)
    }

    @Test
    fun `Y is back and names the left hand`() {
        val b = XrFaceButtons()
        b.step()
        assertEquals(listOf(Button.Y), b.step(left = hand(secondary = true)).pressed)
        assertEquals(listOf(Button.Y), b.step(left = hand()).backs)
        assertEquals(Hand.LEFT, Button.Y.hand)
    }

    @Test
    fun `A and X are only reported`() {
        val b = XrFaceButtons()
        b.step()
        assertEquals(Output(listOf(Button.X, Button.A), emptyList()), b.step(hand(primary = true), hand(primary = true)))
        assertEquals(Output.NONE, b.step(hand(), hand()))
    }

    @Test
    fun `losing focus ends a press without back, also when it is still held afterwards`() {
        val b = XrFaceButtons()
        b.step(right = hand())
        b.step(right = hand(secondary = true))
        assertEquals(Output.NONE, b.step(focused = false))
        assertEquals(Output.NONE, b.step(right = hand(secondary = true)), "still held")
        assertEquals(Output.NONE, b.step(right = hand()))
        b.step(right = hand(secondary = true))
        assertEquals(listOf(Button.B), b.step(right = hand()).backs, "the next press counts")
    }

    @Test
    fun `a button held when the theater opens is ignored until released`() {
        val b = XrFaceButtons()
        assertEquals(Output.NONE, b.step(right = hand(secondary = true)))
        assertEquals(Output.NONE, b.step(right = hand()))
    }

    @Test
    fun `a controller put down with B held is no BACK`() {
        val b = XrFaceButtons()
        b.step(right = hand())
        b.step(right = hand(secondary = true))
        assertEquals(Output.NONE, b.step())
        assertEquals(Output.NONE, b.step(right = hand()))
    }
}

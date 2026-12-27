package com.nuvio.tv.xr.player

import com.nuvio.tv.xr.player.XrWindowReturn.Step
import kotlin.test.Test
import kotlin.test.assertEquals

/** The 2D window's way back after the theater, when the headset's shell keeps it hidden. */
class XrWindowReturnTest {

    /** Steps until DONE, for a window that is up at the checks (from 1) for which [up] holds. */
    private fun run(up: (check: Int, shownAgain: Int) -> Boolean): List<Pair<Int, Step>> {
        val watch = XrWindowReturn()
        val out = ArrayList<Pair<Int, Step>>()
        var shownAgain = 0
        for (check in 1..100) {
            val step = watch.onCheck(up(check, shownAgain))
            if (step == Step.SHOW_AGAIN) shownAgain++
            if (step != Step.WAIT) out += check to step
            if (step == Step.DONE) return out
        }
        error("never done")
    }

    @Test
    fun `a window that comes back by itself is left alone`() {
        // Up for a moment, hidden while the shell loads its home, up again after 1.5 s.
        assertEquals(listOf(6 to Step.DONE), run { check, _ -> check == 1 || check >= 4 })
    }

    @Test
    fun `a window that stays hidden is shown again once`() {
        assertEquals(listOf(6 to Step.SHOW_AGAIN, 9 to Step.DONE), run { _, shownAgain -> shownAgain == 1 })
    }

    @Test
    fun `it gives up after the second try`() {
        assertEquals(listOf(6 to Step.SHOW_AGAIN, 12 to Step.SHOW_AGAIN, 18 to Step.DONE), run { _, _ -> false })
    }

    @Test
    fun `a viewer who goes elsewhere after the window came back is not called back`() {
        assertEquals(listOf(3 to Step.DONE), run { check, _ -> check <= 3 })
    }

    @Test
    fun `a window just coming up at the deadline is not started again`() {
        assertEquals(listOf(8 to Step.DONE), run { check, _ -> check >= 6 })
    }
}

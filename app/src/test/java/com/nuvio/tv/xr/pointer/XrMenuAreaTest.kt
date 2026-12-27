package com.nuvio.tv.xr.pointer

import com.nuvio.tv.xr.pointer.XrTapClassifier.Decision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P6.8c: a click beside an open menu closes it, one on it does not. Window 960 x 540, sizes of upstream's menus. */
class XrMenuAreaTest {
    private fun inside(parts: List<XrBounds>, x: Float, y: Float) = XrMenuArea.inside(parts, x, y, 960f, 540f, 24f)

    /** The audio menu: a title, two columns, at the bottom left. */
    private val audio = listOf(
        XrBounds(44f, 200f, 130f, 236f), XrBounds(44f, 244f, 488f, 300f), XrBounds(44f, 304f, 488f, 460f),
        XrBounds(500f, 244f, 600f, 270f), XrBounds(660f, 244f, 712f, 280f), XrBounds(716f, 244f, 768f, 280f),
    )

    @Test
    fun `beside the menu is outside, its items, gaps and edges are not`() {
        for ((x, y) in listOf(400f to 100f, 900f to 400f, 850f to 40f)) assertFalse(inside(audio, x, y), "$x,$y")
        assertTrue(inside(audio, 300f, 400f), "an item")
        assertTrue(inside(audio, 630f, 262f), "between a label and its buttons")
        assertTrue(inside(audio, 494f, 420f), "between the columns")
        assertTrue(inside(audio, 300f, 215f), "beside the title")
        assertTrue(inside(audio, 30f, 470f), "just over the edge: a bad aim must not close it")
    }

    @Test
    fun `a clock in the corner is not part of the menu, and a page-sized container says nothing`() {
        val parts = audio + XrBounds(880f, 20f, 940f, 50f) + XrBounds(0f, 0f, 960f, 540f)
        assertFalse(inside(parts, 850f, 150f))
        assertFalse(inside(parts, 500f, 60f))
    }

    @Test
    fun `all of a side panel is the menu, also where it is empty`() {
        val panel = XrBounds(440f, 0f, 960f, 540f)
        assertTrue(XrMenuArea.isSidePanel(panel, 960f, 540f))
        assertFalse(XrMenuArea.isSidePanel(XrBounds(0f, 0f, 960f, 540f), 960f, 540f), "the page")
        assertFalse(XrMenuArea.isSidePanel(XrBounds(44f, 28f, 768f, 476f), 960f, 540f), "the audio menu's column, empty at the top")
        val parts = listOf(XrBounds(464f, 24f, 640f, 60f), panel)
        assertTrue(inside(parts, 700f, 400f))
        assertFalse(inside(parts, 200f, 300f))
    }

    @Test
    fun `the style panel is the menu between its cards too`() {
        val bold = XrBounds(150f, 170f, 194f, 239f)
        assertFalse(inside(listOf(bold), 300f, 200f))
        val parts = listOf(bold, XrMenuArea.stylePanel(960f, 1f))
        assertTrue(inside(parts, 300f, 200f))
        assertTrue(inside(parts, 480f, 325f))
        assertFalse(inside(parts, 480f, 420f))
        assertFalse(inside(parts, 40f, 100f))
    }

    @Test
    fun `nothing shown is nothing hit`() {
        assertFalse(inside(emptyList(), 100f, 100f))
        assertFalse(inside(listOf(XrBounds(100f, 100f, 100f, 100f)), 100f, 100f))
    }

    /** Only a tap is ever looked at: a slider or list dragged off the menu ends as a drag. */
    @Test
    fun `a drag that ends beside the menu is no click`() {
        val c = XrTapClassifier(touchSlopPx = 8f, longPressTimeoutMs = 400)
        assertEquals(Decision.HOLD, c.onEvent(XrPointerAction.DOWN, 300f, 400f, 0))
        assertEquals(Decision.START_PASS_THROUGH, c.onEvent(XrPointerAction.MOVE, 500f, 100f, 50))
        assertEquals(Decision.PASS_THROUGH, c.onEvent(XrPointerAction.MOVE, 900f, 50f, 80))
        assertEquals(Decision.PASS_THROUGH, c.onEvent(XrPointerAction.UP, 900f, 50f, 100))
        // A click beside it is one, however long it is held.
        c.onEvent(XrPointerAction.DOWN, 900f, 50f, 200)
        assertEquals(Decision.TAP, c.onEvent(XrPointerAction.UP, 902f, 51f, 900))
    }
}

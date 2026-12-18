package com.nuvio.tv.xr.pointer

import com.nuvio.tv.xr.pointer.XrKeyLongPress.Action
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** P1.4f: trigger hold = long OK press when the touch long click does not handle it. */
class XrKeyLongPressTest {

    private class Node(val name: String, val traits: XrNodeTraits)

    private fun resolve(vararg path: Node) =
        XrKeyLongPress.resolve(path.toList()) { it.traits }?.let { it.longClick?.name to it.keyHold?.name }

    private val root = Node("root", XrNodeTraits())
    private val row = Node("row", XrNodeTraits())

    /** TV Material surface / LightweightCard: OnClick + an OnLongClick that may return false, focusable. */
    private val card = Node("card", XrNodeTraits(hasClick = true, hasLongClick = true, canRequestFocus = true))

    @Test
    fun `a TV clickable offers its long click and a key hold on itself`() {
        assertEquals("card" to "card", resolve(root, row, card))
        // The deepest node under the pointer is usually the text/image inside the card.
        assertEquals("card" to "card", resolve(root, row, card, Node("poster", XrNodeTraits())))
    }

    @Test
    fun `key hold needs an enabled clickable that is focusable at or below it`() {
        val disabled = Node("disabled", card.traits.copy(isDisabled = true))
        assertNull(resolve(root, disabled))
        // Not focusable itself: a focusable ancestor's key handler must not get the key.
        val focusableRow = Node("row", XrNodeTraits(canRequestFocus = true))
        val plainClick = Node("click", XrNodeTraits(hasClick = true))
        assertNull(resolve(root, focusableRow, plainClick))
        // A focusable child of the clickable takes it.
        val inner = Node("inner", XrNodeTraits(canRequestFocus = true))
        assertEquals(null to "inner", resolve(root, plainClick, inner))
    }

    @Test
    fun `pointer-aware nodes and empty space get nothing`() {
        val seekBar = Node("seek", XrNodeTraits(canRequestFocus = true, pointerPassthrough = true))
        assertNull(resolve(root, card, seekBar))
        assertNull(resolve(root, row))
        assertNull(XrKeyLongPress.resolve(emptyList<Node>()) { it.traits })
    }

    @Test
    fun `a long-click-only node keeps its long click and the clickable around it gets the key hold`() {
        val badge = Node("badge", XrNodeTraits(hasLongClick = true))
        assertEquals("badge" to "card", resolve(root, card.copyAs("card", hasLongClick = false), badge))
    }

    @Test
    fun `a handled long click is all, otherwise the key hold, otherwise the gesture stays a tap`() {
        // Real touch long click (TV Surface with onLongClick): act once, no key.
        assertEquals(Action.DONE, XrKeyLongPress.afterLongClick(true, hasKeyHoldTarget = true, windowFocused = true))
        assertEquals(Action.DONE, XrKeyLongPress.afterLongClick(true, hasKeyHoldTarget = false, windowFocused = false))
        // OnLongClick returned false (key-only long press upstream) or there was none: hold the select key.
        assertEquals(Action.KEY_HOLD, XrKeyLongPress.afterLongClick(false, hasKeyHoldTarget = true, windowFocused = true))
        assertEquals(Action.KEY_HOLD, XrKeyLongPress.afterLongClick(null, hasKeyHoldTarget = true, windowFocused = true))
        // No key target, or keys would not reach this window: the release is still a tap.
        assertEquals(Action.KEEP_PENDING, XrKeyLongPress.afterLongClick(false, hasKeyHoldTarget = false, windowFocused = true))
        assertEquals(Action.KEEP_PENDING, XrKeyLongPress.afterLongClick(false, hasKeyHoldTarget = true, windowFocused = false))
        assertEquals(Action.KEEP_PENDING, XrKeyLongPress.afterLongClick(null, hasKeyHoldTarget = false, windowFocused = true))
    }

    private fun Node.copyAs(name: String, hasLongClick: Boolean) = Node(name, traits.copy(hasLongClick = hasLongClick))
}

package com.nuvio.tv.xr.pointer

import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrFocusSelectTest {

    private val button = XrNodeTraits(hasClick = true, canRequestFocus = true, isFocused = true)
    private val seekBar = XrNodeTraits(canRequestFocus = true, isFocused = true, pointerPassthrough = true)
    private val container = XrNodeTraits(canRequestFocus = true, isFocused = true)

    @Test
    fun `navigation keys arm, select keys keep, other keys disarm`() {
        for (k in listOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        )) assertEquals(true, XrFocusSelect.keyArmsFocusSelect(k), "key $k")
        for (k in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            assertNull(XrFocusSelect.keyArmsFocusSelect(k), "key $k")
        }
        for (k in listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MENU)) {
            assertEquals(false, XrFocusSelect.keyArmsFocusSelect(k), "key $k")
        }
    }

    @Test
    fun `armed tap with a focused control selects it`() {
        assertEquals(XrFocusSelect.Route.SELECT_FOCUSED, XrFocusSelect.route(true, true, button))
        assertEquals(XrFocusSelect.Route.SELECT_FOCUSED, XrFocusSelect.route(true, true, seekBar))
        // A disabled clickable still takes the select (it does nothing, like DPAD_CENTER on it).
        assertEquals(XrFocusSelect.Route.SELECT_FOCUSED, XrFocusSelect.route(true, true, button.copy(isDisabled = true)))
    }

    @Test
    fun `not armed taps at the pointer`() {
        assertEquals(XrFocusSelect.Route.AT_POINTER, XrFocusSelect.route(false, true, button))
    }

    @Test
    fun `no focus, no window focus or a plain focused container fall back to the pointer`() {
        assertEquals(XrFocusSelect.Route.AT_POINTER, XrFocusSelect.route(true, true, null))
        assertEquals(XrFocusSelect.Route.AT_POINTER, XrFocusSelect.route(true, false, button))
        assertEquals(XrFocusSelect.Route.AT_POINTER, XrFocusSelect.route(true, true, container))
    }

    @Test
    fun `selectable means clickable or pointer-aware`() {
        assertTrue(XrFocusSelect.isSelectable(button))
        assertTrue(XrFocusSelect.isSelectable(seekBar))
        assertFalse(XrFocusSelect.isSelectable(container))
        assertFalse(XrFocusSelect.isSelectable(XrNodeTraits(hasLongClick = true)))
    }

    private class N(val name: String, val focused: Boolean = false, vararg kids: N) {
        val children = kids.toList()
    }

    private fun find(root: N) = XrFocusSelect.findFocused(root, { it.children }, { it.focused })?.name

    @Test
    fun `findFocused finds a deep focused node`() {
        val tree = N("root", false, N("a", false, N("a1")), N("b", false, N("b1"), N("b2", true)))
        assertEquals("b2", find(tree))
    }

    @Test
    fun `findFocused returns null when nothing is focused`() {
        assertNull(find(N("root", false, N("a"), N("b", false, N("b1")))))
    }

    @Test
    fun `findFocused prefers the deepest focused node`() {
        assertEquals("inner", find(N("root", true, N("outer", true, N("inner", true)))))
        assertEquals("root", find(N("root", true, N("a"))))
    }
}

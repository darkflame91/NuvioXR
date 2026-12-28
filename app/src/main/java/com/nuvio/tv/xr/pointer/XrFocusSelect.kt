package com.nuvio.tv.xr.pointer

import android.view.KeyEvent

/**
 * "Focus navigation, then the trigger selects". Pure and Android-free; the adapter is XrTapLayer in XrPointerInput.kt.
 *
 * While a key anchor armed by focus navigation is active ([XrHoverFocusPolicy.tapSelectsFocus]: the pointer has not
 * moved 48 dp since the last D-pad press), a tap or a long press acts on the focused node as a DPAD_CENTER press would,
 * instead of on the node under the pointer.
 *
 * Quest sticks scroll in the 2D window and send no D-pad keys, so there this never arms. It is for real D-pad / arrow
 * keys (Bluetooth gamepad or keyboard, other headsets, the emulator) and the immersive stick → D-pad mapping. A
 * stick/wheel scroll disarms it ([XrHoverFocusPolicy.onScroll]).
 */
object XrFocusSelect {

    /**
     * Whether a key press (after the A/X/B/Y remap) arms tap-selects-focus: true for D-pad directions (focus
     * moved by keys, so the focus is where the user is looking), null for select keys (focus stays, keep the
     * current arming), false for everything else (back, media keys, …: the next tap aims with the pointer).
     */
    fun keyArmsFocusSelect(keyCode: Int): Boolean? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT -> true
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> null
        else -> false
    }

    /** Where a tap or long press goes. */
    enum class Route {
        /** Press DPAD_CENTER on the current focus (a tap = press and release; a long press = held select). */
        SELECT_FOCUSED,

        /** The normal tap layer: act on the node under the pointer. */
        AT_POINTER,
    }

    /**
     * [armed]: [XrHoverFocusPolicy.tapSelectsFocus] at the gesture's DOWN. [windowFocused]: the tapped window
     * has window focus (keys reach it). [focused]: traits of the focused semantics node in that window, or
     * null if none. Only a focused control the user could select counts (clickable, even if disabled, or
     * pointer-aware like the seek bar); a focused plain container (e.g. the player surface while the controls
     * are hidden) keeps the normal tap, so a tap on the video still toggles the controls.
     */
    fun route(armed: Boolean, windowFocused: Boolean, focused: XrNodeTraits?): Route =
        if (armed && windowFocused && focused != null && isSelectable(focused)) Route.SELECT_FOCUSED else Route.AT_POINTER

    fun isSelectable(t: XrNodeTraits): Boolean = t.hasClick || t.pointerPassthrough

    /**
     * The deepest node under [root] (inclusive) for which [isFocused] holds, searching children in order,
     * or null. Normally only one node of a tree is focused.
     */
    fun <N> findFocused(root: N, children: (N) -> List<N>, isFocused: (N) -> Boolean): N? {
        for (child in children(root)) {
            findFocused(child, children, isFocused)?.let { return it }
        }
        return if (isFocused(root)) root else null
    }
}

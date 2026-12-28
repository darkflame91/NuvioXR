package com.nuvio.tv.xr.pointer

/**
 * "Trigger hold = long OK press". Pure and Android-free; the adapter is XrTapLayer.onLongPressTimeout in
 * XrPointerInput.kt.
 *
 * Upstream opens most long-press menus from the *key* path only (`LongPressKeyTracker` reacts to a held
 * DPAD_CENTER/ENTER); the OnLongClick semantics action exists but returns false.
 *
 * So a touch long press first runs OnLongClick ([XrPointerHitTest.resolveLongClick]); if that reports handled, that is
 * all. Otherwise the clickable under the pointer is focused and gets a held DPAD_CENTER (DOWN, DOWN repeat 1 with
 * FLAG_LONG_PRESS, UP when the trigger is released). The touch gesture is consumed. A clickable without long-press
 * handling then clicks on the key's UP, as on a TV.
 */
object XrKeyLongPress {

    /**
     * What a long press on one hit path can act on: [longClick] is the OnLongClick node (may be null), [keyHold]
     * the node to focus and hold DPAD_CENTER on (may be null).
     */
    data class Target<N>(val longClick: N?, val keyHold: N?)

    /**
     * Resolves [path] (root first, as from [XrPointerHitTest.hitPath]); null when neither applies. The key-hold
     * node is the focusable node at or below the tap target (the deepest clickable or pointer-aware node, as in
     * [XrPointerHitTest.resolveTap]) when that target is an enabled clickable. Never a focusable ancestor of it
     * (a container's key handler would get the key), never a pointer-aware node (the seek bar handles touch).
     */
    fun <N> resolve(path: List<N>, traits: (N) -> XrNodeTraits): Target<N>? {
        val longClick = XrPointerHitTest.resolveLongClick(path, traits)
        val keyHold = keyHoldTarget(path, traits)
        return if (longClick == null && keyHold == null) null else Target(longClick, keyHold)
    }

    /** What the tap layer does once the long click (if any) ran. */
    enum class Action {
        /** The OnLongClick action handled it: consume the gesture. */
        DONE,

        /** Focus [Target.keyHold] and hold DPAD_CENTER on it until the gesture ends; consume the gesture. */
        KEY_HOLD,

        /** Nothing handled it: keep the gesture pending, so its release is still a tap (slow click). */
        KEEP_PENDING,
    }

    /**
     * [longClickHandled]: the OnLongClick action's result, null when there was none. [hasKeyHoldTarget]:
     * [Target.keyHold] is set. [windowFocused]: the window has window focus, so a key sent to it is one the
     * user could have pressed.
     */
    fun afterLongClick(longClickHandled: Boolean?, hasKeyHoldTarget: Boolean, windowFocused: Boolean): Action =
        when {
            longClickHandled == true -> Action.DONE
            hasKeyHoldTarget && windowFocused -> Action.KEY_HOLD
            else -> Action.KEEP_PENDING
        }

    private fun <N> keyHoldTarget(path: List<N>, traits: (N) -> XrNodeTraits): N? {
        for (i in path.indices.reversed()) {
            val t = traits(path[i])
            if (t.pointerPassthrough) return null
            if (t.hasClick) {
                if (t.isDisabled) return null
                for (j in i until path.size) {
                    if (traits(path[j]).canRequestFocus) return path[j]
                }
                return null
            }
        }
        return null
    }
}

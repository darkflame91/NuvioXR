package com.nuvio.tv.xr.pointer

/**
 * NuvioXR "trigger hold = long OK press" (task P1.4f, notes:ARCHITECTURE §5). Pure and Android-free so the
 * rules are unit-tested on the JVM; the adapter is XrTapLayer.onLongPressTimeout in XrPointerInput.kt.
 *
 * Problem (device report 2026-12-18 session 2b, finding L1): upstream opens most long-press menus from the
 * *key* path only: `LongPressKeyTracker` in an `onPreviewKeyEvent` of a focused card or button reacts to a held
 * DPAD_CENTER/ENTER (repeat > 0, FLAG_LONG_PRESS or held past the long-press timeout). Their semantics still
 * expose an OnLongClick action, but it returns false (TV Material `tvClickable` with `onLongClick = null`,
 * `LightweightCard`'s `onLongClick { false }`), so the tap layer's touch long click did nothing there.
 *
 * Rule: a touch long press first runs the OnLongClick action as before ([XrPointerHitTest.resolveLongClick]).
 * If it reports handled, that is all (items with a real touch long click act once). Otherwise the enabled
 * clickable under the pointer is focused and gets a held DPAD_CENTER (DOWN, DOWN repeat 1 with FLAG_LONG_PRESS,
 * UP when the trigger is released), so upstream's key long-press handlers decide what a hold does, as on a TV.
 * The touch gesture is consumed: its release never clicks as well. A clickable without any long-press handling
 * then clicks when the key goes up (TV Material and `LightweightCard` click on the select key's UP), which is
 * what a long OK press does on a TV.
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

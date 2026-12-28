package com.nuvio.tv.xr.pointer

import kotlin.math.abs

/*
 * Hover → focus rules. Pure and Android-free; XrPointerInput.kt feeds them from hover/touch/key events and Compose
 * semantics.
 *
 * Content can move under a still pointer (stick scrolls, card expansion, data reloads, a tap's focus scroll), and a
 * laser jitters: without rules, focus would jump to whatever slides under the pointer and be pulled back after every
 * D-pad move. That a hover focus itself scrolls nothing is [XrHoverScrollGuard]'s part.
 */

/**
 * Decides when a hovering pointer may move focus.
 * 1. **Intentional movement after a focus change.** After hover or a tap moved focus, the next hover focus needs the
 *    pointer to move [slopPx] from there, or [intentPx] once the content under it moved (`anchorContentMoved`, sticky
 *    until the next anchor).
 * 2. **Keys and scrolls win.** After any key, hover focus is suppressed until the pointer is [intentPx] away from where
 *    it was; if that was unknown, the first hover after the key becomes the anchor. A stick/wheel scroll ([onScroll])
 *    anchors the same way.
 * 3. **Dwell.** The pointer has to stay over the same target for [dwellMs] before focus moves. Production uses
 *    [DWELL_MS] = 0: rule 1's slop already stops flicker on a border between two targets.
 * Moving [intentPx] away from an anchor releases it. The adapter filters out partly visible targets ([isFullyVisible]).
 */
class XrHoverFocusPolicy(
    private val slopPx: Float,
    private val intentPx: Float,
    private val dwellMs: Long,
) {
    private enum class AnchorKind { NONE, FOCUS, KEY }

    private var anchorKind = AnchorKind.NONE
    private var anchorX = 0f
    private var anchorY = 0f
    private var anchorPending = false
    private var contentMoved = false
    private var movedPastSlop = false
    /** The current key anchor arms tap-selects-focus (only read while [isKeyAnchored]). */
    private var keySelectsFocus = false

    private var candidateKey: Any? = null
    private var candidateSinceMs = 0L

    /** Last known pointer position in this window, or null after it left. */
    var pointerX: Float = 0f
        private set
    var pointerY: Float = 0f
        private set
    var pointerKnown: Boolean = false
        private set

    /** When the adapter should call [onHover] again at the last position if no hover event comes (null = nothing pending). */
    val dwellDeadlineMs: Long?
        get() = if (candidateKey != null) candidateSinceMs + dwellMs else null

    /**
     * A hover at ([x], [y]). [anchorContentMoved]: whether the node focused at the current anchor has moved
     * since (ignored for key anchors). [resolve] gives the target under the pointer (already filtered: not
     * focused yet, fully visible), called only when the movement gates are open; [keyOf] identifies it
     * across events. Returns the target to focus now, or null; after focusing it the adapter calls
     * [onPointerFocus].
     */
    fun <T : Any> onHover(
        x: Float,
        y: Float,
        nowMs: Long,
        anchorContentMoved: Boolean,
        resolve: () -> T?,
        keyOf: (T) -> Any = { it },
    ): T? {
        pointerX = x
        pointerY = y
        pointerKnown = true
        if (anchorPending) {
            anchorPending = false
            setAnchor(x, y, AnchorKind.KEY)
            return null
        }
        if (anchorContentMoved && anchorKind == AnchorKind.FOCUS) contentMoved = true
        if (!gateOpen(x, y)) {
            clearCandidate()
            return null
        }
        val target = resolve()
        if (target == null) {
            clearCandidate()
            return null
        }
        val key = keyOf(target)
        if (key != candidateKey) {
            candidateKey = key
            candidateSinceMs = nowMs
            if (dwellMs > 0L) return null
        }
        if (nowMs - candidateSinceMs < dwellMs) return null
        clearCandidate()
        return target
    }

    /** Hover or a tap just focused something with the pointer at ([x], [y]). */
    fun onPointerFocus(x: Float, y: Float) {
        pointerX = x
        pointerY = y
        pointerKnown = true
        anchorPending = false
        setAnchor(x, y, AnchorKind.FOCUS)
    }

    /** A touch gesture (tap, drag, long press) ended at ([x], [y]) without a pointer focus of its own. */
    fun onGestureEnd(x: Float, y: Float) = onPointerFocus(x, y)

    /** A touch gesture started: no dwell runs underneath it. */
    fun onGestureStart() = clearCandidate()

    /**
     * Any key input: hover must not take focus back until the pointer clearly moves. [selectsFocus] (see
     * [XrFocusSelect.keyArmsFocusSelect]): whether this key arms "a tap near the anchor selects the focused node"
     * ([tapSelectsFocus]); true for focus navigation, false for other keys, null keeps what the active key anchor had
     * (a select key leaves focus where it is).
     */
    fun onKey(selectsFocus: Boolean? = false) {
        val armed = selectsFocus ?: (keySelectsFocus && isKeyAnchored())
        clearCandidate()
        if (pointerKnown) {
            anchorPending = false
            setAnchor(pointerX, pointerY, AnchorKind.KEY)
        } else {
            anchorPending = true
        }
        keySelectsFocus = armed
    }

    /**
     * A stick or wheel scroll event with the pointer at ([x], [y]) (scroll events carry the pointer position). The
     * content under the pointer is moving, so hover must not focus there (a focus would bring-into-view and pull the
     * list back): anchor like a key at ([x], [y]), so hover stays off until the pointer moves [intentPx] from where the
     * last scroll event saw it. A scroll never arms tap-selects-focus and disarms it (the focused node may have
     * scrolled away; the next tap aims with the pointer).
     */
    fun onScroll(x: Float, y: Float) {
        pointerX = x
        pointerY = y
        pointerKnown = true
        anchorPending = false
        setAnchor(x, y, AnchorKind.KEY)
        keySelectsFocus = false
    }

    /** The window lost window focus (a dialog opened): taps no longer select the focus; the anchor stays. */
    fun disarmFocusSelect() {
        keySelectsFocus = false
    }

    /** Whether a key anchor is active: the last input was a key and the pointer has not moved [intentPx] since. */
    fun isKeyAnchored(): Boolean = anchorPending || anchorKind == AnchorKind.KEY

    /**
     * Whether a tap (touch DOWN) at ([x], [y]) should select the focused node instead of the node under the pointer:
     * the active key anchor came from focus navigation ([onKey] with `selectsFocus`) and ([x], [y]) is less than
     * [intentPx] from it (hover events may not have reported the latest move). With the pointer position unknown at the
     * key (anchor still pending), any tap counts.
     */
    fun tapSelectsFocus(x: Float, y: Float): Boolean {
        if (!keySelectsFocus || !isKeyAnchored()) return false
        if (anchorPending) return true
        val dx = x - anchorX
        val dy = y - anchorY
        return dx * dx + dy * dy < intentPx * intentPx
    }

    /** The pointer left the window. Anchors stay: re-entering near one is still not an intentional move. */
    fun onExit() {
        pointerKnown = false
        clearCandidate()
    }

    private fun setAnchor(x: Float, y: Float, kind: AnchorKind) {
        anchorKind = kind
        anchorX = x
        anchorY = y
        contentMoved = false
        movedPastSlop = false
        clearCandidate()
    }

    private fun gateOpen(x: Float, y: Float): Boolean {
        if (anchorKind == AnchorKind.NONE) return true
        val dx = x - anchorX
        val dy = y - anchorY
        val d2 = dx * dx + dy * dy
        if (d2 >= intentPx * intentPx) {
            anchorKind = AnchorKind.NONE
            return true
        }
        if (anchorKind == AnchorKind.KEY || contentMoved) return false
        if (d2 >= slopPx * slopPx) movedPastSlop = true
        return movedPastSlop
    }

    private fun clearCandidate() {
        candidateKey = null
    }

    companion object {
        /**
         * Pointer travel (dp) that counts as intentional after a key or a content move: one Material touch target,
         * so it's a deliberate move to a neighbouring row/card, and ~10x the laser tremor seen on Quest
         * (a few px at the 2D window's ~1.5 density).
         */
        const val INTENT_DP = 48f

        /**
         * Dwell (ms) over one target before hover focuses it. 0: a delay is noticeable, hover focus does not scroll
         * (XrHoverScrollGuard), and border jitter is stopped by the slop of rule 1.
         */
        const val DWELL_MS = 0L

        /** Tolerance (dp) for [isFullyVisible] and [centerMoved]: rounding and sub-pixel scroll offsets. */
        const val TOLERANCE_DP = 2f

        /**
         * True if nothing of the node is clipped away: [clipped] (its bounds clipped by every clipping ancestor,
         * i.e. the viewport of a scrolling list) still covers [full] (the same bounds unclipped) within
         * [tolerancePx] on every edge. A zero-size node is not visible.
         */
        fun isFullyVisible(clipped: XrBounds, full: XrBounds, tolerancePx: Float): Boolean {
            if (full.right <= full.left || full.bottom <= full.top) return false
            if (clipped.right <= clipped.left || clipped.bottom <= clipped.top) return false
            return clipped.left <= full.left + tolerancePx &&
                clipped.top <= full.top + tolerancePx &&
                clipped.right >= full.right - tolerancePx &&
                clipped.bottom >= full.bottom - tolerancePx
        }

        /**
         * Whether a node moved between two measurements of its unclipped bounds. Compares centers, so a focus
         * scale around the center (cards grow 2 % when focused) is not a move, a scroll is.
         */
        fun centerMoved(before: XrBounds, after: XrBounds, tolerancePx: Float): Boolean {
            val dx = (after.left + after.right) / 2f - (before.left + before.right) / 2f
            val dy = (after.top + after.bottom) / 2f - (before.top + before.bottom) / 2f
            return abs(dx) > tolerancePx || abs(dy) > tolerancePx
        }
    }
}

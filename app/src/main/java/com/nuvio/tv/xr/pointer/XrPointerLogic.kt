package com.nuvio.tv.xr.pointer

import kotlin.math.roundToLong

/*
 * NuvioXR tap layer (task P1.2, notes:ARCHITECTURE §5): the pure decision logic, free of Android
 * types so it is unit-tested on the JVM (app/src/test/java/com/nuvio/tv/xr/pointer). The Android side
 * (window callbacks, Compose semantics) is in XrPointerInput.kt; the seek-bar modifier is in
 * XrSeekBarPointer.kt.
 */

/** Pointer actions the tap layer distinguishes (mapped from `MotionEvent` actions by the adapter). */
enum class XrPointerAction { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL, OTHER }

/**
 * Splits one touch gesture into "tap", "long press" or "drag" without delivering anything to the
 * view tree until it knows which one it is:
 *
 * - DOWN is held back ([Decision.HOLD]).
 * - Moving further than [touchSlopPx] from the DOWN position (or a second pointer) makes it a drag:
 *   the adapter delivers the held DOWN and then every following event ([Decision.START_PASS_THROUGH],
 *   then [Decision.PASS_THROUGH]), so lists scroll natively.
 * - UP while still within the slop is a tap at the DOWN position ([Decision.TAP]); the adapter
 *   resolves it against the semantics tree (click, or replay to the view tree if nothing is clickable).
 * - Holding still past [longPressTimeoutMs] lets the adapter try a long click ([isLongPressDue]);
 *   if one ran it calls [consume] and the rest of the gesture is swallowed. If there was nothing to
 *   long-click the gesture stays pending, so a slow click still ends as a tap.
 *
 * Events outside a held gesture pass through unchanged.
 */
class XrTapClassifier(
    private val touchSlopPx: Float,
    private val longPressTimeoutMs: Long,
) {
    enum class State { IDLE, PENDING, PASS_THROUGH, CONSUMED }

    enum class Decision {
        /** Deliver this event to the view tree. */
        PASS_THROUGH,

        /** Keep this event back (gesture undecided). */
        HOLD,

        /** Deliver the held DOWN first, then this event; the rest of the gesture passes through. */
        START_PASS_THROUGH,

        /** The gesture is a tap at ([downX], [downY]); this event is the UP. */
        TAP,

        /** Drop this event (gesture consumed, or a held gesture cancelled before anything was delivered). */
        SWALLOW,
    }

    var state: State = State.IDLE
        private set
    var downX: Float = 0f
        private set
    var downY: Float = 0f
        private set
    var downTimeMs: Long = 0L
        private set

    fun onEvent(action: XrPointerAction, x: Float, y: Float, eventTimeMs: Long): Decision =
        when (action) {
            XrPointerAction.DOWN -> {
                // A new gesture always starts here, even if the previous one never saw its UP.
                state = State.PENDING
                downX = x
                downY = y
                downTimeMs = eventTimeMs
                Decision.HOLD
            }
            XrPointerAction.MOVE -> when (state) {
                State.PENDING ->
                    if (exceedsSlop(x, y)) {
                        state = State.PASS_THROUGH
                        Decision.START_PASS_THROUGH
                    } else {
                        Decision.HOLD
                    }
                State.CONSUMED -> Decision.SWALLOW
                State.PASS_THROUGH, State.IDLE -> Decision.PASS_THROUGH
            }
            XrPointerAction.POINTER_DOWN -> when (state) {
                // Multi-touch is never a tap: hand the whole gesture to the view tree.
                State.PENDING -> {
                    state = State.PASS_THROUGH
                    Decision.START_PASS_THROUGH
                }
                State.CONSUMED -> Decision.SWALLOW
                State.PASS_THROUGH, State.IDLE -> Decision.PASS_THROUGH
            }
            XrPointerAction.UP -> {
                val decision = when (state) {
                    State.PENDING -> Decision.TAP
                    State.CONSUMED -> Decision.SWALLOW
                    State.PASS_THROUGH, State.IDLE -> Decision.PASS_THROUGH
                }
                state = State.IDLE
                decision
            }
            XrPointerAction.CANCEL -> {
                val decision = when (state) {
                    // Nothing of this gesture reached the view tree, so there is nothing to cancel.
                    State.PENDING, State.CONSUMED -> Decision.SWALLOW
                    State.PASS_THROUGH, State.IDLE -> Decision.PASS_THROUGH
                }
                state = State.IDLE
                decision
            }
            XrPointerAction.POINTER_UP, XrPointerAction.OTHER -> when (state) {
                State.PENDING -> Decision.HOLD
                State.CONSUMED -> Decision.SWALLOW
                State.PASS_THROUGH, State.IDLE -> Decision.PASS_THROUGH
            }
        }

    /** True while the gesture is still undecided and has been held for at least the long-press timeout. */
    fun isLongPressDue(nowMs: Long): Boolean =
        state == State.PENDING && nowMs - downTimeMs >= longPressTimeoutMs

    /** The adapter handled the gesture itself (long click): swallow the rest of it. */
    fun consume() {
        if (state == State.PENDING) state = State.CONSUMED
    }

    /** Hand the current gesture to the view tree untouched (e.g. a non-primary mouse button). */
    fun passThrough() {
        state = State.PASS_THROUGH
    }

    private fun exceedsSlop(x: Float, y: Float): Boolean {
        val dx = x - downX
        val dy = y - downY
        return dx * dx + dy * dy > touchSlopPx * touchSlopPx
    }
}

/** Axis-aligned bounds in window pixels (right/bottom exclusive). */
data class XrBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom
}

/** What the tap layer needs to know about one semantics node. */
data class XrNodeTraits(
    val hasClick: Boolean = false,
    val hasLongClick: Boolean = false,
    val canRequestFocus: Boolean = false,
    val isFocused: Boolean = false,
    val isDisabled: Boolean = false,
    /** Set by components that handle pointer input themselves (the seek bar, hook H6). */
    val pointerPassthrough: Boolean = false,
)

/**
 * Hit testing and target selection on a semantics tree, generic over the node type so the rules are
 * unit-tested without Compose.
 */
object XrPointerHitTest {

    /**
     * The path from [root] to the deepest node whose bounds contain ([x], [y]), choosing the topmost
     * child at every level ([children] lists them in paint order, last = on top). Empty if the root
     * itself is missed. Bounds are clipped by the parents (Compose `boundsInWindow`), so a subtree
     * whose root misses the point is skipped.
     */
    fun <N> hitPath(
        root: N,
        x: Float,
        y: Float,
        bounds: (N) -> XrBounds,
        children: (N) -> List<N>,
    ): List<N> {
        val path = ArrayList<N>()
        if (!bounds(root).contains(x, y)) return path
        var node = root
        path.add(node)
        while (true) {
            val kids = children(node)
            var next: N? = null
            for (i in kids.indices.reversed()) {
                val child = kids[i]
                if (bounds(child).contains(x, y)) {
                    next = child
                    break
                }
            }
            if (next == null) return path
            path.add(next)
            node = next
        }
    }

    /** What a tap on a hit path does. */
    sealed interface TapTarget<out N> {
        /** Focus [focus] (if any) and invoke [click]'s OnClick action. */
        data class Click<N>(val click: N, val focus: N?) : TapTarget<N>

        /** A disabled clickable: nothing happens (like a D-pad press on it). */
        data class Disabled<N>(val node: N) : TapTarget<N>

        /** A pointer-aware component: focus [focus] (if any) and replay the tap to the view tree. */
        data class Passthrough<N>(val node: N, val focus: N?) : TapTarget<N>

        /** Nothing to click: replay the tap to the view tree unchanged. */
        data object None : TapTarget<Nothing>
    }

    /**
     * Resolves a tap on [path] (root first, as from [hitPath]). Walks from the deepest node up: the
     * first node that is either pointer-aware ([XrNodeTraits.pointerPassthrough]) or clickable wins.
     * The focus target is the winner itself if it can take focus, else the nearest focusable node
     * below it on the path, else the nearest one above it.
     */
    fun <N> resolveTap(path: List<N>, traits: (N) -> XrNodeTraits): TapTarget<N> {
        for (i in path.indices.reversed()) {
            val node = path[i]
            val t = traits(node)
            if (t.pointerPassthrough) return TapTarget.Passthrough(node, focusTarget(path, i, traits))
            if (t.hasClick) {
                return if (t.isDisabled) {
                    TapTarget.Disabled(node)
                } else {
                    TapTarget.Click(node, focusTarget(path, i, traits))
                }
            }
        }
        return TapTarget.None
    }

    /**
     * The long-click target for [path]: the deepest node with an enabled OnLongClick action, looking
     * no higher than the first clickable or pointer-aware node (a child that handles taps itself hides
     * its parent's long click, as with touch on Android).
     */
    fun <N> resolveLongClick(path: List<N>, traits: (N) -> XrNodeTraits): N? {
        for (i in path.indices.reversed()) {
            val node = path[i]
            val t = traits(node)
            if (t.pointerPassthrough) return null
            if (t.hasLongClick) return if (t.isDisabled) null else node
            if (t.hasClick) return null
        }
        return null
    }

    /** P2.12: the enabled clickable or pointer-aware node a tap on [path] acts on, or null. */
    fun <N> resolveClickable(path: List<N>, traits: (N) -> XrNodeTraits): N? = when (val target = resolveTap(path, traits)) {
        is TapTarget.Click -> target.click
        is TapTarget.Passthrough -> target.node
        else -> null
    }

    /**
     * The node hover should focus: the focus target of the tap target (clickable or pointer-aware
     * node), or null when there is none or it is already focused. Hover never focuses plain
     * containers, so pointing at empty space leaves focus where it is.
     */
    fun <N> resolveHoverFocus(path: List<N>, traits: (N) -> XrNodeTraits): N? {
        val focus = when (val target = resolveTap(path, traits)) {
            is TapTarget.Click -> target.focus
            is TapTarget.Passthrough -> target.focus
            is TapTarget.Disabled, TapTarget.None -> null
        } ?: return null
        return if (traits(focus).isFocused) null else focus
    }

    private fun <N> focusTarget(path: List<N>, targetIndex: Int, traits: (N) -> XrNodeTraits): N? {
        for (i in targetIndex until path.size) {
            if (traits(path[i]).canRequestFocus) return path[i]
        }
        for (i in targetIndex - 1 downTo 0) {
            if (traits(path[i]).canRequestFocus) return path[i]
        }
        return null
    }
}

/**
 * A hover counts as pointer activity only when the pointer itself moved at least [minMovePx] since the
 * last hover that was acted on. Since P1.4a this only drives the player bridge's "pointer activity"
 * (show/keep the controls, P1.3); hover → focus follows [XrHoverFocusPolicy] (XrHoverFocus.kt).
 */
class XrHoverGate(private val minMovePx: Float) {
    private var hasAnchor = false
    private var anchorX = 0f
    private var anchorY = 0f

    /** True if this hover position should be acted on (and becomes the new anchor). */
    fun onHover(x: Float, y: Float): Boolean {
        if (hasAnchor) {
            val dx = x - anchorX
            val dy = y - anchorY
            if (dx * dx + dy * dy < minMovePx * minMovePx) return false
        }
        hasAnchor = true
        anchorX = x
        anchorY = y
        return true
    }

    /** Pointer left the window or a touch gesture started: the next hover is acted on. */
    fun reset() {
        hasAnchor = false
    }
}

/** Seek-bar math for hook H6 (pointer x → playback position). */
object XrSeekMath {

    /** Fraction of the bar at [x] (0 at the left edge, 1 at the right), clamped; 0 for an empty bar. */
    fun fraction(x: Float, widthPx: Float): Float =
        if (widthPx <= 0f || x.isNaN()) 0f else (x / widthPx).coerceIn(0f, 1f)

    /** Playback position for pointer [x] on a bar [widthPx] wide, or null when the duration is unknown. */
    fun targetPositionMs(x: Float, widthPx: Float, durationMs: Long): Long? {
        if (durationMs <= 0L) return null
        return (fraction(x, widthPx).toDouble() * durationMs).roundToLong().coerceIn(0L, durationMs)
    }

    /**
     * The `onSeekPreview(delta)` calls that move the player's preview position to exactly [targetMs]
     * with only the relative preview API the progress bar has: first rewind to 0 (the player clamps
     * the preview position at 0), then step forward by the target. This avoids depending on how stale
     * the displayed position is.
     */
    fun previewDeltasTo(targetMs: Long): LongArray = longArrayOf(-Long.MAX_VALUE, targetMs.coerceAtLeast(0L))
}

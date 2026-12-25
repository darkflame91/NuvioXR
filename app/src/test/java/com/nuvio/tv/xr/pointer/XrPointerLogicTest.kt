package com.nuvio.tv.xr.pointer

import com.nuvio.tv.xr.pointer.XrPointerAction.CANCEL
import com.nuvio.tv.xr.pointer.XrPointerAction.DOWN
import com.nuvio.tv.xr.pointer.XrPointerAction.MOVE
import com.nuvio.tv.xr.pointer.XrPointerAction.POINTER_DOWN
import com.nuvio.tv.xr.pointer.XrPointerAction.UP
import com.nuvio.tv.xr.pointer.XrTapClassifier.Decision
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrTapClassifierTest {

    private fun classifier() = XrTapClassifier(touchSlopPx = 10f, longPressTimeoutMs = 500L)

    @Test
    fun `down then up within slop is a tap at the down position`() {
        val c = classifier()
        assertEquals(Decision.HOLD, c.onEvent(DOWN, 100f, 200f, 0L))
        assertEquals(Decision.HOLD, c.onEvent(MOVE, 106f, 206f, 50L)) // 8.5 px < 10 px slop
        assertEquals(Decision.TAP, c.onEvent(UP, 107f, 207f, 120L))
        assertEquals(100f, c.downX)
        assertEquals(200f, c.downY)
        assertEquals(XrTapClassifier.State.IDLE, c.state)
    }

    @Test
    fun `moving past the slop starts pass-through once and then passes everything`() {
        val c = classifier()
        c.onEvent(DOWN, 100f, 200f, 0L)
        assertEquals(Decision.START_PASS_THROUGH, c.onEvent(MOVE, 100f, 211f, 30L))
        assertEquals(Decision.PASS_THROUGH, c.onEvent(MOVE, 100f, 260f, 60L))
        assertEquals(Decision.PASS_THROUGH, c.onEvent(UP, 100f, 300f, 90L))
        assertEquals(XrTapClassifier.State.IDLE, c.state)
    }

    @Test
    fun `slop is a radius, not per axis`() {
        val c = classifier()
        c.onEvent(DOWN, 0f, 0f, 0L)
        assertEquals(Decision.HOLD, c.onEvent(MOVE, 7f, 7f, 10L)) // 9.9 px
        assertEquals(Decision.START_PASS_THROUGH, c.onEvent(MOVE, 8f, 7f, 20L)) // 10.6 px
    }

    @Test
    fun `a second pointer hands the gesture to the view tree`() {
        val c = classifier()
        c.onEvent(DOWN, 0f, 0f, 0L)
        assertEquals(Decision.START_PASS_THROUGH, c.onEvent(POINTER_DOWN, 50f, 50f, 10L))
        assertEquals(Decision.PASS_THROUGH, c.onEvent(UP, 0f, 0f, 20L))
    }

    @Test
    fun `long press is due only while pending and after the timeout`() {
        val c = classifier()
        c.onEvent(DOWN, 0f, 0f, 1_000L)
        assertFalse(c.isLongPressDue(1_499L))
        assertTrue(c.isLongPressDue(1_500L))
        c.onEvent(MOVE, 30f, 0f, 1_600L)
        assertFalse(c.isLongPressDue(2_000L))
    }

    @Test
    fun `a consumed long press swallows the rest of the gesture`() {
        val c = classifier()
        c.onEvent(DOWN, 0f, 0f, 0L)
        c.consume()
        assertEquals(Decision.SWALLOW, c.onEvent(MOVE, 50f, 0f, 600L))
        assertEquals(Decision.SWALLOW, c.onEvent(UP, 50f, 0f, 700L))
        assertEquals(XrTapClassifier.State.IDLE, c.state)
    }

    @Test
    fun `a slow click without a long-click target is still a tap`() {
        val c = classifier()
        c.onEvent(DOWN, 5f, 5f, 0L)
        assertTrue(c.isLongPressDue(900L))
        assertEquals(Decision.TAP, c.onEvent(UP, 5f, 5f, 900L))
    }

    @Test
    fun `cancel of a held gesture is swallowed, of a passed-through one is delivered`() {
        val held = classifier()
        held.onEvent(DOWN, 0f, 0f, 0L)
        assertEquals(Decision.SWALLOW, held.onEvent(CANCEL, 0f, 0f, 10L))

        val passing = classifier()
        passing.onEvent(DOWN, 0f, 0f, 0L)
        passing.onEvent(MOVE, 0f, 40f, 10L)
        assertEquals(Decision.PASS_THROUGH, passing.onEvent(CANCEL, 0f, 40f, 20L))
    }

    @Test
    fun `events outside a gesture pass through and forced pass-through skips holding`() {
        val c = classifier()
        assertEquals(Decision.PASS_THROUGH, c.onEvent(MOVE, 0f, 0f, 0L))
        assertEquals(Decision.PASS_THROUGH, c.onEvent(UP, 0f, 0f, 0L))
        c.onEvent(DOWN, 0f, 0f, 0L)
        c.passThrough()
        assertEquals(Decision.PASS_THROUGH, c.onEvent(MOVE, 1f, 0f, 5L))
        assertEquals(Decision.PASS_THROUGH, c.onEvent(UP, 1f, 0f, 9L))
    }

    @Test
    fun `a new down restarts even if the previous gesture never ended`() {
        val c = classifier()
        c.onEvent(DOWN, 0f, 0f, 0L)
        c.onEvent(MOVE, 0f, 50f, 10L)
        assertEquals(Decision.HOLD, c.onEvent(DOWN, 300f, 300f, 20L))
        assertEquals(Decision.TAP, c.onEvent(UP, 300f, 300f, 30L))
        assertEquals(300f, c.downX)
    }
}

class XrPointerHitTestTest {

    /** Minimal semantics-like tree for the tests. */
    private class Node(
        val name: String,
        val bounds: XrBounds,
        val traits: XrNodeTraits = XrNodeTraits(),
        val children: List<Node> = emptyList(),
    )

    private fun box(l: Float, t: Float, r: Float, b: Float) = XrBounds(l, t, r, b)

    private fun path(root: Node, x: Float, y: Float) =
        XrPointerHitTest.hitPath(root, x, y, { it.bounds }, { it.children })

    private fun tap(root: Node, x: Float, y: Float) =
        XrPointerHitTest.resolveTap(path(root, x, y)) { it.traits }

    private val clickable = XrNodeTraits(hasClick = true, canRequestFocus = true)

    @Test
    fun `hit path follows the deepest node under the pointer`() {
        val label = Node("label", box(10f, 10f, 90f, 30f))
        val card = Node("card", box(0f, 0f, 100f, 100f), clickable, listOf(label))
        val root = Node("root", box(0f, 0f, 1000f, 1000f), children = listOf(card))
        assertEquals(listOf("root", "card", "label"), path(root, 20f, 20f).map { it.name })
        assertEquals(listOf("root", "card"), path(root, 50f, 80f).map { it.name })
        assertEquals(listOf("root"), path(root, 500f, 500f).map { it.name })
        assertTrue(path(root, -1f, 5f).isEmpty())
    }

    @Test
    fun `the topmost (last painted) overlapping child wins`() {
        val below = Node("below", box(0f, 0f, 100f, 100f), clickable)
        val above = Node("above", box(50f, 50f, 150f, 150f), clickable)
        val root = Node("root", box(0f, 0f, 200f, 200f), children = listOf(below, above))
        assertEquals("above", path(root, 75f, 75f).last().name)
        assertEquals("below", path(root, 25f, 25f).last().name)
    }

    @Test
    fun `bounds are right and bottom exclusive`() {
        val b = box(0f, 0f, 10f, 10f)
        assertTrue(b.contains(0f, 0f))
        assertTrue(b.contains(9.99f, 9.99f))
        assertFalse(b.contains(10f, 5f))
        assertFalse(b.contains(5f, 10f))
    }

    @Test
    fun `tap on a card's label clicks and focuses the card`() {
        val label = Node("label", box(10f, 10f, 90f, 30f))
        val card = Node("card", box(0f, 0f, 100f, 100f), clickable, listOf(label))
        val root = Node("root", box(0f, 0f, 1000f, 1000f), children = listOf(card))
        val target = tap(root, 20f, 20f)
        target as XrPointerHitTest.TapTarget.Click
        assertEquals("card", target.click.name)
        assertEquals("card", target.focus?.name)
    }

    @Test
    fun `the deepest clickable wins over a clickable parent`() {
        val button = Node("button", box(10f, 10f, 40f, 40f), clickable)
        val row = Node("row", box(0f, 0f, 100f, 50f), clickable, listOf(button))
        val root = Node("root", box(0f, 0f, 1000f, 1000f), children = listOf(row))
        assertEquals("button", (tap(root, 20f, 20f) as XrPointerHitTest.TapTarget.Click).click.name)
        assertEquals("row", (tap(root, 60f, 20f) as XrPointerHitTest.TapTarget.Click).click.name)
    }

    @Test
    fun `a clickable that cannot take focus borrows the nearest focusable ancestor`() {
        val icon = Node("icon", box(10f, 10f, 40f, 40f), XrNodeTraits(hasClick = true))
        val panel = Node("panel", box(0f, 0f, 100f, 100f), XrNodeTraits(canRequestFocus = true), listOf(icon))
        val root = Node("root", box(0f, 0f, 1000f, 1000f), children = listOf(panel))
        val target = tap(root, 20f, 20f) as XrPointerHitTest.TapTarget.Click
        assertEquals("icon", target.click.name)
        assertEquals("panel", target.focus?.name)
    }

    @Test
    fun `disabled clickables do nothing and do not fall through to their parent`() {
        val button = Node("button", box(10f, 10f, 40f, 40f), clickable.copy(isDisabled = true))
        val row = Node("row", box(0f, 0f, 100f, 50f), clickable, listOf(button))
        val root = Node("root", box(0f, 0f, 1000f, 1000f), children = listOf(row))
        assertEquals("button", (tap(root, 20f, 20f) as XrPointerHitTest.TapTarget.Disabled).node.name)
        val path = listOf(root, row, button)
        assertEquals(null, XrPointerHitTest.resolveClickable(path) { it.traits })
        assertEquals("row", XrPointerHitTest.resolveClickable(path.dropLast(1)) { it.traits }?.name)
    }

    @Test
    fun `pointer-aware nodes get the tap replayed and focus, even inside a clickable`() {
        val seekBar = Node(
            "seekBar",
            box(0f, 100f, 500f, 110f),
            XrNodeTraits(canRequestFocus = true, pointerPassthrough = true),
        )
        val overlay = Node("overlay", box(0f, 0f, 500f, 300f), clickable, listOf(seekBar))
        val root = Node("root", box(0f, 0f, 1000f, 1000f), children = listOf(overlay))
        val target = tap(root, 250f, 105f) as XrPointerHitTest.TapTarget.Passthrough
        assertEquals("seekBar", target.node.name)
        assertEquals("seekBar", target.focus?.name)
    }

    @Test
    fun `nothing clickable under the pointer resolves to None`() {
        val text = Node("text", box(0f, 0f, 100f, 100f), XrNodeTraits(canRequestFocus = true))
        val root = Node("root", box(0f, 0f, 1000f, 1000f), children = listOf(text))
        assertEquals(XrPointerHitTest.TapTarget.None, tap(root, 50f, 50f))
        assertEquals(XrPointerHitTest.TapTarget.None, tap(root, 500f, 500f))
        assertEquals(
            XrPointerHitTest.TapTarget.None,
            XrPointerHitTest.resolveTap(emptyList<Node>()) { it.traits },
        )
    }

    @Test
    fun `long click goes to the deepest long-clickable up to the first clickable`() {
        val poster = Node("poster", box(0f, 0f, 100f, 100f))
        val card = Node(
            "card",
            box(0f, 0f, 100f, 150f),
            clickable.copy(hasLongClick = true),
            listOf(poster),
        )
        val button = Node("button", box(0f, 160f, 100f, 200f), clickable)
        val row = Node(
            "row",
            box(0f, 0f, 1000f, 200f),
            XrNodeTraits(hasLongClick = true),
            listOf(card, button),
        )
        val root = Node("root", box(0f, 0f, 1000f, 1000f), children = listOf(row))
        fun longClick(x: Float, y: Float) =
            XrPointerHitTest.resolveLongClick(path(root, x, y)) { it.traits }?.name
        assertEquals("card", longClick(50f, 50f))
        assertNull(longClick(50f, 180f)) // the button hides the row's long click
        assertEquals("row", longClick(500f, 50f))
        assertNull(longClick(500f, 500f))
    }

    @Test
    fun `hover focuses the tap target's focus node unless it is already focused`() {
        val card = Node("card", box(0f, 0f, 100f, 100f), clickable)
        val focusedCard = Node("focused", box(100f, 0f, 200f, 100f), clickable.copy(isFocused = true))
        val disabled = Node("disabled", box(200f, 0f, 300f, 100f), clickable.copy(isDisabled = true))
        val plainFocusable = Node("plain", box(300f, 0f, 400f, 100f), XrNodeTraits(canRequestFocus = true))
        val root = Node(
            "root",
            box(0f, 0f, 1000f, 1000f),
            children = listOf(card, focusedCard, disabled, plainFocusable),
        )
        fun hover(x: Float) = XrPointerHitTest.resolveHoverFocus(path(root, x, 50f)) { it.traits }?.name
        assertEquals("card", hover(50f))
        assertNull(hover(150f))
        assertNull(hover(250f))
        assertNull(hover(350f)) // focusable but not clickable: hover leaves focus alone
        assertNull(hover(900f))
    }
}

class XrHoverGateTest {

    @Test
    fun `first hover is acted on, then only after the pointer moves past the threshold`() {
        val gate = XrHoverGate(minMovePx = 10f)
        assertTrue(gate.onHover(100f, 100f))
        assertFalse(gate.onHover(105f, 105f))
        assertFalse(gate.onHover(100f, 109f))
        assertTrue(gate.onHover(100f, 110f))
        assertFalse(gate.onHover(100f, 115f)) // measured from the new anchor
    }

    @Test
    fun `reset makes the next hover count`() {
        val gate = XrHoverGate(minMovePx = 10f)
        assertTrue(gate.onHover(0f, 0f))
        gate.reset()
        assertTrue(gate.onHover(1f, 1f))
    }
}

class XrSeekMathTest {

    @Test
    fun `fraction is clamped to the bar`() {
        assertEquals(0f, XrSeekMath.fraction(-20f, 200f))
        assertEquals(0.25f, XrSeekMath.fraction(50f, 200f))
        assertEquals(1f, XrSeekMath.fraction(250f, 200f))
        assertEquals(0f, XrSeekMath.fraction(50f, 0f))
        assertEquals(0f, XrSeekMath.fraction(Float.NaN, 200f))
    }

    @Test
    fun `target position maps x linearly onto the duration`() {
        assertEquals(0L, XrSeekMath.targetPositionMs(0f, 1000f, 7_200_000L))
        assertEquals(1_800_000L, XrSeekMath.targetPositionMs(250f, 1000f, 7_200_000L))
        assertEquals(7_200_000L, XrSeekMath.targetPositionMs(1000f, 1000f, 7_200_000L))
        assertEquals(7_200_000L, XrSeekMath.targetPositionMs(5000f, 1000f, 7_200_000L))
        assertEquals(333L, XrSeekMath.targetPositionMs(1f, 3f, 1_000L)) // rounded
    }

    @Test
    fun `unknown duration gives no target`() {
        assertNull(XrSeekMath.targetPositionMs(10f, 100f, 0L))
        assertNull(XrSeekMath.targetPositionMs(10f, 100f, -1L))
    }

    /** Mirrors PlayerRuntimeController's OnPreviewSeekBy: base = pending ?: live position, clamped to [0, duration]. */
    private fun applyPreview(livePositionMs: Long, durationMs: Long, deltas: LongArray): Long {
        var pending: Long? = null
        for (delta in deltas) {
            val base = pending ?: livePositionMs
            pending = (base + delta).coerceAtLeast(0L).coerceAtMost(durationMs)
        }
        return pending!!
    }

    @Test
    fun `preview deltas land exactly on the target whatever the live position`() {
        for (live in longArrayOf(0L, 1L, 3_599_999L, 7_200_000L)) {
            assertEquals(1_234_567L, applyPreview(live, 7_200_000L, XrSeekMath.previewDeltasTo(1_234_567L)))
            assertEquals(0L, applyPreview(live, 7_200_000L, XrSeekMath.previewDeltasTo(0L)))
            assertEquals(7_200_000L, applyPreview(live, 7_200_000L, XrSeekMath.previewDeltasTo(7_200_000L)))
        }
        assertContentEquals(longArrayOf(-Long.MAX_VALUE, 0L), XrSeekMath.previewDeltasTo(-5L))
    }
}

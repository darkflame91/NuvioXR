package com.nuvio.tv.xr.pointer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrHoverFocusPolicyTest {

    private fun policy(dwellMs: Long = 150L) = XrHoverFocusPolicy(slopPx = 10f, intentPx = 50f, dwellMs = dwellMs)

    /** Hover at ([x], [y]) over [target] (null = nothing focusable there); returns what to focus now. */
    private fun XrHoverFocusPolicy.hover(
        x: Float,
        y: Float,
        t: Long,
        target: String?,
        contentMoved: Boolean = false,
    ): String? = onHover(x, y, t, contentMoved, resolve = { target })

    /** Hovers over [target] at ([x], [y]) from [t] until the dwell is done, then reports the focus like the adapter. */
    private fun XrHoverFocusPolicy.dwellAndFocus(x: Float, y: Float, t: Long, target: String): String? {
        assertNull(hover(x, y, t, target))
        val focused = hover(x, y, t + 150L, target) ?: return null
        onPointerFocus(x, y)
        return focused
    }

    @Test
    fun `focus moves only after dwelling on the same target`() {
        val p = policy()
        assertNull(p.hover(0f, 0f, 1_000L, "a"))
        assertEquals(1_150L, p.dwellDeadlineMs)
        assertNull(p.hover(1f, 0f, 1_100L, "a"))
        assertEquals("a", p.hover(2f, 0f, 1_150L, "a"))
        assertNull(p.dwellDeadlineMs)
    }

    @Test
    fun `brushing past a target or jitter across a border restarts the dwell`() {
        val p = policy()
        assertNull(p.hover(0f, 0f, 0L, "a"))
        assertNull(p.hover(1f, 0f, 100L, "b"))
        assertNull(p.hover(0f, 0f, 200L, "a")) // back on a: its dwell starts again
        assertNull(p.hover(0f, 0f, 300L, "a"))
        assertEquals("a", p.hover(0f, 0f, 350L, "a"))
    }

    @Test
    fun `nothing under the pointer cancels the dwell`() {
        val p = policy()
        assertNull(p.hover(0f, 0f, 0L, "a"))
        assertNull(p.hover(0f, 0f, 100L, null))
        assertNull(p.dwellDeadlineMs)
        assertNull(p.hover(0f, 0f, 150L, "a"))
        assertEquals("a", p.hover(0f, 0f, 300L, "a"))
    }

    @Test
    fun `zero dwell focuses at once`() {
        val p = policy(dwellMs = 0L)
        assertEquals("a", p.hover(0f, 0f, 0L, "a"))
    }

    @Test
    fun `after a hover focus on still content, moving past the slop is enough`() {
        val p = policy()
        assertEquals("a", p.dwellAndFocus(100f, 100f, 0L, "a"))
        // Jitter within the slop over the neighbour never focuses it, however long it lasts.
        assertNull(p.hover(105f, 100f, 1_000L, "b"))
        assertNull(p.hover(105f, 100f, 2_000L, "b"))
        // Past the slop (content still): normal dwell.
        assertEquals("b", p.dwellAndFocus(112f, 100f, 3_000L, "b"))
    }

    @Test
    fun `the slop, once passed, stays passed until the next focus`() {
        val p = policy()
        p.dwellAndFocus(100f, 100f, 0L, "a")
        assertNull(p.hover(115f, 100f, 1_000L, "a-neighbour"))
        // Back near the anchor but on another target: still a deliberate move.
        assertNull(p.hover(104f, 100f, 1_050L, "b"))
        assertEquals("b", p.hover(104f, 100f, 1_200L, "b"))
    }

    @Test
    fun `content that scrolls under a still, jittering pointer never moves focus`() {
        val p = policy()
        assertEquals("a", p.dwellAndFocus(100f, 100f, 0L, "a"))
        // Focusing a scrolled its row: c is now under the pointer, which jitters by up to 2x the slop.
        assertNull(p.hover(100f, 100f, 50L, "c", contentMoved = true))
        for (i in 1..40) {
            val jitter = if (i % 2 == 0) 20f else -20f
            assertNull(p.hover(100f + jitter, 100f, 50L + i * 50L, "c"), "jitter $i focused c")
        }
        // Only an intentional move (the intent distance) re-enables hover, then the dwell applies.
        assertNull(p.hover(150f, 100f, 5_000L, "d"))
        assertEquals("d", p.hover(150f, 100f, 5_150L, "d"))
    }

    @Test
    fun `content moving later still raises the threshold even if the slop was passed before`() {
        val p = policy()
        p.dwellAndFocus(100f, 100f, 0L, "a")
        assertNull(p.hover(112f, 100f, 10L, "a-still")) // slop passed before the scroll started
        assertNull(p.hover(112f, 100f, 30L, "c", contentMoved = true))
        assertNull(p.hover(112f, 100f, 500L, "c"))
        assertNull(p.hover(112f, 100f, 1_000L, "c"))
    }

    @Test
    fun `key input suppresses hover until the pointer moves the intent distance from where it was`() {
        val p = policy()
        assertNull(p.hover(100f, 100f, 0L, "a")) // pointer resting (dwell running)
        p.onKey()
        assertNull(p.dwellDeadlineMs) // the key cancels the running dwell
        for (i in 1..20) {
            assertNull(p.hover(100f + (i % 5) * 9f, 100f, i * 100L, "a"), "jitter $i stole focus back")
        }
        assertNull(p.hover(149f, 100f, 3_000L, "b"))
        assertNull(p.hover(150f, 100f, 3_100L, "b")) // released; dwell starts
        assertEquals("b", p.hover(150f, 100f, 3_250L, "b"))
    }

    @Test
    fun `content moving does not shorten a key suppression`() {
        val p = policy()
        p.hover(0f, 0f, 0L, null)
        p.onKey()
        assertNull(p.hover(15f, 0f, 100L, "a", contentMoved = false))
        assertNull(p.hover(15f, 0f, 300L, "a"))
    }

    @Test
    fun `a key while the pointer is outside anchors at the first hover after it`() {
        val p = policy()
        p.hover(0f, 0f, 0L, null)
        p.onExit()
        p.onKey()
        assertNull(p.hover(300f, 300f, 100L, "a")) // becomes the anchor
        assertNull(p.hover(310f, 300f, 300L, "a"))
        assertNull(p.hover(310f, 300f, 600L, "a"))
        assertNull(p.hover(360f, 300f, 700L, "b"))
        assertEquals("b", p.hover(360f, 300f, 850L, "b"))
    }

    @Test
    fun `leaving the window keeps the key anchor`() {
        val p = policy()
        p.hover(100f, 100f, 0L, null)
        p.onKey()
        p.onExit()
        assertFalse(p.pointerKnown)
        assertNull(p.hover(105f, 100f, 100L, "a")) // re-entered near the anchor: still suppressed
        assertNull(p.hover(105f, 100f, 400L, "a"))
        assertTrue(p.pointerKnown)
    }

    @Test
    fun `a gesture end anchors like a pointer focus`() {
        val p = policy()
        p.onGestureStart()
        p.onGestureEnd(100f, 100f)
        assertNull(p.hover(105f, 100f, 0L, "a"))
        assertNull(p.hover(105f, 100f, 300L, "a"))
        assertNull(p.hover(112f, 100f, 400L, "a"))
        assertEquals("a", p.hover(112f, 100f, 550L, "a"))
    }

    @Test
    fun `resolve is not called while a gate is closed`() {
        val p = policy()
        p.hover(0f, 0f, 0L, null)
        p.onKey()
        var calls = 0
        p.onHover(5f, 0f, 10L, false, resolve = { calls++; "a" })
        assertEquals(0, calls)
        p.onHover(60f, 0f, 20L, false, resolve = { calls++; "a" })
        assertEquals(1, calls)
    }

    @Test
    fun `targets are compared by key`() {
        val p = policy()
        data class Node(val id: Int, val label: String)
        assertNull(p.onHover(0f, 0f, 0L, false, resolve = { Node(1, "first") }, keyOf = { it.id }))
        // Same id, new instance (semantics nodes are rebuilt between events): the dwell continues.
        assertEquals(Node(1, "second"), p.onHover(0f, 0f, 150L, false, resolve = { Node(1, "second") }, keyOf = { it.id }))
    }
}

class XrHoverVisibilityTest {

    private fun box(l: Float, t: Float, r: Float, b: Float) = XrBounds(l, t, r, b)

    @Test
    fun `an unclipped node is fully visible`() {
        val full = box(10f, 10f, 110f, 60f)
        assertTrue(XrHoverFocusPolicy.isFullyVisible(full, full, tolerancePx = 3f))
    }

    @Test
    fun `a node cut off by its list's viewport on any edge is not`() {
        val full = box(10f, 10f, 110f, 60f)
        assertFalse(XrHoverFocusPolicy.isFullyVisible(box(30f, 10f, 110f, 60f), full, 3f)) // left
        assertFalse(XrHoverFocusPolicy.isFullyVisible(box(10f, 20f, 110f, 60f), full, 3f)) // top
        assertFalse(XrHoverFocusPolicy.isFullyVisible(box(10f, 10f, 90f, 60f), full, 3f)) // right
        assertFalse(XrHoverFocusPolicy.isFullyVisible(box(10f, 10f, 110f, 40f), full, 3f)) // bottom
    }

    @Test
    fun `clipping within the tolerance still counts as fully visible`() {
        val full = box(10f, 10f, 110f, 60f)
        assertTrue(XrHoverFocusPolicy.isFullyVisible(box(12.5f, 10f, 108f, 57.5f), full, 3f))
        assertFalse(XrHoverFocusPolicy.isFullyVisible(box(13.5f, 10f, 110f, 60f), full, 3f))
    }

    @Test
    fun `empty bounds are never visible`() {
        assertFalse(XrHoverFocusPolicy.isFullyVisible(box(0f, 0f, 0f, 0f), box(10f, 10f, 110f, 60f), 3f))
        assertFalse(XrHoverFocusPolicy.isFullyVisible(box(0f, 0f, 0f, 0f), box(0f, 0f, 0f, 0f), 3f))
    }

    @Test
    fun `a centered focus scale is not a move, a scroll is`() {
        val before = box(100f, 100f, 200f, 200f)
        val scaled = box(99f, 99f, 201f, 201f) // 2 % larger around the center
        assertFalse(XrHoverFocusPolicy.centerMoved(before, scaled, 3f))
        assertTrue(XrHoverFocusPolicy.centerMoved(before, box(60f, 100f, 160f, 200f), 3f))
        assertTrue(XrHoverFocusPolicy.centerMoved(before, box(100f, 104f, 200f, 204f), 3f))
        assertFalse(XrHoverFocusPolicy.centerMoved(before, box(102f, 102f, 202f, 202f), 3f))
    }
}

/** P1.4c queries on the key anchor: [XrHoverFocusPolicy.isKeyAnchored] and [XrHoverFocusPolicy.tapSelectsFocus]. */
class XrHoverFocusKeyAnchorTest {

    private fun policy() = XrHoverFocusPolicy(slopPx = 10f, intentPx = 50f, dwellMs = 150L)

    private fun XrHoverFocusPolicy.hover(x: Float, y: Float, t: Long) = onHover(x, y, t, false, resolve = { null as String? })

    @Test
    fun `no key, no anchor`() {
        val p = policy()
        assertFalse(p.isKeyAnchored())
        assertFalse(p.tapSelectsFocus(0f, 0f))
        p.hover(100f, 100f, 0L)
        assertFalse(p.isKeyAnchored())
        assertFalse(p.tapSelectsFocus(100f, 100f))
    }

    @Test
    fun `a navigation key arms taps near the pointer`() {
        val p = policy()
        p.hover(100f, 100f, 0L)
        p.onKey(selectsFocus = true)
        assertTrue(p.isKeyAnchored())
        assertTrue(p.tapSelectsFocus(100f, 100f))
        assertTrue(p.tapSelectsFocus(149f, 100f)) // within the intent distance
        assertFalse(p.tapSelectsFocus(150f, 100f)) // the tap itself is far: aim with the pointer
    }

    @Test
    fun `other keys suppress hover but do not arm taps`() {
        val p = policy()
        p.hover(100f, 100f, 0L)
        p.onKey() // default: not a navigation key (back, media, ...)
        assertTrue(p.isKeyAnchored())
        assertFalse(p.tapSelectsFocus(100f, 100f))
        p.onKey(selectsFocus = true)
        p.onKey(selectsFocus = false) // back after navigating disarms
        assertFalse(p.tapSelectsFocus(100f, 100f))
    }

    @Test
    fun `a select key keeps the current arming`() {
        val p = policy()
        p.hover(100f, 100f, 0L)
        p.onKey(selectsFocus = true)
        p.onKey(selectsFocus = null)
        assertTrue(p.tapSelectsFocus(100f, 100f))
        p.onKey(selectsFocus = false)
        p.onKey(selectsFocus = null)
        assertFalse(p.tapSelectsFocus(100f, 100f))
    }

    @Test
    fun `a select key without an active key anchor does not arm`() {
        val p = policy()
        p.hover(100f, 100f, 0L)
        p.onKey(selectsFocus = true)
        p.onGestureEnd(100f, 100f) // a pointer gesture replaced the key anchor
        assertFalse(p.isKeyAnchored())
        p.onKey(selectsFocus = null)
        assertFalse(p.tapSelectsFocus(100f, 100f))
    }

    @Test
    fun `moving the intent distance releases the anchor for good`() {
        val p = policy()
        p.hover(100f, 100f, 0L)
        p.onKey(selectsFocus = true)
        p.hover(160f, 100f, 100L) // released
        assertFalse(p.isKeyAnchored())
        p.hover(100f, 100f, 200L) // back at the old spot: still released
        assertFalse(p.tapSelectsFocus(100f, 100f))
    }

    @Test
    fun `jitter within the intent distance keeps it armed`() {
        val p = policy()
        p.hover(100f, 100f, 0L)
        p.onKey(selectsFocus = true)
        for (i in 1..10) p.hover(100f + (i % 4) * 10f, 100f, i * 50L)
        assertTrue(p.isKeyAnchored())
        assertTrue(p.tapSelectsFocus(120f, 100f))
    }

    @Test
    fun `a pointer gesture replaces the key anchor`() {
        val p = policy()
        p.hover(100f, 100f, 0L)
        p.onKey(selectsFocus = true)
        p.onGestureStart()
        p.onGestureEnd(100f, 100f)
        assertFalse(p.isKeyAnchored())
        assertFalse(p.tapSelectsFocus(100f, 100f))
        // The adapter re-arms after a tap that selected the focus (it counts as a select key press).
        p.onKey(selectsFocus = true)
        assertTrue(p.tapSelectsFocus(100f, 100f))
    }

    @Test
    fun `a navigation key with the pointer outside arms any tap until the first hover anchors it`() {
        val p = policy()
        p.hover(0f, 0f, 0L)
        p.onExit()
        p.onKey(selectsFocus = true)
        assertTrue(p.isKeyAnchored())
        assertTrue(p.tapSelectsFocus(500f, 500f))
        p.hover(300f, 300f, 100L) // anchors here
        assertTrue(p.tapSelectsFocus(310f, 300f))
        assertFalse(p.tapSelectsFocus(500f, 500f))
    }

    @Test
    fun `window focus loss disarms focus-select but keeps the hover anchor`() {
        val p = policy()
        p.hover(100f, 100f, 0L)
        p.onKey(selectsFocus = true)
        assertTrue(p.tapSelectsFocus(100f, 100f))
        p.disarmFocusSelect()
        assertFalse(p.tapSelectsFocus(100f, 100f))
        assertTrue(p.isKeyAnchored())
    }
}

/** P1.4d: stick / wheel scrolling and hover focus. */
class XrHoverScrollTest {

    private fun policy() = XrHoverFocusPolicy(slopPx = 10f, intentPx = 50f, dwellMs = 150L)

    private fun XrHoverFocusPolicy.hover(x: Float, y: Float, t: Long, target: String?) =
        onHover(x, y, t, anchorContentMoved = false, resolve = { target })

    @Test
    fun `a still, jittering pointer never hover-focuses while or after the list scrolls under it`() {
        val p = policy()
        assertNull(p.hover(100f, 100f, 0L, "a")) // dwell running on a
        p.onScroll(100f, 100f)
        assertNull(p.dwellDeadlineMs) // the scroll cancels the running dwell
        var t = 0L
        // Scroll events every ~11 ms with hover jitter in between; the item under the pointer keeps changing.
        for (i in 1..60) {
            t += 11L
            p.onScroll(100f + (i % 3) * 4f, 100f)
            assertNull(p.hover(100f + (i % 5) * 9f, 100f, t, "item$i"), "jitter $i focused while scrolling")
        }
        // After the scroll: resting and jittering (under the intent distance) still does nothing.
        for (i in 1..20) {
            assertNull(p.hover(100f + (i % 5) * 9f, 100f, t + i * 100L, "z"), "jitter $i focused after scrolling")
        }
    }

    @Test
    fun `moving the intent distance from the last scroll position re-arms hover`() {
        val p = policy()
        p.hover(100f, 100f, 0L, null)
        p.onScroll(100f, 100f)
        p.onScroll(108f, 100f) // pointer drifted during the scroll: the last scroll event is the anchor
        assertNull(p.hover(157f, 100f, 1_000L, "b")) // 49 px from the last scroll position
        assertNull(p.hover(158f, 100f, 1_100L, "b")) // 50 px: released, dwell starts
        assertEquals("b", p.hover(158f, 100f, 1_250L, "b"))
    }

    @Test
    fun `a scroll anchors at its own position even if the pointer position was unknown`() {
        val p = policy()
        p.onExit()
        p.onScroll(300f, 300f)
        assertTrue(p.pointerKnown)
        assertNull(p.hover(310f, 300f, 0L, "a"))
        assertNull(p.hover(310f, 300f, 300L, "a"))
        assertNull(p.hover(360f, 300f, 400L, "b"))
        assertEquals("b", p.hover(360f, 300f, 550L, "b"))
    }

    @Test
    fun `a scroll replaces a pointer-focus anchor with the stricter one`() {
        val p = policy()
        p.onPointerFocus(100f, 100f) // hover focused something: the slop would be enough next time
        p.onScroll(100f, 100f)
        assertNull(p.hover(115f, 100f, 0L, "b")) // past the slop, under the intent distance
        assertNull(p.hover(115f, 100f, 300L, "b"))
    }

    @Test
    fun `a scroll disarms focus-select and never arms it`() {
        val p = policy()
        p.hover(100f, 100f, 0L, null)
        p.onKey(selectsFocus = true) // real D-pad navigation (P1.4c)
        assertTrue(p.tapSelectsFocus(100f, 100f))
        p.onScroll(100f, 100f)
        assertTrue(p.isKeyAnchored()) // hover still suppressed
        assertFalse(p.tapSelectsFocus(100f, 100f)) // the next tap aims with the pointer
        p.onKey(selectsFocus = null) // a select key after the scroll does not re-arm it
        assertFalse(p.tapSelectsFocus(100f, 100f))
    }

    @Test
    fun `a D-pad key after a scroll arms focus-select again`() {
        val p = policy()
        p.onScroll(100f, 100f)
        p.onKey(selectsFocus = true)
        assertTrue(p.tapSelectsFocus(100f, 100f))
    }
}

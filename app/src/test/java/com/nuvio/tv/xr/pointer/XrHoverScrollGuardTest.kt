package com.nuvio.tv.xr.pointer

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import com.nuvio.tv.xr.XrFeaturePolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** P1.4e: hover focus must not scroll lists (XrHoverScrollGuard, hook H21) and has no dwell. */
@OptIn(ExperimentalFoundationApi::class)
class XrHoverScrollGuardTest {

    /** Like the home rows' spec: pins the focused item's leading edge to [pivot], so fully visible items scroll too. */
    private class PivotSpec(private val pivot: Float) : BringIntoViewSpec {
        val animation: AnimationSpec<Float> = tween(durationMillis = 123)

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override val scrollAnimationSpec: AnimationSpec<Float>
            get() = animation

        override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = offset - pivot
    }

    @Test
    fun `disabled outside xr returns the upstream spec itself`() {
        val spec = PivotSpec(10f)
        val state = XrHoverScrollState()
        state.onHoverFocus()
        assertSame(spec, guardSpec(spec, enabled = false, state = state))
    }

    @Test
    fun `without a hover focus the guarded spec scrolls exactly like upstream`() {
        val spec = PivotSpec(10f)
        val guarded = guardSpec(spec, enabled = true, state = XrHoverScrollState())
        assertNotSame<BringIntoViewSpec>(spec, guarded)
        assertEquals(390f, guarded.calculateScrollDistance(400f, 200f, 1_000f))
        assertEquals(-10f, guarded.calculateScrollDistance(0f, 200f, 1_000f))
    }

    @Test
    fun `a hover focus suppresses every bring-into-view until a key or touch`() {
        val spec = PivotSpec(10f)
        val state = XrHoverScrollState()
        val guarded = guardSpec(spec, enabled = true, state = state)

        state.onHoverFocus()
        assertTrue(state.active)
        // A card near the right end of a row (the session 2b cascade) and one that is off screen: no scroll.
        assertEquals(0f, guarded.calculateScrollDistance(800f, 200f, 1_000f))
        assertEquals(0f, guarded.calculateScrollDistance(-300f, 200f, 1_000f))

        // D-pad key or a tap (touch DOWN): focus moves scroll into view again.
        state.onNonHoverInput()
        assertFalse(state.active)
        assertEquals(790f, guarded.calculateScrollDistance(800f, 200f, 1_000f))
    }

    @Test
    fun `hover focus after a key suppresses again`() {
        val state = XrHoverScrollState()
        val guarded = guardSpec(PivotSpec(0f), enabled = true, state = state)
        state.onHoverFocus()
        state.onNonHoverInput()
        state.onHoverFocus()
        assertEquals(0f, guarded.calculateScrollDistance(500f, 100f, 1_000f))
    }

    @Test
    fun `wrapping is idempotent for re-provided inherited specs`() {
        val state = XrHoverScrollState()
        val guarded = guardSpec(PivotSpec(10f), enabled = true, state = state)
        assertSame(guarded, guardSpec(guarded, enabled = true, state = state))
    }

    @Test
    fun `wrappers of the same spec are equal so the composition local does not change`() {
        val spec = PivotSpec(10f)
        val state = XrHoverScrollState()
        val a = guardSpec(spec, enabled = true, state = state)
        val b = guardSpec(spec, enabled = true, state = state)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFalse(a == guardSpec(PivotSpec(10f), enabled = true, state = state))
    }

    @Test
    @Suppress("DEPRECATION")
    fun `the animation spec is the upstream one`() {
        val spec = PivotSpec(10f)
        assertSame(spec.animation, guardSpec(spec, enabled = true, state = XrHoverScrollState()).scrollAnimationSpec)
    }

    @Test
    fun `the singleton is identity outside xr and starts inactive`() {
        val spec = PivotSpec(10f)
        assertEquals(!XrFeaturePolicy.isXr, XrHoverScrollGuard.guard(spec) === spec)
        assertFalse(XrHoverScrollGuard.active)
    }

    @Test
    fun `production hover has no dwell - the first hover over a target focuses it`() {
        assertEquals(0L, XrHoverFocusPolicy.DWELL_MS)
        val p = XrHoverFocusPolicy(slopPx = 10f, intentPx = 50f, dwellMs = XrHoverFocusPolicy.DWELL_MS)
        assertEquals("a", p.onHover(100f, 100f, 0L, anchorContentMoved = false, resolve = { "a" }))
        assertNull(p.dwellDeadlineMs)
        p.onPointerFocus(100f, 100f)
        // Border jitter within the slop never flips focus to the neighbour, even without a dwell.
        assertNull(p.onHover(104f, 100f, 10L, anchorContentMoved = false, resolve = { "b" }))
        assertNull(p.onHover(97f, 100f, 20L, anchorContentMoved = false, resolve = { "b" }))
        // A real move past the slop focuses the neighbour at once.
        assertEquals("b", p.onHover(115f, 100f, 30L, anchorContentMoved = false, resolve = { "b" }))
    }
}

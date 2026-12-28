package com.nuvio.tv.xr.pointer

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import com.nuvio.tv.xr.XrFeaturePolicy

/**
 * Hover scroll guard (hook H21).
 *
 * Upstream lists scroll the focused item to a pivot through custom [BringIntoViewSpec]s, and Compose's `focusable` asks
 * for bring-into-view on every focus gain. A hover focus would therefore scroll the row under a still pointer, the next
 * card would take hover focus, and the row would run to its end.
 *
 * While the current focus came from hover, every spec wrapped by [guard] answers "no scroll needed". Upstream code that
 * scrolls on focus by itself checks [active]. The flag is set by [onHoverFocus] and cleared by any key and the start of
 * a touch gesture ([onNonHoverInput]); stick/wheel scrolls leave it as is. Outside xr nothing sets it and [guard] is
 * the identity. Main thread only.
 */
object XrHoverScrollGuard {
    private val state = XrHoverScrollState()

    /** True while the focused node got its focus from hover; upstream focus-driven scrolls skip themselves. */
    val active: Boolean
        get() = state.active

    /** Wraps an upstream [BringIntoViewSpec] (hook H21); returns [spec] itself outside xr. */
    fun guard(spec: BringIntoViewSpec): BringIntoViewSpec = guardSpec(spec, XrFeaturePolicy.isXr, state)

    /** The tap layer is about to move focus to the node under a hovering pointer. */
    internal fun onHoverFocus() = state.onHoverFocus()

    /** A key or the start of a touch gesture: focus changes from here on scroll as upstream intends. */
    internal fun onNonHoverInput() = state.onNonHoverInput()
}

/** The guard's flag, separate from the singleton so JVM tests own their instance. */
internal class XrHoverScrollState {
    var active: Boolean = false
        private set

    fun onHoverFocus() {
        active = true
    }

    fun onNonHoverInput() {
        active = false
    }
}

/**
 * [spec] guarded by [state], or [spec] itself when [enabled] is false or it is already guarded (nested
 * providers often re-provide the inherited, already guarded spec).
 */
internal fun guardSpec(spec: BringIntoViewSpec, enabled: Boolean, state: XrHoverScrollState): BringIntoViewSpec =
    if (!enabled || spec is XrHoverGuardedBringIntoViewSpec) spec else XrHoverGuardedBringIntoViewSpec(spec, state)

/**
 * Delegates to [delegate] unless [state] is active, then reports no scroll. A data class on purpose: hook sites
 * wrap on every recomposition, and equal wrappers of the same spec keep `LocalBringIntoViewSpec` unchanged, so
 * nothing below the provider is invalidated.
 */
@OptIn(ExperimentalFoundationApi::class)
internal data class XrHoverGuardedBringIntoViewSpec(
    val delegate: BringIntoViewSpec,
    private val state: XrHoverScrollState,
) : BringIntoViewSpec {
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override val scrollAnimationSpec: AnimationSpec<Float>
        get() = delegate.scrollAnimationSpec

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        if (state.active) 0f else delegate.calculateScrollDistance(offset, size, containerSize)
}

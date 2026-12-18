package com.nuvio.tv.xr.pointer

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import com.nuvio.tv.xr.XrFeaturePolicy

/**
 * NuvioXR hover scroll guard (task P1.4e, hook H21; notes:UPSTREAM_HOOKS "H21 sites").
 *
 * Upstream lists scroll the focused item to a pivot (row start, row header inset, viewport centre) through
 * custom [BringIntoViewSpec]s, and Compose's `focusable` asks for bring-into-view on every focus gain. A hover
 * focus therefore scrolled the row under a still pointer, the next card under it took hover focus and the
 * row ran to its end (device session 2b, R1).
 *
 * While the current focus came from hover, every spec wrapped by [guard] answers "no scroll needed", so the
 * bring-into-view request ends at once and nothing moves; hover only changes what is highlighted. Upstream
 * code that scrolls on focus by itself checks [active] (the H21 scroll sites).
 *
 * The flag is set by a hover focus ([onHoverFocus]) and cleared by input that moves focus in other ways: any
 * key (D-pad, select, back; real or synthetic) and the start of a touch gesture (a tap may focus and click,
 * which scrolls as before) ([onNonHoverInput]). Stick/wheel scrolls (P1.4d) never move focus and leave it as
 * is. Outside the xr flavor nothing calls [onHoverFocus], so [active] stays false and [guard] is the identity.
 * Main thread only.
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

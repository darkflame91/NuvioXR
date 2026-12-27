package com.nuvio.tv.xr.pointer

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.xr.XrFeaturePolicy

/**
 * Connects the tap layer to the player controls (task P1.3, hook H20). While the player screen is composed
 * in xr it registers [Handler]; the tap layer of the activity window calls [onPointerActivity] for every
 * touch/hover and for stick/wheel scrolling (P1.4d, at most every 250 ms), [onBackgroundTap] for a tap that
 * hit nothing clickable and [onFocusedSelect] for a tap or long press that selected the focused control after
 * D-pad navigation (P1.4c). Reuses the player's own `OnToggleControls` event and `scheduleHideControls()`,
 * so timing and animation are upstream's.
 *
 * P2.4: while bound it also attaches the ViewModel to [com.nuvio.tv.xr.player.XrPlayerControlsLink] (immersive
 * controls panel).
 */
object XrPlayerPointerBridge {
    interface Handler {
        fun onPointerActivity()
        fun onBackgroundTap()
        fun onFocusedSelect()
        fun onKeyActivity()
        fun onHiddenByBack()
    }

    private const val QUIET_AFTER_HIDE_MS = 1_000L

    @Volatile
    private var handler: Handler? = null

    internal fun onPointerActivity() {
        handler?.onPointerActivity()
    }

    internal fun onBackgroundTap() {
        handler?.onBackgroundTap()
    }

    /** P1.4c: a tap/long press became a select of the focused control: keep the controls up, never toggle them. */
    internal fun onFocusedSelect() {
        handler?.onFocusedSelect()
    }

    /** Theater: a key shows the controls, also within the quiet time. */
    internal fun onKeyActivity() {
        handler?.onKeyActivity()
    }

    /** P2.14, theater: BACK hides the controls: as after a tap, a moving pointer does not bring them straight back. */
    internal fun onHiddenByBack() {
        handler?.onHiddenByBack()
    }

    internal fun register(h: Handler) {
        handler = h
    }

    internal fun unregister(h: Handler) {
        if (handler === h) handler = null
    }

    /** Pure rule: a panel, dialog or the pause overlay (it dismisses itself on the replayed tap) owns the screen, so pointer activity must not touch the controls. */
    internal fun overlayOpen(s: PlayerUiState): Boolean =
        s.showPauseOverlay || s.showEpisodesPanel || s.showSourcesPanel || s.showPartyPanel || s.showChaptersPanel ||
            s.showAudioOverlay || s.showSubtitleOverlay || s.showSubtitleStylePanel ||
            s.showSpeedDialog || s.showDiscTitlesDialog || s.showSubtitleDelayOverlay ||
            s.showSubtitleTimingDialog || s.showMoreDialog || s.showStreamInfoOverlay ||
            s.error != null ||
            com.nuvio.tv.xr.player.XrPlayerPrompts.endPromptEpisode(s) != null  // RV7: the question covers the controls

    /** Hook H20 (one line in `PlayerScreen`). No-op outside xr. */
    @Composable
    fun Bind(viewModel: PlayerViewModel, uiState: PlayerUiState) {
        if (!XrFeaturePolicy.isXr) return
        DisposableEffect(viewModel) {
            val h = object : Handler {
                private var quietUntil = 0L

                override fun onPointerActivity() {
                    val s = viewModel.uiState.value
                    if (overlayOpen(s) || SystemClock.uptimeMillis() < quietUntil) return
                    if (s.showControls) viewModel.scheduleHideControls()
                    else viewModel.onEvent(PlayerEvent.OnToggleControls)
                }

                override fun onBackgroundTap() {
                    val s = viewModel.uiState.value
                    if (overlayOpen(s)) return
                    // Hiding by tap: ignore hover jitter for a moment so the controls don't pop straight back.
                    if (s.showControls) quietUntil = SystemClock.uptimeMillis() + QUIET_AFTER_HIDE_MS
                    viewModel.onEvent(PlayerEvent.OnToggleControls)
                }

                override fun onKeyActivity() {
                    quietUntil = 0L
                    onPointerActivity()
                }

                override fun onHiddenByBack() {
                    quietUntil = SystemClock.uptimeMillis() + QUIET_AFTER_HIDE_MS
                }

                override fun onFocusedSelect() {
                    val s = viewModel.uiState.value
                    if (!overlayOpen(s) && s.showControls) viewModel.scheduleHideControls()
                }
            }
            register(h)
            // P2.4: the same lifetime publishes the live player to the immersive controls panel (seam for P2.6).
            com.nuvio.tv.xr.player.XrPlayerControlsLink.attach(viewModel)
            onDispose {
                unregister(h)
                com.nuvio.tv.xr.player.XrPlayerControlsLink.detach(viewModel)
            }
        }
    }
}

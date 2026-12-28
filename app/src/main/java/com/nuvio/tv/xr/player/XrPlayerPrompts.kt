package com.nuvio.tv.xr.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.ui.screens.player.NextEpisodeEndPromptOverlay
import com.nuvio.tv.ui.screens.player.NextEpisodeInfo
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.PostPlayOverlay
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import com.nuvio.tv.ui.screens.player.showEpisodeAutoPlayLoadingOverlay

/**
 * P2.11: what the player shows around the end of a stream, for the theater (D72; ARCHITECTURE-handoff.md §2.3).
 *
 * Upstream decides these with plain values inside `PlayerScreen`'s composition, which stands still behind the theater, so
 * the rules are repeated here on the live state (check at every upstream merge: UPSTREAM_HOOKS "Upstream inputs reused in
 * place"). Countdowns and the switch to the next episode run in the player's ViewModel, never here, so they happen once.
 */
object XrPlayerPrompts {

    /** Where the film is while the post-play recommendation page may cover the player. */
    enum class FilmPlace { SCREEN, WINDOW, HIDDEN }

    fun filmPlace(r: PostPlayRecommendationUiState): FilmPlace = when {
        !r.isVisible -> FilmPlace.SCREEN
        r.isTrailerPlaying || r.hasAutoPlayedTrailer -> FilmPlace.HIDDEN
        else -> FilmPlace.WINDOW
    }

    /** Upstream's "play the next episode?" question (`shouldConfirmNextEpisodeOnEnd`): the episode it asks about, or null. */
    fun endPromptEpisode(s: PlayerUiState): NextEpisodeInfo? = s.nextEpisode?.takeIf {
        s.playbackEnded && s.error == null &&
            (s.streamAutoPlayMode != StreamAutoPlayMode.MANUAL || s.streamAutoPlayPreferBingeGroupForNextEpisode) &&
            !s.streamAutoPlayNextEpisodeEnabled &&
            it.hasAired && !(it.released.isNullOrBlank() && it.available == false)
    }

    /**
     * True when upstream is about to leave the player by itself (the exit `LaunchedEffect` of `PlayerScreen`): a natural
     * end without anything left to show, or the still-watching prompt was refused. Everything else stays in the player,
     * and so in VR.
     */
    fun leavesPlayer(s: PlayerUiState, r: PostPlayRecommendationUiState): Boolean =
        s.pendingExitReason != null ||
            (s.playbackEnded && s.error == null && s.postPlayMode?.blocksNaturalCompletion() != true &&
                !r.blocksNaturalCompletion && endPromptEpisode(s) == null)

    /** Upstream's `postPlayOverlayMode`: the next-episode card or the still-watching prompt, unless something covers it. */
    fun cardMode(s: PlayerUiState, r: PostPlayRecommendationUiState): PostPlayMode? = s.postPlayMode?.takeIf {
        s.error == null && !r.isVisible && r.recommendation == null && endPromptEpisode(s) == null &&
            !loading(s, r) && !s.showPauseOverlay && !s.showStreamInfoOverlay && !sidePanelOpen(s) &&
            !s.showAudioOverlay && !s.showSubtitleOverlay && !s.showSubtitleDelayOverlay && !s.showSubtitleTimingDialog &&
            !s.showSpeedDialog && !s.showDiscTitlesDialog && !s.showMoreDialog
    }

    /** The full-screen loading page (first start, source change, search for the next episode's source). */
    fun loading(s: PlayerUiState, r: PostPlayRecommendationUiState): Boolean =
        (s.showLoadingOverlay || s.showEpisodeAutoPlayLoadingOverlay) && s.error == null && !r.isVisible

    fun sidePanelOpen(s: PlayerUiState): Boolean =
        s.showEpisodesPanel || s.showSourcesPanel || s.showChaptersPanel || s.showPartyPanel || s.showSubtitleStylePanel

    /** Something other than the controls owns the player: keys and the pointer belong to it, the controls are hidden. */
    fun modalOpen(s: PlayerUiState, r: PostPlayRecommendationUiState): Boolean =
        s.error != null || r.isVisible || loading(s, r) || endPromptEpisode(s) != null ||
            cardMode(s, r) is PostPlayMode.StillWatching ||
            sidePanelOpen(s) || s.showSpeedDialog || s.showDiscTitlesDialog ||
            XrSubtitleTiming.stripOpen(s) || XrSubtitleTiming.lineSyncOpen(s) ||
            s.showAudioOverlay || s.showSubtitleOverlay || s.showStreamInfoOverlay || s.showPauseOverlay

    /** The rebuffering spinner: shows, but takes no input. */
    fun buffering(s: PlayerUiState): Boolean = s.isBuffering && !s.showLoadingOverlay && s.error == null

    /** The next-episode card can be started with OK while the controls are hidden (it holds the focus then, as in 2D). */
    fun cardTakesSelect(s: PlayerUiState, r: PostPlayRecommendationUiState): Boolean =
        !s.showControls && (cardMode(s, r) as? PostPlayMode.AutoPlay)?.nextEpisode?.hasAired == true

    /** The next-episode card is on the panel. Snapshot state, main thread. */
    internal var cardShown by mutableStateOf(false)
        private set

    /** The theater's card; UP in the controls aims here ([XrPlayerControlsSlot.upTarget]). Attached on the panel only. */
    internal val cardFocus = FocusRequester()

    /**
     * The prompts of the panel, over the controls. Upstream's own composables; "yes" to the next episode switches in place
     * (the 2D player goes through the stream page, which is outside the player), "no" and the exits use upstream's back.
     */
    @Composable
    fun Content(viewModel: PlayerViewModel, s: PlayerUiState, r: PostPlayRecommendationUiState) {
        val card = cardMode(s, r)
        SideEffect { cardShown = card is PostPlayMode.AutoPlay }
        DisposableEffect(Unit) { onDispose { cardShown = false } }
        XrSubtitleTiming.Content(viewModel, s)
        // As with the skip button: A pauses, not "next episode", right after a key brought up the controls.
        var cardFocused by remember { mutableStateOf(false) }
        XrSkipPrompt.LetGoEffect(s.showControls) { cardFocused }
        Box(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 26.dp, bottom = if (s.showControls) 122.dp else 30.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // P6.8c: the card starts the next episode by itself; a bare hand has no BACK to stop that.
                if (card is PostPlayMode.AutoPlay) {
                    XrPanelTextScale { XrMenuExit.LeaveButton({ viewModel.onEvent(PlayerEvent.OnDismissNextEpisodeCard) }) }
                }
                PostPlayOverlay(
                    mode = card,
                    controlsVisible = s.showControls,
                    blurUnwatchedEpisodes = s.blurUnwatchedEpisodes,
                    nextEpisodeFocusRequester = cardFocus,
                    // DOWN finds the seek bar by itself: it lies across the panel's width under the card. Upstream's requester for it
                    // is attached in the 2D window too, so it must not be aimed at from here.
                    progressBarFocusRequester = null,
                    leftFocusRequester = if (XrSkipPrompt.shown) XrSkipPrompt.focusRequester else null,
                    onPlayNext = { viewModel.onEvent(PlayerEvent.OnPlayNextEpisode) },
                    onContinueStillWatching = { viewModel.onEvent(PlayerEvent.OnStillWatchingContinue) },
                    onDismissStillWatching = { viewModel.onEvent(PlayerEvent.OnDismissStillWatchingPrompt) },
                    modifier = Modifier.onFocusChanged { cardFocused = it.hasFocus },
                )
            }
            endPromptEpisode(s)?.let { next ->
                NextEpisodeEndPromptOverlay(
                    nextEpisode = next,
                    onContinue = { viewModel.onEvent(PlayerEvent.OnPlayNextEpisode) },
                    onReturnToDetails = { XrPlayerControlsLink.onBack(click = true) },
                )
            }
        }
    }
}

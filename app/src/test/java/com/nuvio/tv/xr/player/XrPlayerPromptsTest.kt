package com.nuvio.tv.xr.player

import android.view.KeyEvent
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.ui.screens.player.NextEpisodeInfo
import com.nuvio.tv.ui.screens.player.PlayerExitReason
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.PostPlayRecommendation
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** P2.11 (D72): which player states stay in VR, leave it, or show what in the theater. */
class XrPlayerPromptsTest {
    private val next = NextEpisodeInfo(
        videoId = "v", season = 1, episode = 2, title = "t", thumbnail = null, overview = null, released = "2020-01-01",
        hasAired = true, unairedMessage = null,
    )
    private val none = PostPlayRecommendationUiState()
    private val playing = PlayerUiState(showLoadingOverlay = false, isBuffering = false)
    private val ended = playing.copy(playbackEnded = true)

    /** Automatic source choice without automatic next episode: upstream asks at the end. */
    private val asks = ended.copy(
        nextEpisode = next, streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM, streamAutoPlayNextEpisodeEnabled = false,
    )
    private val film = PostPlayRecommendation(
        id = "r", contentType = "movie", title = "t", poster = null, backdrop = null, logo = null, description = null,
        releaseInfo = null, rating = null, genres = emptyList(), runtime = null,
    )
    private val page = PostPlayRecommendationUiState(recommendation = film, isVisible = true)

    @Test
    fun `VR is left at a natural end with nothing left to show and after a refused still-watching prompt`() {
        assertTrue(XrPlayerPrompts.leavesPlayer(ended, none))
        assertTrue(XrPlayerPrompts.leavesPlayer(playing.copy(pendingExitReason = PlayerExitReason.StillWatchingPrompt), none))
        // Manual source choice: the next episode starts on the stream page, which is not the player.
        assertTrue(XrPlayerPrompts.leavesPlayer(asks.copy(streamAutoPlayMode = StreamAutoPlayMode.MANUAL), none))
    }

    @Test
    fun `VR stays for everything the 2D player shows inside itself`() {
        val stays = mapOf(
            "playing" to (playing to none),
            "error" to (playing.copy(error = "x") to none),
            "error at the end" to (ended.copy(error = "x") to none),
            "next episode question" to (asks to none),
            "next episode search" to (ended.copy(postPlayMode = PostPlayMode.AutoPlay(next, searching = true)) to none),
            "still watching" to (ended.copy(postPlayMode = PostPlayMode.StillWatching(next)) to none),
            "still watching, playing" to (playing.copy(postPlayMode = PostPlayMode.StillWatching(next)) to none),
            "recommendation page" to (ended to page),
            "recommendation loading" to (ended to PostPlayRecommendationUiState(isLoadingRecommendation = true)),
            "loading" to (playing.copy(showLoadingOverlay = true) to none),
            "sources" to (playing.copy(showSourcesPanel = true) to none),
        )
        stays.forEach { (name, v) -> assertFalse(XrPlayerPrompts.leavesPlayer(v.first, v.second), name) }
    }

    @Test
    fun `the end question follows upstream's conditions`() {
        assertNotNull(XrPlayerPrompts.endPromptEpisode(asks))
        assertNotNull(XrPlayerPrompts.endPromptEpisode(
            asks.copy(streamAutoPlayMode = StreamAutoPlayMode.MANUAL, streamAutoPlayPreferBingeGroupForNextEpisode = true)))
        listOf(
            asks.copy(playbackEnded = false), asks.copy(error = "x"), asks.copy(nextEpisode = null),
            asks.copy(streamAutoPlayNextEpisodeEnabled = true), asks.copy(streamAutoPlayMode = StreamAutoPlayMode.MANUAL),
            asks.copy(nextEpisode = next.copy(hasAired = false)),
            asks.copy(nextEpisode = next.copy(released = null, available = false)),
        ).forEachIndexed { i, s -> assertNull(XrPlayerPrompts.endPromptEpisode(s), "case $i") }
    }

    @Test
    fun `the card and the still-watching prompt hide under everything that covers them in 2D`() {
        val card = playing.copy(postPlayMode = PostPlayMode.AutoPlay(next))
        assertNotNull(XrPlayerPrompts.cardMode(card, none))
        assertNotNull(XrPlayerPrompts.cardMode(card.copy(showControls = true), none))
        listOf(
            card.copy(error = "x"), card.copy(showLoadingOverlay = true), card.copy(showPauseOverlay = true),
            card.copy(showStreamInfoOverlay = true), card.copy(showEpisodesPanel = true), card.copy(showSourcesPanel = true),
            card.copy(showChaptersPanel = true), card.copy(showPartyPanel = true), card.copy(showAudioOverlay = true),
            card.copy(showSubtitleOverlay = true), card.copy(showSpeedDialog = true), card.copy(showDiscTitlesDialog = true),
            card.copy(showMoreDialog = true),
        ).forEachIndexed { i, s -> assertNull(XrPlayerPrompts.cardMode(s, none), "case $i") }
        assertNull(XrPlayerPrompts.cardMode(card, page))
    }

    @Test
    fun `error, loading, panels and prompts own the panel and hide the controls`() {
        val base = playing.copy(showControls = true)
        listOf(
            base.copy(error = "x") to none, base.copy(showLoadingOverlay = true) to none,
            base.copy(showEpisodesPanel = true) to none, base.copy(showSourcesPanel = true) to none,
            base.copy(showSpeedDialog = true) to none, base to page,
            base.copy(postPlayMode = PostPlayMode.StillWatching(next)) to none, asks.copy(showControls = true) to none,
        ).forEachIndexed { i, (s, r) ->
            assertTrue(XrPlayerControlsLink.overlayVisible(s, r), "overlay $i")
            assertFalse(XrPlayerControlsLink.controlsVisible(s, r), "controls $i")
        }
        assertFalse(XrPlayerControlsLink.overlayVisible(base, none))
        assertTrue(XrPlayerControlsLink.controlsVisible(base, none))
        // The card and the spinner cover nothing.
        assertFalse(XrPlayerControlsLink.overlayVisible(base.copy(postPlayMode = PostPlayMode.AutoPlay(next)), none))
        assertFalse(XrPlayerControlsLink.overlayVisible(base.copy(isBuffering = true), none))
    }

    @Test
    fun `with hidden controls only OK reaches the next-episode card, everything reaches a prompt`() {
        val ok = KeyEvent.KEYCODE_DPAD_CENTER
        val left = KeyEvent.KEYCODE_DPAD_LEFT
        fun takes(key: Int, s: PlayerUiState, r: PostPlayRecommendationUiState = none) =
            XrPlayerControlsLink.panelTakesKey(key, s, r)
        val hidden = playing.copy(showControls = false)
        assertFalse(takes(ok, hidden))
        assertFalse(takes(left, hidden))
        val card = hidden.copy(postPlayMode = PostPlayMode.AutoPlay(next))
        assertTrue(takes(ok, card))
        assertFalse(takes(left, card))
        assertFalse(takes(ok, hidden.copy(postPlayMode = PostPlayMode.AutoPlay(next.copy(hasAired = false)))))
        assertTrue(takes(left, card.copy(showControls = true)))
        assertTrue(takes(left, hidden.copy(postPlayMode = PostPlayMode.StillWatching(next))))
        assertTrue(takes(left, hidden.copy(error = "x")))
        assertTrue(takes(left, hidden, page))
    }

    @Test
    fun `back runs the player's own logic while something is open, else returns to the window`() {
        assertTrue(XrPlayerControlsLink.backLeavesPlayer(playing.copy(showControls = false), none))
        assertFalse(XrPlayerControlsLink.backLeavesPlayer(playing.copy(showControls = false), page))
        assertFalse(XrPlayerControlsLink.backLeavesPlayer(playing.copy(error = "x"), none))
        assertFalse(XrPlayerControlsLink.backLeavesPlayer(asks, none))
    }

    @Test
    fun `the film moves to the small window with the recommendation page and is gone for a trailer`() {
        assertEquals(XrPlayerPrompts.FilmPlace.SCREEN, XrPlayerPrompts.filmPlace(none))
        assertEquals(XrPlayerPrompts.FilmPlace.SCREEN, XrPlayerPrompts.filmPlace(page.copy(isVisible = false)))
        assertEquals(XrPlayerPrompts.FilmPlace.WINDOW, XrPlayerPrompts.filmPlace(page))
        assertEquals(XrPlayerPrompts.FilmPlace.HIDDEN, XrPlayerPrompts.filmPlace(page.copy(isTrailerPlaying = true)))
        assertEquals(XrPlayerPrompts.FilmPlace.HIDDEN, XrPlayerPrompts.filmPlace(page.copy(hasAutoPlayedTrailer = true)))
    }
}

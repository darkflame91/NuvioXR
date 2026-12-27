package com.nuvio.tv.xr.player

import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.ui.screens.player.NextEpisodeInfo
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import com.nuvio.tv.xr.player.XrMenuExit.Button
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P6.8c: how a hand without a BACK button leaves what the player can open. */
class XrMenuExitTest {
    private val playing = PlayerUiState(showLoadingOverlay = false, showControls = true, currentStreamUrl = "http://x/film")
    private val none = PostPlayRecommendationUiState()
    private val next = NextEpisodeInfo(
        videoId = "v", season = 1, episode = 2, title = "t", thumbnail = null, overview = null, released = null,
        hasAired = true, unairedMessage = null,
    )

    private fun closes(s: PlayerUiState, r: PostPlayRecommendationUiState = none, view: Boolean = false, dialog: Boolean = false) =
        XrMenuExit.closesOutside(s, r, view, dialog)

    private fun button(s: PlayerUiState, r: PostPlayRecommendationUiState = none, view: Boolean = false, dialog: Boolean = false) =
        XrMenuExit.button(s, r, view, dialog)

    private val menus = mapOf(
        "audio" to playing.copy(showAudioOverlay = true),
        "subtitles" to playing.copy(showSubtitleOverlay = true),
        "info" to playing.copy(showStreamInfoOverlay = true),
        "style" to playing.copy(showSubtitleStylePanel = true),
        "delay" to playing.copy(showSubtitleDelayOverlay = true),
        "line sync" to playing.copy(showSubtitleTimingDialog = true),
        "sources" to playing.copy(showSourcesPanel = true),
        "episodes" to playing.copy(showEpisodesPanel = true),
        "an episode's sources" to playing.copy(showEpisodesPanel = true, showEpisodeStreams = true),
        "chapters" to playing.copy(showChaptersPanel = true),
        "party" to playing.copy(showPartyPanel = true),
    )

    @Test
    fun `a click beside every menu closes it, and BACK there never leaves the player`() {
        for ((name, s) in menus) {
            assertTrue(closes(s), name)
            assertFalse(XrPlayerControlsLink.backLeavesPlayer(s), name)
        }
        assertTrue(closes(playing, view = true), "view menu")
        assertTrue(closes(playing, dialog = true), "speed, disc titles and other dialogs")
    }

    @Test
    fun `a click never does what BACK does where that leaves the player`() {
        assertFalse(closes(playing), "the controls: a click beside them hides them")
        assertFalse(closes(playing.copy(error = "x", showAudioOverlay = true)))
        assertFalse(closes(playing.copy(showLoadingOverlay = true, showSubtitleOverlay = true)))
        assertFalse(closes(playing.copy(showSourcesPanel = true, currentStreamUrl = null)))
        assertFalse(closes(playing.copy(showPauseOverlay = true)), "upstream closes it on any click")
        assertFalse(closes(playing.copy(postPlayMode = PostPlayMode.StillWatching(next, countdownSec = 9))))
        assertFalse(closes(asking))
        for (r in listOf(none.copy(isVisible = true), none.copy(isLoadingRecommendation = true))) {
            assertFalse(closes(menus.getValue("audio"), r))
        }
    }

    private val asking = playing.copy(
        playbackEnded = true, nextEpisode = next, streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM,
        streamAutoPlayNextEpisodeEnabled = false,
    )

    @Test
    fun `what has no button of its own gets one`() {
        for (name in listOf("audio", "subtitles", "info")) assertEquals(Button.CLOSE, button(menus.getValue(name)), name)
        assertEquals(Button.CLOSE, button(playing.copy(showPauseOverlay = true)))
        assertEquals(Button.CLOSE_UNDER_STYLE_PANEL, button(menus.getValue("style")))
        assertEquals(Button.BACK, button(playing.copy(showLoadingOverlay = true)))
        assertEquals(Button.BACK, button(playing, none.copy(isVisible = true)))
    }

    @Test
    fun `no second button where there is one`() {
        for (name in listOf("delay", "line sync", "sources", "episodes", "chapters", "party")) {
            assertEquals(Button.NONE, button(menus.getValue(name)), name)
        }
        assertEquals(Button.NONE, button(playing))
        assertEquals(Button.NONE, button(playing, view = true))
        assertEquals(Button.NONE, button(playing, dialog = true))
        assertEquals(Button.NONE, button(playing.copy(error = "x")))
        assertEquals(Button.NONE, button(asking))
        assertEquals(Button.NONE, button(playing.copy(postPlayMode = PostPlayMode.StillWatching(next, countdownSec = 9))))
        assertEquals(Button.NONE, button(playing.copy(postPlayMode = PostPlayMode.AutoPlay(nextEpisode = next))), "on the card")
    }
}

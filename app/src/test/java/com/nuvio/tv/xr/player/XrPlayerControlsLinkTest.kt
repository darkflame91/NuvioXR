package com.nuvio.tv.xr.player

import com.nuvio.tv.ui.screens.player.NextEpisodeInfo
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import com.nuvio.tv.ui.screens.player.TrackInfo
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.xr.player.XrPlayerControlsLink.ExitRoute
import com.nuvio.tv.xr.player.XrPlayerControlsSlot.UpTarget
import com.nuvio.tv.xr.pointer.XrPlayerPointerBridge
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P2.4: the panel's show/hide rule mirrors upstream's `playerControlsVisible` in `PlayerScreen`. */
class XrPlayerControlsLinkTest {

    private val visible = PlayerUiState(showControls = true, showLoadingOverlay = false)
    private val next = NextEpisodeInfo(
        videoId = "v", season = 1, episode = 2, title = "t", thumbnail = null, overview = null, released = null,
        hasAired = true, unairedMessage = null,
    )

    @Test
    fun `RV7 back means no to the end question, whatever the controls flag, and the pointer leaves the controls alone`() {
        val asking = PlayerUiState(
            showLoadingOverlay = false, playbackEnded = true, nextEpisode = next,
            streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM, streamAutoPlayNextEpisodeEnabled = false,
        )
        val none = PostPlayRecommendationUiState()
        for (s in listOf(asking, asking.copy(showControls = true))) {
            assertTrue(XrPlayerControlsLink.endPromptRefused(s, none))
            assertTrue(XrPlayerPointerBridge.overlayOpen(s))
        }
        // Upstream's recommendation page comes before the question in `handleBackPress`.
        assertFalse(XrPlayerControlsLink.endPromptRefused(asking, none.copy(isVisible = true)))
        assertFalse(XrPlayerControlsLink.endPromptRefused(asking, none.copy(isLoadingRecommendation = true)))
        val playing = asking.copy(playbackEnded = false)
        assertFalse(XrPlayerControlsLink.endPromptRefused(playing, none))
        assertFalse(XrPlayerPointerBridge.overlayOpen(playing))
    }

    @Test
    fun `P2_12 the exit button leaves the player at once, with controls, menus or panels open`() {
        val none = PostPlayRecommendationUiState()
        val card = PostPlayMode.AutoPlay(nextEpisode = next)
        for (s in listOf(visible, visible.copy(showControls = false), visible.copy(showMoreDialog = true),
            visible.copy(showSourcesPanel = true), visible.copy(showPauseOverlay = true), visible.copy(postPlayMode = card))
        ) assertEquals(ExitRoute.PLAYER, XrPlayerControlsLink.exitRoute(s, none, left = false))
        // Upstream's order in `handleBackPress`: the recommendation page leaves the plain way, whatever is under it.
        for (r in listOf(none.copy(isVisible = true), none.copy(isLoadingRecommendation = true))) {
            assertEquals(ExitRoute.PLAYER, XrPlayerControlsLink.exitRoute(visible.copy(error = "x"), r, left = false))
        }
    }

    @Test
    fun `P2_12 the exit button takes upstream's error exit and the no of the end question, and works once`() {
        val none = PostPlayRecommendationUiState()
        val asking = visible.copy(
            playbackEnded = true, nextEpisode = next,
            streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM, streamAutoPlayNextEpisodeEnabled = false,
        )
        assertEquals(ExitRoute.ERROR, XrPlayerControlsLink.exitRoute(visible.copy(error = "x"), none, left = false))
        assertEquals(ExitRoute.END_PROMPT, XrPlayerControlsLink.exitRoute(asking, none, left = false))
        for (s in listOf(visible, visible.copy(error = "x"), asking)) {
            assertEquals(ExitRoute.NONE, XrPlayerControlsLink.exitRoute(s, none, left = true))
        }
    }

    @Test
    fun `P2_12 up from the seek bar goes to the skip button, else to the next-episode card`() {
        assertEquals(UpTarget.SKIP, XrPlayerControlsSlot.upFrom(skipShown = true, cardShown = true))
        assertEquals(UpTarget.SKIP, XrPlayerControlsSlot.upFrom(skipShown = true, cardShown = false))
        assertEquals(UpTarget.CARD, XrPlayerControlsSlot.upFrom(skipShown = false, cardShown = true))
        assertEquals(UpTarget.NONE, XrPlayerControlsSlot.upFrom(skipShown = false, cardShown = false))
    }

    @Test
    fun `controls show when the player shows them and nothing covers them`() {
        assertTrue(XrPlayerControlsLink.controlsVisible(visible))
        assertFalse(XrPlayerControlsLink.controlsVisible(visible.copy(showControls = false)))
    }

    @Test
    fun `errors, loading and the pause overlay hide the controls`() {
        assertFalse(XrPlayerControlsLink.controlsVisible(visible.copy(error = "x")))
        assertFalse(XrPlayerControlsLink.controlsVisible(visible.copy(showLoadingOverlay = true)))
        assertFalse(XrPlayerControlsLink.controlsVisible(visible.copy(showPauseOverlay = true)))
    }

    @Test
    fun `panels and dialogs that replace the controls hide them`() {
        val covering = listOf(
            visible.copy(showStreamInfoOverlay = true),
            visible.copy(showSubtitleStylePanel = true),
            visible.copy(showSubtitleDelayOverlay = true),
            visible.copy(showEpisodesPanel = true),
            visible.copy(showSourcesPanel = true),
            visible.copy(showChaptersPanel = true),
            visible.copy(showPartyPanel = true),
            visible.copy(showAudioOverlay = true),
            visible.copy(showSubtitleOverlay = true),
            visible.copy(showSpeedDialog = true),
            visible.copy(showDiscTitlesDialog = true),
        )
        covering.forEachIndexed { i, s -> assertFalse(XrPlayerControlsLink.controlsVisible(s), "case $i") }
    }

    @Test
    fun `the more-actions row keeps the controls, still-watching hides them`() {
        assertTrue(XrPlayerControlsLink.controlsVisible(visible.copy(showMoreDialog = true)))
        assertTrue(XrPlayerControlsLink.controlsVisible(visible.copy(postPlayMode = PostPlayMode.AutoPlay(next))))
        assertFalse(XrPlayerControlsLink.controlsVisible(visible.copy(postPlayMode = PostPlayMode.StillWatching(next))))
    }

    @Test
    fun `the empty subtitle menu asks the addons again, only when nothing is listed or loading`() {
        val open = PlayerUiState(showSubtitleOverlay = true)
        assertTrue(XrPlayerControlsSlot.shouldRefetchSubtitles(open))
        assertFalse(XrPlayerControlsSlot.shouldRefetchSubtitles(PlayerUiState()))
        assertFalse(XrPlayerControlsSlot.shouldRefetchSubtitles(open.copy(isLoadingAddonSubtitles = true)))
        assertFalse(XrPlayerControlsSlot.shouldRefetchSubtitles(
            open.copy(subtitleTracks = listOf(TrackInfo(index = 0, name = "English", language = "en")))))
    }

    @Test
    fun `P5_2 what of the panel takes the pointer in front of VR video`() {
        assertEquals(0f, XrPlayerControlsSlot.vrHitTop(controlsShown = false, wholePanel = true, barTop = 0.6f))
        assertEquals(0f, XrPlayerControlsSlot.vrHitTop(controlsShown = true, wholePanel = true, barTop = 0.6f))
        assertEquals(0.6f, XrPlayerControlsSlot.vrHitTop(controlsShown = true, wholePanel = false, barTop = 0.6f))
        assertTrue(XrPlayerControlsSlot.vrHitTop(controlsShown = false, wholePanel = false, barTop = 0.6f) > 1f)
        // D103: the skip button, above the bar or alone.
        assertEquals(0.5f, XrPlayerControlsSlot.vrHitTop(controlsShown = true, wholePanel = false, barTop = 0.6f, skipTop = 0.5f))
        assertEquals(0.5f, XrPlayerControlsSlot.vrHitTop(controlsShown = false, wholePanel = false, barTop = 0.6f, skipTop = 0.5f))
    }
}

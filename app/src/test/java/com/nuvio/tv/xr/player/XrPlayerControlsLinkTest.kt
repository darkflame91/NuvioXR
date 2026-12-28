package com.nuvio.tv.xr.player

import android.view.KeyEvent
import com.nuvio.tv.ui.screens.player.NextEpisodeInfo
import com.nuvio.tv.ui.screens.player.PlayerExitReason
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import com.nuvio.tv.ui.screens.player.TrackInfo
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.xr.player.XrPlayerControlsLink.BackStep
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

    private val none = PostPlayRecommendationUiState()
    private val hidden = visible.copy(showControls = false)
    private val asking = hidden.copy(
        playbackEnded = true, nextEpisode = next,
        streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM, streamAutoPlayNextEpisodeEnabled = false,
    )
    private val searching = PostPlayMode.AutoPlay(nextEpisode = next, searching = true)

    @Test
    fun `P2_14 back with nothing open leaves the film`() {
        assertEquals(BackStep.LEAVE, XrPlayerControlsLink.backStep(hidden, none))
        assertEquals(ExitRoute.PLAYER, XrPlayerControlsLink.exitRoute(hidden, none, left = false))
        // Also while the recommendation is fetched near the end.
        assertEquals(BackStep.LEAVE, XrPlayerControlsLink.backStep(hidden, none.copy(isLoadingRecommendation = true)))
    }

    @Test
    fun `P2_14 back closes what is open first`() {
        val open = mapOf(
            "controls" to visible,
            "audio" to hidden.copy(showAudioOverlay = true), "subtitles" to hidden.copy(showSubtitleOverlay = true),
            "stream info" to hidden.copy(showStreamInfoOverlay = true), "pause" to hidden.copy(showPauseOverlay = true),
            "more" to visible.copy(showMoreDialog = true), "timing" to hidden.copy(showSubtitleTimingDialog = true),
            "delay" to hidden.copy(showSubtitleDelayOverlay = true), "style" to hidden.copy(showSubtitleStylePanel = true),
            "sources" to hidden.copy(showSourcesPanel = true, currentStreamUrl = "u"),
            "sources over loading" to hidden.copy(showSourcesPanel = true, currentStreamUrl = "u", showLoadingOverlay = true),
            "chapters" to hidden.copy(showChaptersPanel = true), "episodes" to hidden.copy(showEpisodesPanel = true),
            "next-episode card" to hidden.copy(postPlayMode = PostPlayMode.AutoPlay(nextEpisode = next)),
        )
        for ((name, s) in open) assertEquals(BackStep.UPSTREAM, XrPlayerControlsLink.backStep(s, none), name)
        assertEquals(BackStep.DIALOG, XrPlayerControlsLink.backStep(hidden, none, dialogOpen = true))
        assertEquals(BackStep.DISMISS_SKIP, XrPlayerControlsLink.backStep(hidden, none, skipShown = true))
        val fetching = none.copy(isLoadingRecommendation = true)
        assertEquals(BackStep.DISMISS_MENU, XrPlayerControlsLink.backStep(open.getValue("audio"), fetching))
        assertEquals(BackStep.HIDE_CONTROLS, XrPlayerControlsLink.backStep(visible, fetching))
    }

    @Test
    fun `P2_14 back on a loading page gives the film up, first start and next episode alike`() {
        val searches = hidden.copy(isEpisodeAutoPlaySearching = true, loadingOverlayEnabled = true, postPlayMode = searching)
        for (s in listOf(
            hidden.copy(showLoadingOverlay = true), visible.copy(showLoadingOverlay = true),
            searches, searches.copy(showControls = true), searches.copy(playbackEnded = true),
        )) {
            assertEquals(BackStep.LEAVE, XrPlayerControlsLink.backStep(s, none))
            assertEquals(ExitRoute.PLAYER, XrPlayerControlsLink.exitRoute(s, none, left = false))
        }
    }

    @Test
    fun `P2_14 back on the error page and the questions`() {
        assertEquals(BackStep.LEAVE, XrPlayerControlsLink.backStep(visible.copy(error = "x"), none))
        assertEquals(BackStep.LEAVE, XrPlayerControlsLink.backStep(asking, none))
        val still = hidden.copy(postPlayMode = PostPlayMode.StillWatching(next))
        assertEquals(BackStep.END_STILL_WATCHING, XrPlayerControlsLink.backStep(still, none))
        // The recommendation page decides itself: back to the running film, or out.
        assertEquals(BackStep.UPSTREAM, XrPlayerControlsLink.backStep(hidden, none.copy(isVisible = true)))
    }

    @Test
    fun `P2_14 where upstream leaves by itself nothing exits a second time`() {
        val refused = hidden.copy(pendingExitReason = PlayerExitReason.StillWatchingPrompt)
        for (s in listOf(refused, hidden.copy(playbackEnded = true))) {
            assertEquals(BackStep.LEAVE, XrPlayerControlsLink.backStep(s, none))
            assertEquals(ExitRoute.BY_ITSELF, XrPlayerControlsLink.exitRoute(s, none, left = false))
        }
    }

    @Test
    fun `BL62 the source search ends only when the film is really left`() {
        for (route in listOf(ExitRoute.PLAYER, ExitRoute.ERROR, ExitRoute.END_PROMPT)) {
            assertTrue(XrPlayerControlsLink.stopsSourceSearch(route, canLeave = true))
            assertFalse(XrPlayerControlsLink.stopsSourceSearch(route, canLeave = false), "it plays on in the window")
        }
        for (route in listOf(null, ExitRoute.NONE, ExitRoute.BY_ITSELF)) {
            assertFalse(XrPlayerControlsLink.stopsSourceSearch(route, canLeave = true))
        }
    }

    @Test
    fun `P2_14 a second back after the film was left does nothing more to it`() {
        for (s in listOf(hidden, visible, asking, visible.copy(error = "x"), hidden.copy(showAudioOverlay = true))) {
            assertEquals(BackStep.LEFT, XrPlayerControlsLink.backStep(s, none, dialogOpen = true, left = true))
            assertEquals(ExitRoute.NONE, XrPlayerControlsLink.exitRoute(s, none, left = true))
        }
    }

    @Test
    fun `P2_14 the second half of a double back is dropped as a whole, a later one goes to the window`() {
        var closing = true
        var leftAt: Long? = null
        val guard = XrBackAfterExit({ closing }, { leftAt })
        val back = KeyEvent.KEYCODE_BACK
        val down = KeyEvent.ACTION_DOWN
        val up = KeyEvent.ACTION_UP
        assertFalse(guard.drops(KeyEvent.KEYCODE_DPAD_CENTER, down, 0, 0))
        leftAt = 0
        assertTrue(guard.drops(back, down, 0, 0), "the theater still closes")
        closing = false
        assertTrue(guard.drops(back, down, 1, 0), "still the same press")
        assertTrue(guard.drops(back, up, 0, 0))
        leftAt = null
        assertFalse(guard.drops(back, down, 0, 0), "no film was left")
        leftAt = 0
        closing = true
        assertFalse(guard.drops(back, up, 0, 0), "began before")
        closing = false
        leftAt = 10_000
        // Pressed at once, delivered only when the window had the input.
        assertTrue(guard.drops(back, down, 0, 10_400))
        assertTrue(guard.drops(back, up, 0, 10_400))
        assertFalse(guard.drops(back, down, 0, 10_000 + XrBackAfterExit.DOUBLE_PRESS_MS))
        assertFalse(guard.drops(back, up, 0, 10_000 + XrBackAfterExit.DOUBLE_PRESS_MS))
        // A theater that never comes to its end does not take BACK away for long.
        closing = true
        assertTrue(guard.drops(back, down, 0, 10_000 + XrBackAfterExit.CLOSING_MS - 1))
        assertFalse(guard.drops(back, down, 0, 10_000 + XrBackAfterExit.CLOSING_MS))
    }

    @Test
    fun `P2_14 presses while the shell hides the window do not act on the screen that then appears`() {
        val guard = XrBackAfterExit({ false }, { 10_000 })
        val back = KeyEvent.KEYCODE_BACK
        val down = KeyEvent.ACTION_DOWN
        guard.onFocus(13_000)
        assertTrue(guard.drops(back, down, 0, 12_900), "kept by the system for the window")
        assertTrue(guard.drops(back, down, 0, 13_100), "just appeared")
        assertFalse(guard.drops(back, down, 0, 13_300))
        guard.onFocus(40_000)
        assertFalse(guard.drops(back, down, 0, 40_010), "long after the film")
    }

    @Test
    fun `P2_14 back just after the controls went by themselves stays in the film, once`() {
        val target = XrBackTarget()
        target.onChange(open = true, nowMs = 1_000)
        assertFalse(target.justGone(1_000))
        target.onChange(open = false, nowMs = 5_000)
        assertTrue(target.justGone(5_400))
        assertFalse(target.justGone(5_000 + XrBackTarget.JUST_GONE_MS))
        assertEquals(BackStep.JUST_GONE, XrPlayerControlsLink.backStep(hidden, none, justGone = true))
        assertEquals(BackStep.UPSTREAM, XrPlayerControlsLink.backStep(visible, none, justGone = true), "still there")
        assertEquals(BackStep.LEFT, XrPlayerControlsLink.backStep(hidden, none, left = true, justGone = true))
        assertEquals(BackStep.LEAVE, XrPlayerControlsLink.backStep(asking, none, justGone = true, click = true),
            "BL62: a button on the panel was aimed at")
        target.spend()
        assertFalse(target.justGone(5_100), "the next one leaves")
    }

    @Test
    fun `P2_14 what the viewer closed does not hold the next back`() {
        val target = XrBackTarget()
        target.onChange(open = true, nowMs = 1_000)
        target.onAct(5_000)  // BACK, a click or a key
        target.onChange(open = false, nowMs = 5_050)
        assertFalse(target.justGone(5_100))
        // Gone again by itself, long after the last press.
        target.onChange(open = true, nowMs = 6_000)
        target.onChange(open = false, nowMs = 9_000)
        assertTrue(target.justGone(9_100))
        target.onChange(open = true, nowMs = 9_200)
        assertFalse(target.justGone(9_250), "something is open again")
        target.reset()
        target.onChange(open = false, nowMs = 9_300)
        assertFalse(target.justGone(9_300), "another panel")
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

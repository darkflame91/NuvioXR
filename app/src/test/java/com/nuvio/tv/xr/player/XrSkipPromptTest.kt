package com.nuvio.tv.xr.player

import android.view.KeyEvent
import com.nuvio.tv.R
import com.nuvio.tv.data.repository.SkipInterval
import com.nuvio.tv.ui.screens.player.NextEpisodeInfo
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import com.nuvio.tv.ui.screens.player.SKIP_INTRO_AUTO_HIDE_TIMEOUT_MS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D103: when the theater shows the skip button, for how long, and which keys it takes. */
class XrSkipPromptTest {
    private val none = PostPlayRecommendationUiState()
    private val playing = PlayerUiState(showLoadingOverlay = false, isBuffering = false, showControls = false)
    private val intro = playing.copy(activeSkipInterval = SkipInterval(60.0, 150.0, "intro", "introdb"))
    private val next = NextEpisodeInfo(
        videoId = "v", season = 1, episode = 2, title = "t", thumbnail = null, overview = null, released = "2020-01-01",
        hasAired = true, unairedMessage = null,
    )

    private fun visible(s: PlayerUiState, over: Boolean = false, covered: Boolean = false) = XrSkipPrompt.visible(s, over, covered)

    @Test
    fun `shows by itself in a segment until its time is over or it was dismissed, and with the controls again`() {
        assertFalse(visible(playing))
        assertTrue(visible(intro))
        assertFalse(visible(intro, over = true))
        assertFalse(visible(intro.copy(skipIntervalDismissed = true)))
        assertTrue(visible(intro.copy(showControls = true), over = true))
        assertTrue(visible(intro.copy(showControls = true, skipIntervalDismissed = true)))
        assertFalse(visible(intro, covered = true))
        assertFalse(visible(intro.copy(showControls = true), covered = true))
    }

    @Test
    fun `the countdown runs ten seconds and starts again only for another segment`() {
        val c = XrSkipPrompt.Countdown()
        c.onSegment("op")
        repeat(SKIP_INTRO_AUTO_HIDE_TIMEOUT_MS / XrSkipPrompt.TICK_MS - 1) { c.tick(XrSkipPrompt.TICK_MS) }
        assertFalse(c.over)
        c.onSegment("intro")  // the same opening, from another source
        c.tick(XrSkipPrompt.TICK_MS)
        assertTrue(c.over)
        assertEquals(0f, c.left)
        c.onSegment("movie-credits")
        assertFalse(c.over)
        assertEquals(1f, c.left)
        c.tick(5_000)
        c.onSegment(null)
        c.onSegment("movie-credits")
        assertEquals(1f, c.left)
    }

    @Test
    fun `without the controls OK goes to the skip button, other keys show the controls`() {
        fun takes(key: Int, s: PlayerUiState, shown: Boolean) = XrPlayerControlsLink.panelTakesKey(key, s, none, shown)
        assertTrue(takes(KeyEvent.KEYCODE_DPAD_CENTER, intro, shown = true))
        assertFalse(takes(KeyEvent.KEYCODE_DPAD_CENTER, intro, shown = false))
        assertFalse(takes(KeyEvent.KEYCODE_DPAD_LEFT, intro, shown = true))
        assertTrue(takes(KeyEvent.KEYCODE_DPAD_LEFT, intro.copy(showControls = true), shown = true))
    }

    @Test
    fun `the button owns OK and BACK only without the controls and the next-episode card`() {
        assertTrue(XrSkipPrompt.ownsKeys(intro, shown = true))
        assertFalse(XrSkipPrompt.ownsKeys(intro, shown = false))
        assertFalse(XrSkipPrompt.ownsKeys(intro.copy(showControls = true), shown = true))
        assertFalse(XrSkipPrompt.ownsKeys(intro.copy(postPlayMode = PostPlayMode.AutoPlay(next)), shown = true))
    }

    @Test
    fun `the button lets go of the focus only when a key brought up the controls`() {
        assertTrue(XrSkipPrompt.letsGo(controlsShown = true, focused = true, keyAtMs = 1_000, nowMs = 1_030))
        assertFalse(XrSkipPrompt.letsGo(controlsShown = false, focused = true, keyAtMs = 1_000, nowMs = 1_030))
        assertFalse(XrSkipPrompt.letsGo(controlsShown = true, focused = false, keyAtMs = 1_000, nowMs = 1_030))
        assertFalse(XrSkipPrompt.letsGo(controlsShown = true, focused = true, keyAtMs = 1_000, nowMs = 9_000), "pointing did, later")
        assertFalse(XrSkipPrompt.letsGo(controlsShown = true, focused = true, keyAtMs = 0, nowMs = 100), "no key yet")
    }

    @Test
    fun `labels are upstream's`() {
        assertEquals(R.string.skip_intro, XrSkipPrompt.label("Mixed-OP", false))
        assertEquals(R.string.skip_recap, XrSkipPrompt.label("recap", false))
        assertEquals(R.string.skip_ending, XrSkipPrompt.label("outro", false))
        assertEquals(R.string.skip_to_post_credits, XrSkipPrompt.label("outro", true))
        assertEquals(R.string.skip_movie_credits, XrSkipPrompt.label("movie-credits", false))
        assertEquals(R.string.skip_generic, XrSkipPrompt.label("preview", false))
    }
}

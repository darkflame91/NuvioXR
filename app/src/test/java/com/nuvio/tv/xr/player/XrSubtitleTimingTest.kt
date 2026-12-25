package com.nuvio.tv.xr.player

import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import com.nuvio.tv.ui.screens.player.SUBTITLE_DELAY_MAX_MS
import com.nuvio.tv.ui.screens.player.SUBTITLE_DELAY_MIN_MS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D103: the subtitle delay strip and the line sync of the theater. */
class XrSubtitleTimingTest {
    private val playing = PlayerUiState(showLoadingOverlay = false, isBuffering = false, showControls = false)
    private val strip = playing.copy(showSubtitleDelayOverlay = true)
    private val lines = playing.copy(showSubtitleTimingDialog = true)

    @Test
    fun `both own the panel, one at a time, and an error or the loading page covers them`() {
        val none = PostPlayRecommendationUiState()
        assertFalse(XrPlayerControlsLink.overlayVisible(playing, none))
        assertTrue(XrPlayerControlsLink.overlayVisible(strip, none))
        assertTrue(XrPlayerControlsLink.overlayVisible(lines, none))
        assertTrue(XrSubtitleTiming.stripOpen(strip) && !XrSubtitleTiming.lineSyncOpen(strip))
        assertTrue(XrSubtitleTiming.lineSyncOpen(lines) && !XrSubtitleTiming.stripOpen(lines))
        assertFalse(XrSubtitleTiming.stripOpen(lines.copy(showSubtitleDelayOverlay = true)))
        for (s in listOf(strip.copy(error = "x"), strip.copy(showLoadingOverlay = true))) assertFalse(XrSubtitleTiming.stripOpen(s))
        // BACK closes them instead of leaving VR.
        assertFalse(XrPlayerControlsLink.backLeavesPlayer(strip))
        assertFalse(XrPlayerControlsLink.backLeavesPlayer(lines))
    }

    @Test
    fun `steps go both ways and stop at upstream's limits`() {
        assertEquals(0, XrSubtitleTiming.STEPS_MS.sum())
        assertFalse(XrSubtitleTiming.canStep(SUBTITLE_DELAY_MAX_MS, 100))
        assertTrue(XrSubtitleTiming.canStep(SUBTITLE_DELAY_MAX_MS, -100))
        assertFalse(XrSubtitleTiming.canStep(SUBTITLE_DELAY_MIN_MS, -1_000))
        assertTrue(XrSubtitleTiming.canStep(SUBTITLE_DELAY_MIN_MS, 1_000))
        assertEquals("+1.300s", XrSubtitleTiming.delayText(1_300))
        assertEquals("\u22120.1 s", XrSubtitleTiming.stepText(-100))
        assertEquals("+1.0 s", XrSubtitleTiming.stepText(1_000))
    }

    @Test
    fun `text keeps a TV's size on the panel of a large window`() {
        assertEquals(1f, panelTextScale(540))
        assertEquals(1f, panelTextScale(360))
        assertEquals(2f, panelTextScale(1080))
    }
}

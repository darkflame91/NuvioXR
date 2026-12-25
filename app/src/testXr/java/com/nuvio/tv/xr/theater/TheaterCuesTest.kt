package com.nuvio.tv.xr.theater

import androidx.media3.common.text.Cue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** HF15: the theater's cues come from the player and the sidecar list, never from the 2D window. */
class TheaterCuesTest {
    private fun cue(text: String) = Cue.Builder().setText(text).build()
    private val a = listOf(cue("a"))
    private val b = listOf(cue("b"))
    private val side = listOf(cue("side"))

    @Test
    fun startsWithTheCueOnScreenAndFollowsEveryLaterOne() {
        val s = TheaterCueSource()
        s.onPlayer(a)
        assertEquals(a, s.cues(false))
        s.onEmbedded(emptyList())
        assertEquals(emptyList(), s.cues(false))
        s.onEmbedded(b)
        assertEquals(b, s.cues(false))
    }

    @Test
    fun sidecarReplacesThePlayersCuesAndLeavesNoStaleOne() {
        val s = TheaterCueSource()
        s.onPlayer(a)
        s.onSidecar(true, side)
        assertEquals(side, s.cues(false))
        s.onEmbedded(b)
        s.onSidecar(true, emptyList())
        assertEquals(emptyList(), s.cues(false))
        s.onSidecar(false, emptyList())
        assertEquals(emptyList(), s.cues(false))
        s.onEmbedded(b)
        assertEquals(b, s.cues(false))
    }

    @Test
    fun aLineOfTheTrackChosenAfterASidecarIsKeptWhenItComesBeforeTheNextLook() {
        val s = TheaterCueSource()
        s.onSidecar(true, side)
        s.onEmbedded(b)  // upstream has left the sidecar; the theater's next look comes later
        s.onSidecar(false, emptyList())
        assertEquals(b, s.cues(false))
    }

    @Test
    fun onlyLanguageCodesReachTheLog() {
        for (code in listOf("en", "eng", "pt-br", "zh_Hant_TW")) assertEquals(code, TheaterSubtitles.languageForLog(code))
        for (text in listOf("English", "http://host/x", "en My Add-on", "", "10.0.0.1")) assertEquals("other", TheaterSubtitles.languageForLog(text))
        assertEquals("none", TheaterSubtitles.languageForLog(null))
    }

    @Test
    fun newPlayerWhileASidecarIsActiveKeepsTheSidecar() {
        val s = TheaterCueSource()
        s.onSidecar(true, side)
        s.onPlayer(a)
        assertEquals(side, s.cues(false))
        s.onSidecar(false, emptyList())
        assertEquals(emptyList(), s.cues(false))
    }

    @Test
    fun styledTextIsNotDrawnTwice() {
        val s = TheaterCueSource()
        s.onPlayer(a)
        assertEquals(emptyList(), s.cues(styledShowing = true))
        assertEquals(a, s.cues(styledShowing = false))
    }

    @Test
    fun watchdogReportsACueWithoutAPanelFrameOnce() {
        val w = PanelFrameWatchdog(waitMs = 1_000, retryMs = 5_000)
        assertFalse(w.stalled(5, 0))
        w.onCue(5, 100)
        assertFalse(w.stalled(5, 1_000))
        assertTrue(w.stalled(5, 1_100))
        assertFalse(w.stalled(5, 1_200))
        w.onCue(5, 2_000)
        assertFalse(w.stalled(5, 3_100))  // within the retry time
        w.onCue(5, 7_000)
        assertTrue(w.stalled(5, 8_000))
        w.onCue(5, 20_000)
        assertFalse(w.stalled(6, 20_016))
        assertFalse(w.stalled(6, 30_000))
        assertEquals(2, w.stalls)
    }

    @Test
    fun cueFrameFollowsTheWindowShapeOrFallsBack() {
        val video = TheaterSubtitlePlacement.PxRect(0f, 100f, 1920f, 980f)
        fun rect(w: Int, h: Int, bitmap: Boolean) = TheaterSubtitlePlacement.cueRectPx(w, h, 1920, 1080, video, bitmap)
        assertEquals(TheaterSubtitlePlacement.PxRect(0f, 0f, 1920f, 1080f), rect(1280, 720, true))
        assertEquals(TheaterSubtitlePlacement.PxRect(240f, 0f, 1680f, 1080f), rect(1200, 900, false))
        assertEquals(video, rect(0, 0, true))
        assertEquals(TheaterSubtitlePlacement.PxRect(0f, 0f, 1920f, 1080f), rect(0, 0, false))
    }
}

package com.nuvio.tv.xr.player

import com.nuvio.tv.xr.XrFeaturePolicy
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** P6.8c (D120): the player's button row in xr. */
class XrControlBarTest {

    /**
     * The row is upstream's code with our hooks around parts of it, so the list is read from there: what stands between a
     * hook's lines is not in xr. Fails when an upstream sync adds, drops or moves a button: decide then.
     */
    @Test
    fun `the row's buttons and their order`() {
        assertFalse(XrFeaturePolicy.showPlayerTvButtons)
        val source = File("src/main/java/com/nuvio/tv/ui/screens/player/PlayerScreen.kt").readText()
        val row = source.substringAfter("// NuvioXR H75").substringBefore("} // NuvioXR H75")
        val inXr = row.replace(Regex("""if \([\w.]+showPlayerTvButtons\) \{ // NuvioXR (H\d+).*?\} // NuvioXR \1""", RegexOption.DOT_MATCHES_ALL), "")
        val names = Regex("""\bControlButton\(.*?contentDescription = (?:if \(\w+\) )?stringResource\(R\.string\.(\w+)\)|\b(ReportControlButton)\(""",
            RegexOption.DOT_MATCHES_ALL).findAll(inXr).map { it.groupValues[1] + it.groupValues[2] }.toList()
        assertEquals(
            listOf("cd_pause", "next_episode_label", "cd_subtitles", "cd_audio_tracks", "player_chapters", "cd_sources",
                "player_disc_titles", "cd_episodes", "party_title", "cd_playback_speed", "cd_stream_info", "ReportControlButton"),
            names,
        )
    }

    @Test
    fun `a row that is too wide is drawn smaller, never cut`() {
        assertEquals(1f, XrControlBar.fitScale(needPx = 1600, availablePx = 1792))
        assertEquals(1f, XrControlBar.fitScale(needPx = 1792, availablePx = 1792))
        assertEquals(1f, XrControlBar.fitScale(needPx = 0, availablePx = 1792))
        assertEquals(0.8f, XrControlBar.fitScale(needPx = 2000, availablePx = 1600))
    }
}

package com.nuvio.tv.xr.player

import android.content.Context
import com.nuvio.tv.data.local.DeviceLocalPlayerPreferences
import com.nuvio.tv.ui.screens.player.AspectMode
import com.nuvio.tv.xr.XrFeaturePolicy
import com.nuvio.tv.xr.player.XrControlBar.RightButton
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
                "player_disc_titles", "cd_episodes", "party_title", "cd_playback_speed", "cd_stream_info",
                "still_watching_exit", "ReportControlButton"),
            names,
        )
    }

    @Test
    fun `the right end, the switch always in the corner`() {
        assertEquals(listOf(RightButton.VIEW_SETTINGS, RightButton.SWITCH), XrControlBar.rightEnd(inPanel = true))
        assertEquals(listOf(RightButton.SWITCH), XrControlBar.rightEnd(inPanel = false))
    }

    /** H77: the player cannot be built here, so only that the hook stands at the end of upstream's branch. */
    @Test
    fun `opening the more row closes it at once`() {
        val branch = File("src/main/java/com/nuvio/tv/ui/screens/player/PlayerRuntimeControllerPlaybackEvents.kt").readText()
            .substringAfter("PlayerEvent.OnShowMoreDialog -> {").substringBefore("PlayerEvent.OnDismissMoreDialog -> {")
        assertTrue(branch.substringAfterLast("showMoreDialog = true").contains(
            "if (!com.nuvio.tv.xr.XrFeaturePolicy.showPlayerTvButtons) onEvent(PlayerEvent.OnDismissMoreDialog) // NuvioXR H77"))
    }

    /** H76: a zoom set before the button went must not stay for good. */
    @Test
    fun `a stored zoom counts as fit`() = runTest {
        val dir = Files.createTempDirectory("xr_aspect_mode").toFile()
        try {
            val context = mockk<Context>(relaxed = true) {
                every { applicationContext } returns this
                every { filesDir } returns dir
            }
            val preferences = DeviceLocalPlayerPreferences(context)
            preferences.setAspectMode(AspectMode.entries.first { it != AspectMode.ORIGINAL })
            assertEquals(AspectMode.ORIGINAL, preferences.aspectMode.first())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the width goes in steps, so the running time does not change the size of a scaled row`() {
        assertEquals(1808, XrControlBar.stepUp(1801, 16))
        assertEquals(1808, XrControlBar.stepUp(1808, 16))
        assertEquals(1824, XrControlBar.stepUp(1809, 16))
        assertEquals(5, XrControlBar.stepUp(5, 0))
    }

    @Test
    fun `a row that is too wide is drawn smaller, never cut`() {
        assertEquals(1f, XrControlBar.fitScale(needPx = 1600, availablePx = 1792))
        assertEquals(1f, XrControlBar.fitScale(needPx = 1792, availablePx = 1792))
        assertEquals(1f, XrControlBar.fitScale(needPx = 0, availablePx = 1792))
        assertEquals(0.8f, XrControlBar.fitScale(needPx = 2000, availablePx = 1600))
    }
}

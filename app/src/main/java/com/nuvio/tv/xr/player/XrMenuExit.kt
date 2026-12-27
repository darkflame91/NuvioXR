package com.nuvio.tv.xr.player

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import com.nuvio.tv.xr.pointer.XrPointerSemantics

/**
 * P6.8c: leaving a menu without a BACK button (bare hands have only the pinch). Two ways, both the same as one press of
 * BACK: a click beside the menu ([closesOutside]) and a visible button ([button]).
 */
object XrMenuExit {

    /**
     * Whether a click beside what is open closes it. Only menus: never where BACK would leave the player (loading, error,
     * the questions, the recommendation page), and not the pause page, which upstream closes on any click itself.
     */
    fun closesOutside(s: PlayerUiState, r: PostPlayRecommendationUiState, viewMenuOpen: Boolean, dialogOpen: Boolean): Boolean {
        if (viewMenuOpen || dialogOpen) return true
        if (s.error != null || r.isVisible || s.showPauseOverlay ||
            XrPlayerPrompts.loading(s, r) || XrPlayerPrompts.endPromptEpisode(s) != null
        ) return false
        // Without a stream, BACK in the sources panel leaves the player.
        if (s.showSourcesPanel && s.currentStreamUrl.isNullOrBlank()) return false
        return menuOpen(s, dialogOpen = false)
    }

    /** One of the player's menus, side panels or dialogs is open; not the controls, the view menu, or a page. */
    fun menuOpen(s: PlayerUiState, dialogOpen: Boolean): Boolean =
        dialogOpen || s.showAudioOverlay || s.showSubtitleOverlay || s.showStreamInfoOverlay || s.showSubtitleDelayOverlay ||
            s.showSubtitleTimingDialog || XrPlayerPrompts.sidePanelOpen(s)

    /**
     * What closes the open menu, in the order of upstream's `handleBackPress`; null: no menu, or BACK there leaves the player.
     * For BACK while the recommendation is fetched near the end of the film: upstream's then leaves the player before it
     * looks at menus ([XrPlayerControlsLink.onBack]). Check at every upstream merge.
     */
    internal fun dismissEvent(s: PlayerUiState): PlayerEvent? = when {
        s.error != null -> null
        s.subtitleSyncPanel != null && s.showSubtitleOverlay -> PlayerEvent.OnDismissSubtitleSyncPanel
        s.showAudioOverlay || s.showSubtitleOverlay -> PlayerEvent.OnDismissTransientOverlay
        s.showStreamInfoOverlay -> PlayerEvent.OnDismissStreamInfo
        s.showPauseOverlay -> PlayerEvent.OnDismissPauseOverlay
        s.showSubtitleTimingDialog -> PlayerEvent.OnDismissSubtitleTimingDialog
        s.showSubtitleDelayOverlay -> PlayerEvent.OnHideSubtitleDelayOverlay
        s.showSubtitleStylePanel -> PlayerEvent.OnDismissSubtitleStylePanel
        s.showPartyPanel -> PlayerEvent.OnDismissPartyPanel
        s.showSourcesPanel -> if (s.currentStreamUrl.isNullOrBlank()) null else PlayerEvent.OnDismissSourcesPanel
        s.showChaptersPanel -> PlayerEvent.OnDismissChaptersPanel
        s.showEpisodesPanel ->
            if (s.showEpisodeStreams) PlayerEvent.OnBackFromEpisodeStreams else PlayerEvent.OnDismissEpisodesPanel
        else -> null
    }

    /**
     * The key that goes to the added button when nothing else lies that way: it stands above upstream's menus (under the style
     * panel), where the focus does not find it by itself from a page that holds the focus as a whole (stream info, pause).
     */
    internal fun keyTowards(button: Button): Int? = when (button) {
        Button.NONE -> null
        Button.CLOSE_UNDER_STYLE_PANEL -> KeyEvent.KEYCODE_DPAD_DOWN
        Button.CLOSE, Button.BACK -> KeyEvent.KEYCODE_DPAD_UP
    }

    enum class Button { NONE, CLOSE, CLOSE_UNDER_STYLE_PANEL, BACK }

    /**
     * The button the theater adds. NONE also where one is there already: the side panels, the subtitle delay strip, "sync by
     * line", the view menu, dialogs ([XrPlayerControlsSlot.DialogOrPanel]), the next-episode card ([XrPlayerPrompts]), and
     * the error page and the questions with their own buttons.
     */
    fun button(s: PlayerUiState, r: PostPlayRecommendationUiState, viewMenuOpen: Boolean, dialogOpen: Boolean): Button = when {
        viewMenuOpen || dialogOpen -> Button.NONE
        r.isVisible -> Button.BACK
        s.error != null || XrPlayerPrompts.endPromptEpisode(s) != null -> Button.NONE
        XrPlayerPrompts.loading(s, r) -> Button.BACK
        XrPlayerPrompts.cardMode(s, r) is PostPlayMode.StillWatching -> Button.NONE
        s.showSubtitleOverlay && s.subtitleSyncPanel != null -> Button.NONE
        s.showAudioOverlay || s.showSubtitleOverlay || s.showStreamInfoOverlay || s.showPauseOverlay -> Button.CLOSE
        s.showSubtitleStylePanel -> Button.CLOSE_UNDER_STYLE_PANEL
        else -> Button.NONE
    }

    /** Lower edge of upstream's style panel (`SubtitleStyleSidePanel`) and a gap. */
    internal const val UNDER_STYLE_PANEL_DP = com.nuvio.tv.xr.pointer.XrMenuArea.STYLE_PANEL_HEIGHT_DP + 12
    internal const val TOP_DP = 12

    /**
     * The theater's panel: [content] with [button] over it, at the top middle (upstream's menus hang at the left edge, the
     * device stats and the film window in the corners). D-pad and stick reach it from anywhere: [keyTowards].
     */
    @Composable
    fun WithButton(button: Button, onBack: () -> Unit, content: @Composable () -> Unit) {
        val focus = remember { FocusRequester() }
        val focusManager = LocalFocusManager.current
        val towards = keyTowards(button)
        Box(
            // As the panel's root did: everything fills it.
            propagateMinConstraints = true,
            modifier = Modifier.fillMaxSize().onKeyEvent { event ->
                val key = event.nativeKeyEvent
                if (towards == null || key.action != KeyEvent.ACTION_DOWN || key.keyCode != towards) return@onKeyEvent false
                val direction = if (towards == KeyEvent.KEYCODE_DPAD_UP) FocusDirection.Up else FocusDirection.Down
                focusManager.moveFocus(direction) || runCatching { focus.requestFocus() }.getOrDefault(false)
            },
        ) {
            content()
            if (button != Button.NONE) {
                val top = if (button == Button.CLOSE_UNDER_STYLE_PANEL) UNDER_STYLE_PANEL_DP else TOP_DP
                Box(Modifier.fillMaxSize().padding(top = top.dp), contentAlignment = Alignment.TopCenter) {
                    XrPanelTextScale { LeaveButton(onBack, Modifier.focusRequester(focus), back = button == Button.BACK) }
                }
            }
        }
    }

    /** "Close" (or "Back" on a page): same look over any picture. A near miss counts as a click beside the menu. */
    @Composable
    fun LeaveButton(onClick: () -> Unit, modifier: Modifier = Modifier, back: Boolean = false) {
        Card(
            onClick = onClick,
            modifier = modifier.semantics { this[XrPointerSemantics.LeavesMenu] = true },
            colors = CardDefaults.colors(
                containerColor = Color(0xFF2A2A2A).copy(alpha = 0.9f),
                contentColor = Color.White,
                focusedContainerColor = Color.White,
                focusedContentColor = Color.Black,
                pressedContainerColor = Color.White,
                pressedContentColor = Color.Black,
            ),
            shape = CardDefaults.shape(CircleShape),
            scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
        ) {
            Row(Modifier.padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (back) Icons.AutoMirrored.Filled.ArrowBack else Icons.Default.Close, contentDescription = null, Modifier.size(22.dp))
                Text(
                    text = stringResource(if (back) R.string.cd_back else R.string.action_close),
                    fontSize = 15.sp,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
    }
}

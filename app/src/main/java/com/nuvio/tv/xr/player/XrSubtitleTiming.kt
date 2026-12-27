package com.nuvio.tv.xr.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.ui.screens.player.SUBTITLE_DELAY_MAX_MS
import com.nuvio.tv.ui.screens.player.SUBTITLE_DELAY_MIN_MS
import com.nuvio.tv.ui.screens.player.SubtitleTimingDialog
import com.nuvio.tv.ui.theme.NuvioTheme
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Subtitle timing in the theater (P2.11 leftovers, D103): what "Delay" in upstream's subtitle menu opens. Upstream's own
 * delay strip cannot be pointed at (its slider only takes the D-pad keys of the 2D window), so the theater has buttons,
 * which send upstream's events. "Sync by line" is upstream's dialog. Both sit at the top, clear of the subtitles.
 */
internal object XrSubtitleTiming {
    val STEPS_MS = listOf(-1_000, -100, 100, 1_000)
    private const val FIRST_FOCUS = 2
    private const val FADE_MS = 150

    /** The strip closes by itself after upstream's 20 s without a change. */
    fun stripOpen(s: PlayerUiState): Boolean = s.showSubtitleDelayOverlay && !s.showSubtitleTimingDialog && clear(s)

    fun lineSyncOpen(s: PlayerUiState): Boolean = s.showSubtitleTimingDialog && clear(s)

    private fun clear(s: PlayerUiState) = s.error == null && !s.showLoadingOverlay && !s.showPauseOverlay

    fun canStep(delayMs: Int, stepMs: Int): Boolean =
        if (stepMs < 0) delayMs > SUBTITLE_DELAY_MIN_MS else delayMs < SUBTITLE_DELAY_MAX_MS

    /** As in upstream's strip. */
    fun delayText(ms: Int): String = String.format(Locale.US, "%+.3fs", ms / 1000f)

    fun stepText(ms: Int): String = String.format(Locale.US, "%+.1f s", ms / 1000f).replace('-', '\u2212')

    @Composable
    fun Content(viewModel: PlayerViewModel, s: PlayerUiState) {
        Box(Modifier.fillMaxSize().padding(top = 44.dp)) {
            AnimatedVisibility(
                visible = stripOpen(s),
                enter = fadeIn(tween(FADE_MS)),
                exit = fadeOut(tween(FADE_MS)),
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(0.66f),
            ) { XrPanelTextScale { Strip(viewModel, s) } }
            AnimatedVisibility(
                visible = lineSyncOpen(s),
                enter = fadeIn(tween(FADE_MS)),
                exit = fadeOut(tween(FADE_MS)),
                modifier = Modifier.align(Alignment.TopCenter),
            ) { XrPanelTextScale { LineSync(viewModel, s) } }
        }
    }

    @Composable
    private fun Strip(viewModel: PlayerViewModel, s: PlayerUiState) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            delay(120)  // as the view menu: after the menu below has let go of the focus
            runCatching { focus.requestFocus() }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Color.Black.copy(alpha = 0.88f))
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text(stringResource(R.string.player_subtitle_delay), color = Color.White, fontSize = 20.sp)
                Text(delayText(s.subtitleDelayMs), color = Color.White, fontSize = 22.sp)
            }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
                STEPS_MS.forEachIndexed { i, step ->
                    StripButton(
                        text = stepText(step),
                        enabled = canStep(s.subtitleDelayMs, step),
                        modifier = Modifier.weight(1f).then(if (i == FIRST_FOCUS) Modifier.focusRequester(focus) else Modifier),
                    ) { viewModel.onEvent(PlayerEvent.OnAdjustSubtitleDelay(step)) }
                }
            }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
                StripButton(stringResource(R.string.subtitle_delay_reset), modifier = Modifier.weight(1f)) {
                    viewModel.onEvent(PlayerEvent.OnResetSubtitleDelay())
                }
                StripButton(stringResource(R.string.player_sync_line), modifier = Modifier.weight(1f)) {
                    viewModel.onEvent(PlayerEvent.OnShowSubtitleTimingDialog)
                }
                StripButton(stringResource(R.string.action_close), modifier = Modifier.weight(1f)) {
                    viewModel.onEvent(PlayerEvent.OnHideSubtitleDelayOverlay)
                }
            }
            Text(stringResource(R.string.xr_subtitle_delay_hint), color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp)
        }
    }

    /** A step at the end of the range stays focusable (the focus must not vanish) and changes nothing. */
    @Composable
    private fun StripButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
        Card(
            onClick = { if (enabled) onClick() },
            modifier = modifier,
            colors = CardDefaults.colors(
                containerColor = Color.White.copy(alpha = 0.12f),
                focusedContainerColor = Color.White.copy(alpha = 0.3f),
            ),
            shape = CardDefaults.shape(RoundedCornerShape(NuvioTheme.radii.md)),
            scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
        ) {
            Text(
                text = text,
                color = Color.White.copy(alpha = if (enabled) 1f else 0.4f),
                fontSize = 17.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
            )
        }
    }

    @Composable
    private fun LineSync(viewModel: PlayerViewModel, s: PlayerUiState) {
        val timeline by viewModel.playbackTimeline.collectAsState()
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            XrMenuExit.LeaveButton({ viewModel.onEvent(PlayerEvent.OnDismissSubtitleTimingDialog) })  // P6.8c
            SubtitleTimingDialog(
                // Upstream's own backing is nearly clear and counts on the 2D player's scrim.
                modifier = Modifier.clip(RoundedCornerShape(NuvioTheme.spacing.xl)).background(Color.Black.copy(alpha = 0.8f)),
                currentPositionMs = timeline.currentPosition,
                subtitleDelayMs = s.subtitleDelayMs,
                selectedAddonSubtitle = s.selectedAddonSubtitle,
                cues = s.subtitleAutoSyncCues,
                capturedVideoMs = s.subtitleAutoSyncCapturedVideoMs,
                statusMessage = s.subtitleAutoSyncStatus,
                errorMessage = s.subtitleAutoSyncError,
                isLoadingCues = s.subtitleAutoSyncLoading,
                onCaptureNow = { viewModel.onEvent(PlayerEvent.OnCaptureSubtitleAutoSyncTime) },
                onCueSelected = { viewModel.onEvent(PlayerEvent.OnApplySubtitleAutoSyncCue(it.startTimeMs)) },
            )
        }
    }
}

/** Sizes of a TV (540 dp high) on a panel laid out for a large 2D window, where the same dp are up to half as big. */
internal fun panelTextScale(panelHeightDp: Int): Float = (panelHeightDp / 540f).coerceIn(1f, 2f)

@Composable
internal fun XrPanelTextScale(content: @Composable () -> Unit) {
    val scale = panelTextScale(LocalConfiguration.current.screenHeightDp)
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density * scale, density.fontScale), content = content)
}

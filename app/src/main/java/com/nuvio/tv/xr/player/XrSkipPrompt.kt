package com.nuvio.tv.xr.player

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.data.repository.segmentCategory
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.SKIP_INTRO_AUTO_HIDE_TIMEOUT_MS
import com.nuvio.tv.ui.screens.player.isSkipIntroButtonVisible
import com.nuvio.tv.ui.screens.player.scheduleHideControls
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/**
 * The skip intro / recap / credits button of the theater (P2.11 leftovers, D103). The segment, the settings (on or off,
 * automatic skipping) and the skip itself are upstream's (`activeSkipInterval`, `OnSkipIntro`), and so is the rule when
 * the button shows. It is not upstream's `SkipIntroButton`: that one animates its countdown on every display frame, and
 * each such frame is a copy of the whole panel, which a 4K 3D film leaves no room for. Here the bar moves 4 times a
 * second. It also stays at one height, so it does not jump away when pointing at it brings up the controls.
 */
object XrSkipPrompt {
    /** The button is on the panel now. Snapshot state, main thread. */
    var shown by mutableStateOf(false)
        private set

    /** The theater's button; UP in the controls aims here ([XrPlayerControlsSlot.upTarget]). Attached on the panel only. */
    internal val focusRequester = FocusRequester()

    /** Above the seek bar, with and without the controls (upstream: 122 with, 30 without). */
    private const val BOTTOM_DP = 122
    internal const val TICK_MS = 250
    private const val FADE_MS = 200
    private const val LET_GO_MS = 500L
    private const val LET_GO_FRAMES = 20

    /** When a key last brought up the controls (uptime); main thread. */
    private var controlsByKeyAtMs = 0L

    /** The stick (or A) brings up the controls now: see [letsGo]. */
    internal fun onControlsByKey() { controlsByKeyAtMs = SystemClock.uptimeMillis() }

    /**
     * The controls came up by a key while the button had the focus: it lets go of it, or the next A would skip instead of
     * pausing (in 2D upstream moves the focus to play / pause then). Not when pointing brought them up: that may be at the button.
     */
    internal fun letsGo(controlsShown: Boolean, focused: Boolean, keyAtMs: Long, nowMs: Long): Boolean =
        controlsShown && focused && keyAtMs > 0 && nowMs - keyAtMs < LET_GO_MS

    /** Gives the focus to the seek bar when [letsGo] says so; for this button and the next-episode card. */
    @Composable
    internal fun LetGoEffect(controlsShown: Boolean, focused: () -> Boolean) {
        val focusManager = LocalFocusManager.current
        LaunchedEffect(controlsShown) {
            if (!letsGo(controlsShown, focused(), controlsByKeyAtMs, SystemClock.uptimeMillis())) return@LaunchedEffect
            // Down = the seek bar, whose OK is play / pause; it is there a frame or two later.
            repeat(LET_GO_FRAMES) {
                withFrameNanos { }
                if (!focused() || focusManager.moveFocus(FocusDirection.Down)) return@LaunchedEffect
            }
        }
    }

    /** How long the button still shows by itself; starts anew with each segment, as upstream's. Pure state. */
    internal class Countdown {
        private var segment: String? = null
        var elapsedMs by mutableIntStateOf(0)
            private set
        /** Derived, so that only its change, not every tick, recomposes the panel. */
        val over: Boolean by derivedStateOf { elapsedMs >= SKIP_INTRO_AUTO_HIDE_TIMEOUT_MS }
        val left: Float get() = 1f - elapsedMs.toFloat() / SKIP_INTRO_AUTO_HIDE_TIMEOUT_MS

        /** The same segment from another source (AniSkip, chapters) does not start it again. */
        fun onSegment(type: String?) {
            val next = segmentKey(type)
            if (next == segment) return
            segment = next
            elapsedMs = 0
        }

        fun tick(ms: Int) {
            elapsedMs = (elapsedMs + ms).coerceAtMost(SKIP_INTRO_AUTO_HIDE_TIMEOUT_MS)
        }
    }

    internal fun segmentKey(type: String?): String? = type?.let { segmentCategory(it) ?: it.trim().lowercase() }

    /** [covered]: a menu, page or prompt owns the panel; the button comes back after it with the time it had left. */
    internal fun visible(s: PlayerUiState, countdownOver: Boolean, covered: Boolean): Boolean =
        !covered && isSkipIntroButtonVisible(
            hasActiveInterval = s.activeSkipInterval != null,
            dismissed = s.skipIntervalDismissed,
            controlsVisible = s.showControls,
            autoHidden = countdownOver,
        )

    /** The button has the focus while the controls are hidden: OK skips, BACK dismisses it. The next-episode card goes first. */
    internal fun ownsKeys(s: PlayerUiState, shown: Boolean): Boolean =
        shown && !s.showControls && s.postPlayMode !is PostPlayMode.AutoPlay

    /** Upstream's labels (`getSkipLabel`, private there). */
    @StringRes
    internal fun label(type: String?, toPostCredits: Boolean): Int = when (type?.trim()?.lowercase()) {
        "op", "opening", "mixed-op", "intro" -> R.string.skip_intro
        "ed", "ending", "mixed-ed", "outro", "credits" ->
            if (toPostCredits) R.string.skip_to_post_credits else R.string.skip_ending
        "movie-credits" -> if (toPostCredits) R.string.skip_to_post_credits else R.string.skip_movie_credits
        "recap" -> R.string.skip_recap
        else -> R.string.skip_generic
    }

    /** Keeps the countdown and [shown]; returns whether the button shows. Does nothing between segments. */
    @Composable
    internal fun track(viewModel: PlayerViewModel, s: PlayerUiState, covered: Boolean): Pair<Boolean, Countdown> {
        val countdown = remember(viewModel) { Countdown() }
        val type = s.activeSkipInterval?.type
        LaunchedEffect(countdown, segmentKey(type)) { countdown.onSegment(type) }
        val visible = visible(s, countdown.over, covered)
        LaunchedEffect(countdown, visible, s.showControls) {
            while (visible && !s.showControls && !countdown.over) {
                delay(TICK_MS.toLong())
                countdown.tick(TICK_MS)
            }
        }
        SideEffect { shown = visible }
        DisposableEffect(Unit) { onDispose { shown = false } }
        return visible to countdown
    }

    /** [onTop]: the button's upper edge as a share of the panel's height (VR video: what can be pointed at). */
    @Composable
    internal fun Button(viewModel: PlayerViewModel, s: PlayerUiState, visible: Boolean, countdown: Countdown, onTop: (Float) -> Unit) {
        val takesFocus = ownsKeys(s, visible)
        val interval = s.activeSkipInterval
        val lastLabel = remember { mutableIntStateOf(R.string.skip_generic) }
        if (interval != null) label(interval.type, s.activeSkipTargetsPostCredits).let { if (it != lastLabel.intValue) lastLabel.intValue = it }
        Box(Modifier.fillMaxSize()) {
            AnimatedVisibility(
                visible = visible,
                enter = fadeIn(tween(FADE_MS)),
                exit = fadeOut(tween(FADE_MS)),
                modifier = Modifier.align(Alignment.BottomStart).padding(start = NuvioTheme.spacing.xxl, bottom = BOTTOM_DP.dp),
            ) {
                LaunchedEffect(takesFocus) { if (takesFocus) runCatching { focusRequester.requestFocus() } }
                XrPanelTextScale {
                    var focused by remember { mutableStateOf(false) }
                    val content = if (focused) NuvioTheme.colors.OnSecondary else Color.White
                    LetGoEffect(s.showControls) { focused }
                    Card(
                        onClick = { viewModel.onEvent(PlayerEvent.OnSkipIntro) },
                        modifier = Modifier
                            .onGloballyPositioned {
                                val height = it.findRootCoordinates().size.height
                                if (height > 0) onTop((it.boundsInRoot().top / height).coerceIn(0f, 1f))
                            }
                            .focusRequester(focusRequester)
                            .onFocusChanged {
                                focused = it.isFocused
                                if (it.isFocused && viewModel.uiState.value.showControls) viewModel.scheduleHideControls()
                            },
                        colors = CardDefaults.colors(
                            containerColor = NuvioPrimitives.neutral875.copy(alpha = 0.9f),
                            focusedContainerColor = NuvioTheme.colors.Secondary,
                        ),
                        shape = CardDefaults.shape(RoundedCornerShape(NuvioTheme.radii.md)),
                        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f),
                    ) {
                        Column(Modifier.width(IntrinsicSize.Max)) {
                            Row(
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = NuvioTheme.spacing.md),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Default.SkipNext, contentDescription = null, tint = content, modifier = Modifier.size(24.dp))
                                Text(
                                    text = stringResource(lastLabel.intValue),
                                    color = content,
                                    fontSize = 18.sp,
                                    modifier = Modifier.padding(start = NuvioTheme.spacing.sm),
                                )
                            }
                            // The time left; empty while the controls hold the button on screen.
                            Box(Modifier.fillMaxWidth().height(NuvioTheme.spacing.xs)) {
                                if (!s.showControls) {
                                    Box(Modifier.fillMaxWidth(countdown.left).height(NuvioTheme.spacing.xs).background(content.copy(alpha = 0.6f)))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

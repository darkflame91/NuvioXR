package com.nuvio.tv.xr.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.xr.XrFeaturePolicy
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * P6.8c (D120): the player's button row in xr, in the 2D window and the theater. Upstream hides speed, stream info and
 * others behind a ">" button; in xr they are always there and ">" is gone, and so are three buttons that do nothing useful
 * on a headset. Order, left: play, next episode, subtitles, audio, chapters, sources, disc titles, episodes, party, speed,
 * info, report (upstream's own order: most used first). Right end, always at the same place: time, view settings, exit, and
 * the switch between window and theater in the corner.
 */
object XrControlBar {
    /** Hook H73: the state with upstream's "more" row open, for the button row only. */
    @Composable
    fun expanded(s: PlayerUiState): PlayerUiState =
        if (!XrFeaturePolicy.isXr || s.showMoreDialog) s else remember(s) { s.copy(showMoreDialog = true) }

    /**
     * Hook H75, around the button row: when it is wider than the bar (a narrow window, a disc with everything), the whole
     * row is drawn smaller; else nothing changes.
     */
    @Composable
    fun Fit(content: @Composable () -> Unit) {
        if (!XrFeaturePolicy.isXr) return content()
        Box(
            Modifier.layout { measurable, constraints ->
                val need = if (constraints.hasBoundedWidth) measurable.maxIntrinsicWidth(Constraints.Infinity) + GAP_DP.dp.roundToPx() else 0
                val scale = fitScale(need, constraints.maxWidth)
                if (scale == 1f) {
                    val p = measurable.measure(constraints)
                    layout(p.width, p.height) { p.place(0, 0) }
                } else {
                    val p = measurable.measure(Constraints(minWidth = need, maxWidth = need))
                    layout(constraints.maxWidth, ceil(p.height * scale).roundToInt()) {
                        p.placeWithLayer(0, 0) {
                            scaleX = scale
                            scaleY = scale
                            transformOrigin = TransformOrigin(0f, 0f)
                        }
                    }
                }
            },
        ) { content() }
    }

    /** Between the buttons and the time when there is no room to spare. */
    private const val GAP_DP = 12

    internal fun fitScale(needPx: Int, availablePx: Int): Float =
        if (needPx <= availablePx || needPx <= 0) 1f else availablePx.toFloat() / needPx

    /** Hook H7, around upstream's time display: our buttons follow it, at the right end of the bar. */
    @Composable
    fun End(onFocused: () -> Unit, time: @Composable () -> Unit) {
        if (!XrFeaturePolicy.isXr) return time()
        Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            time()
            Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xs), verticalAlignment = Alignment.CenterVertically) {
                XrPlayerControlsSlot.ExtraButtons(onFocused)
            }
        }
    }
}

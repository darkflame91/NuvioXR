package com.nuvio.tv.xr.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloseFullscreen
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.currentCompositionLocalContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.fetchAddonSubtitles
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.xr.XrFeaturePolicy

/**
 * XR additions to the player controls (task P2.4, hook H7) and the content of the immersive controls panel.
 */
object XrPlayerControlsSlot {

    /** True inside the immersive controls panel (provided by [PanelContent]); false in the 2D window. */
    val LocalInXrPanel = staticCompositionLocalOf { false }

    private const val FADE_MS = 200  // upstream PLAYER_CONTROLS_FADE_DURATION_MS

    /**
     * Hook H7 (one line in `PlayerControlsOverlay`, the last child of the left button row). Emits nothing outside xr.
     * In xr: the VR/window toggle (R12) and, on the panel only, the HMD button (R8).
     * - Toggle, 2D window: opens the immersive theater ([XrPlayerControlsLink.requestImmersive]; the handoff is P2.6).
     * - Toggle, panel: back to the window ([XrPlayerControlsLink.requestWindow]).
     * - HMD button: opens / closes the view-settings menu ([XrHmdMenu], P3.3b), which the theater passes to
     *   [PanelContent].
     * Clicking on the panel needs the immersive input of P2.5.
     */
    @Composable
    fun ExtraButtons(onFocused: () -> Unit) {
        if (!XrFeaturePolicy.isXr) return
        val inPanel = LocalInXrPanel.current
        val context = LocalContext.current
        if (inPanel) {
            SlotButton(
                icon = Icons.Default.ViewInAr,
                contentDescription = stringResource(R.string.xr_cd_hmd_menu),
                onClick = { XrHmdMenu.toggle() },
                onFocused = onFocused,
            )
        }
        SlotButton(
            icon = if (inPanel) Icons.Default.CloseFullscreen else Icons.Default.OpenInFull,
            contentDescription = stringResource(if (inPanel) R.string.xr_cd_back_to_window else R.string.xr_cd_watch_in_vr),
            onClick = {
                if (inPanel) XrPlayerControlsLink.requestWindow() else XrPlayerControlsLink.requestImmersive(context)
            },
            onFocused = onFocused,
        )
    }

    /** Same look as upstream's private `ControlButton` (transparent, white circle when focused). */
    @Composable
    private fun SlotButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit, onFocused: () -> Unit) {
        IconButton(
            onClick = onClick,
            modifier = Modifier
                .size(NuvioTheme.spacing.xxxl)
                .onFocusChanged { if (it.isFocused) onFocused() },
            colors = IconButtonDefaults.colors(
                containerColor = Color.Transparent,
                focusedContainerColor = Color.White,
                contentColor = Color.White,
                focusedContentColor = Color.Black,
            ),
            shape = IconButtonDefaults.shape(shape = CircleShape),
        ) {
            Icon(imageVector = icon, contentDescription = contentDescription, modifier = Modifier.size(28.dp))
        }
    }

    /**
     * Content of the immersive controls panel (a ComposeView in the panel's Presentation, src/xr `XrControlsPanel`).
     * Shows upstream's controls published by [XrPlayerControlsLink.Publish], with the locals of the 2D player (theme,
     * fonts, ViewModel store) under the panel's own platform locals (context, view, density, lifecycle, focus), and
     * fades them like the 2D controls. [onVisibleChanged] reports whether the controls (or the menu) are showing (the
     * panel hides its layer after the fade, PanelRedraw).
     *
     * P3.3b: [menu] (the theater's HMD view-settings menu, src/xr) is composed over the same locals; while
     * [XrHmdMenu.isOpen] the controls are hidden and the menu shows (it fades itself in and out).
     */
    @Composable
    fun PanelContent(onVisibleChanged: (Boolean) -> Unit, menu: (@Composable () -> Unit)? = null) {
        val reportVisible by rememberUpdatedState(onVisibleChanged)
        val source = XrPlayerControlsLink.current
        val controls = source?.controls
        if (source == null || controls == null) {
            LaunchedEffect(Unit) { reportVisible(false) }
            return
        }
        val uiState by source.viewModel.uiState.collectAsState()
        val menuOpen = menu != null && XrHmdMenu.isOpen
        val controlsShown = XrPlayerControlsLink.controlsVisible(uiState) && !menuOpen
        val overlayShown = XrPlayerControlsLink.overlayVisible(uiState) && !menuOpen
        val visible = controlsShown || menuOpen || overlayShown
        LaunchedEffect(visible) { reportVisible(visible) }
        // HF11: the subtitle button always shows on the panel (hook H31); with nothing to list, opening the menu asks
        // the subtitle addons again (the startup request may have failed or found nothing yet).
        LaunchedEffect(uiState.showSubtitleOverlay) {
            if (shouldRefetchSubtitles(uiState)) source.viewModel.controller.fetchAddonSubtitles()
        }
        val own = currentCompositionLocalContext
        CompositionLocalProvider(source.locals ?: own) {
            CompositionLocalProvider(own) {
                CompositionLocalProvider(LocalInXrPanel provides true) {
                    AnimatedVisibility(
                        visible = controlsShown,
                        enter = fadeIn(animationSpec = tween(FADE_MS)),
                        exit = fadeOut(animationSpec = tween(FADE_MS)),
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) { controls() }
                    }
                    // HF4 (hook H27): audio / subtitle selection and stream info; each fades on its own `visible`.
                    if (!menuOpen) {
                        XrPlayerControlsLink.overlays.entries.sortedBy { it.key }.forEach { (name, overlay) ->
                            key(name) { Box(modifier = Modifier.fillMaxSize()) { overlay() } }
                        }
                    }
                    menu?.invoke()
                }
            }
        }
    }

    /** HF11: the open subtitle menu has no track of any kind and no request is running. */
    internal fun shouldRefetchSubtitles(s: PlayerUiState): Boolean =
        s.showSubtitleOverlay && !s.isLoadingAddonSubtitles && s.subtitleTracks.isEmpty() &&
            s.serverSubtitleTracks.isEmpty() && s.addonSubtitles.isEmpty()
}

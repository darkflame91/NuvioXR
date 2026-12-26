package com.nuvio.tv.xr.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloseFullscreen
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.currentCompositionLocalContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
     * In xr: the VR/window toggle (R12) and, on the panel only, the HMD button (R8) and the exit button (P2.12).
     * - Toggle, 2D window: opens the immersive theater ([XrPlayerControlsLink.requestImmersive]; the handoff is P2.6).
     * - Toggle, panel: back to the window ([XrPlayerControlsLink.requestWindow]).
     * - HMD button: opens / closes the view-settings menu ([XrHmdMenu], P3.3b), which the theater passes to
     *   [PanelContent].
     * - Exit button: stops the video and leaves the player ([XrPlayerControlsLink.exitPlayer]).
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
        if (inPanel) {
            SlotButton(
                icon = Icons.Default.Close,
                contentDescription = stringResource(R.string.still_watching_exit),  // upstream's "Exit"
                onClick = { XrPlayerControlsLink.exitPlayer() },
                onFocused = onFocused,
            )
        }
    }

    /**
     * Hook H68 (one line at the top of `PlayerControlsOverlay`): where UP from the seek bar (live: from the buttons) goes.
     * The published controls carry the 2D window's requesters for its own skip button and next-episode card, which live in
     * the other window, so in the theater it is ours: the skip button ([XrSkipPrompt]), else the card ([XrPlayerPrompts]),
     * in upstream's order, else none. In the 2D window: upstream's.
     */
    @Composable
    fun upTarget(upstream: FocusRequester?): FocusRequester? = when {
        !LocalInXrPanel.current -> upstream
        else -> when (upFrom(XrSkipPrompt.shown, XrPlayerPrompts.cardShown)) {
            UpTarget.SKIP -> XrSkipPrompt.focusRequester
            UpTarget.CARD -> XrPlayerPrompts.cardFocus
            UpTarget.NONE -> null
        }
    }

    internal enum class UpTarget { NONE, SKIP, CARD }

    internal fun upFrom(skipShown: Boolean, cardShown: Boolean): UpTarget = when {
        skipShown -> UpTarget.SKIP
        cardShown -> UpTarget.CARD
        else -> UpTarget.NONE
    }

    /** Same look as upstream's private `ControlButton` (transparent, white circle when focused). */
    @Composable
    private fun SlotButton(
        icon: ImageVector,
        contentDescription: String,
        onClick: () -> Unit,
        onFocused: () -> Unit,
        modifier: Modifier = Modifier,
        containerColor: Color = Color.Transparent,
    ) {
        IconButton(
            onClick = onClick,
            modifier = modifier
                .size(NuvioTheme.spacing.xxxl)
                .onFocusChanged { if (it.isFocused) onFocused() },
            colors = IconButtonDefaults.colors(
                containerColor = containerColor,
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
     * P5.2 (R7b, D90): the controls as an opaque bar along the bottom edge of the panel, for VR video. [onHitTop]: how much of
     * the panel from the top (0..1) takes no pointer now: 0 with a menu, prompt or page, the part above the bar with the
     * bar, [NO_HIT] with nothing to point at. [onShown]: the bar starts to show.
     */
    class VrBar(val onHitTop: (Float) -> Unit, val onShown: () -> Unit)

    const val NO_HIT = 2f

    /**
     * OH3: the menu, whatever covers the player, and the next-episode card (which starts the next episode by itself). The
     * controls need none: a pinch beside them hides them, and they have buttons for the window and the exit.
     */
    internal fun backButtonShows(menuOpen: Boolean, modal: Boolean, card: Boolean, controlsShown: Boolean): Boolean =
        menuOpen || modal || card && !controlsShown

    /** [skipTop]: the upper edge of the skip button, [NO_HIT] while it does not show. */
    internal fun vrHitTop(controlsShown: Boolean, wholePanel: Boolean, barTop: Float, skipTop: Float = NO_HIT): Float =
        if (wholePanel) 0f else minOf(if (controlsShown) barTop else NO_HIT, skipTop)

    /** BL40: behind whole-panel content over VR video; upstream's scrims leave a bright picture showing through the text. */
    private val VR_BACKING = Color.Black.copy(alpha = 0.92f)

    /** Content of unbounded height: upstream's full-screen overlay shrinks to its controls. Its dark gradients vanish on black. */
    private fun Modifier.vrBar(onTop: (Float) -> Unit) = fillMaxSize()
        .wrapContentHeight(Alignment.Bottom, unbounded = true)
        .onGloballyPositioned {
            val height = it.findRootCoordinates().size.height
            if (height > 0) onTop((it.boundsInRoot().top / height).coerceIn(0f, 1f))
        }
        .clip(RoundedCornerShape(24.dp))
        .background(Color.Black)

    /**
     * Content of the immersive controls panel (a ComposeView in the panel's Presentation, src/xr `XrControlsPanel`).
     * Shows upstream's controls published by [XrPlayerControlsLink.Publish], with the locals of the 2D player (theme,
     * fonts, ViewModel store) under the panel's own platform locals (context, view, density, lifecycle, focus), and
     * fades them like the 2D controls. [onVisibleChanged] reports whether the controls (or the menu) are showing (the
     * panel hides its layer after the fade, PanelRedraw).
     *
     * P3.3b: [menu] (the theater's HMD view-settings menu, src/xr) is composed over the same locals; while
     * [XrHmdMenu.isOpen] the controls are hidden and the menu shows (it fades itself in and out).
     *
     * D103: [onOkSkips] reports whether the skip button ([XrSkipPrompt]) shows without the controls, so that OK means skip.
     *
     * OH3: with [onBack] (a bare hand points, which has no BACK button) whatever only BACK closes gets a button for it.
     */
    @Composable
    fun PanelContent(
        onVisibleChanged: (Boolean) -> Unit,
        menu: (@Composable () -> Unit)? = null,
        onFilmPlace: (XrPlayerPrompts.FilmPlace) -> Unit = {},
        vrBar: VrBar? = null,
        onOkSkips: (Boolean) -> Unit = {},
        onBack: (() -> Unit)? = null,
    ) {
        val reportOkSkips by rememberUpdatedState(onOkSkips)
        val reportVisible by rememberUpdatedState(onVisibleChanged)
        val source = XrPlayerControlsLink.current
        val controls = source?.controls
        if (source == null || controls == null) {
            LaunchedEffect(Unit) {
                reportVisible(false)
                reportOkSkips(false)
            }
            LaunchedEffect(vrBar) { vrBar?.onHitTop?.invoke(NO_HIT) }
            return
        }
        val uiState by source.viewModel.uiState.collectAsState()
        val recommendation by source.viewModel.postPlayRecommendationUiState.collectAsState()
        val menuOpen = menu != null && XrHmdMenu.isOpen
        val controlsShown = XrPlayerControlsLink.controlsVisible(uiState, recommendation) && !menuOpen
        val card = XrPlayerPrompts.cardMode(uiState, recommendation) != null
        val overlayShown = !menuOpen && (XrPlayerControlsLink.overlayVisible(uiState, recommendation) || card || XrPlayerPrompts.buffering(uiState))
        val modal = XrPlayerControlsLink.overlayVisible(uiState, recommendation)
        val (skipShown, skipCountdown) = XrSkipPrompt.track(source.viewModel, uiState, covered = menuOpen || modal)
        val okSkips = XrSkipPrompt.ownsKeys(uiState, skipShown)
        LaunchedEffect(okSkips) { reportOkSkips(okSkips) }
        var skipTop by remember { mutableFloatStateOf(0.6f) }
        val visible = controlsShown || menuOpen || overlayShown || skipShown
        val filmPlace = XrPlayerPrompts.filmPlace(recommendation)
        val reportFilmPlace by rememberUpdatedState(onFilmPlace)
        LaunchedEffect(filmPlace) { reportFilmPlace(filmPlace) }
        LaunchedEffect(visible) { reportVisible(visible) }
        var barTop by remember { mutableFloatStateOf(0.6f) }
        val hitTop = vrHitTop(controlsShown, menuOpen || modal || card, barTop, if (skipShown) skipTop else NO_HIT)
        LaunchedEffect(vrBar, hitTop) { vrBar?.onHitTop?.invoke(hitTop) }
        LaunchedEffect(vrBar, controlsShown) { if (controlsShown) vrBar?.onShown?.invoke() }
        // HF11: the subtitle button always shows on the panel (hook H31); with nothing to list, opening the menu asks
        // the subtitle addons again (the startup request may have failed or found nothing yet).
        LaunchedEffect(uiState.showSubtitleOverlay) {
            if (shouldRefetchSubtitles(uiState)) source.viewModel.controller.fetchAddonSubtitles()
        }
        val own = currentCompositionLocalContext
        CompositionLocalProvider(source.locals ?: own) {
            CompositionLocalProvider(own) {
                CompositionLocalProvider(LocalInXrPanel provides true) {
                    // BL40 (R7b, D90): menus, pages and prompts over VR video get a dark backing over the panel's own area. Not the
                    // subtitle delay: it has its own, and the subtitles must stay in view.
                    AnimatedVisibility(
                        visible = vrBar != null && (menuOpen || modal && !XrSubtitleTiming.stripOpen(uiState)),
                        enter = fadeIn(animationSpec = tween(FADE_MS)),
                        exit = fadeOut(animationSpec = tween(FADE_MS)),
                    ) {
                        Box(modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(24.dp)).background(VR_BACKING))
                    }
                    AnimatedVisibility(
                        visible = controlsShown,
                        enter = fadeIn(animationSpec = tween(FADE_MS)),
                        exit = fadeOut(animationSpec = tween(FADE_MS)),
                    ) {
                        Box(modifier = if (vrBar != null) Modifier.vrBar { barTop = it } else Modifier.fillMaxSize()) { controls() }
                    }
                    XrSkipPrompt.Button(source.viewModel, uiState, skipShown, skipCountdown) { skipTop = it }
                    // HF4, P2.11 (hook H27): menus, side panels, loading, error, recommendation page; each fades on its
                    // own `visible`. The names sort them bottom to top.
                    if (!menuOpen) {
                        XrPlayerControlsLink.overlays.entries.sortedBy { it.key }.forEach { (name, overlay) ->
                            key(name) {
                                Box(modifier = Modifier.fillMaxSize()) {
                                    if (name == FILM_WINDOW_KEY) {
                                        // Upstream's small player window at the top right of the recommendation page.
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .padding(end = FILM_WINDOW_PAD_DP.dp, top = FILM_WINDOW_PAD_DP.dp)
                                                .fillMaxWidth(FILM_WINDOW_SHARE)
                                                .aspectRatio(16f / 9f),
                                        ) { overlay() }
                                    } else {
                                        overlay()
                                    }
                                }
                            }
                        }
                        XrPlayerPrompts.Content(source.viewModel, uiState, recommendation)
                    }
                    menu?.invoke()
                    if (onBack != null && backButtonShows(menuOpen, modal, card, controlsShown)) {
                        // The top middle: menus hang at the left and right edges, the device stats and the film window in the corners.
                        Box(Modifier.fillMaxSize().padding(top = 12.dp)) {
                            SlotButton(
                                icon = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.cd_back),
                                onClick = onBack,
                                onFocused = {},
                                modifier = Modifier.align(Alignment.TopCenter),
                                containerColor = Color.Black.copy(alpha = 0.7f),
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Hook H48 (in place of Compose's `Dialog(` where the player opens one): a dialog is its own Android window, which the
     * theater's panel cannot host (it would open on the 2D display or fail). Inside the panel the content is drawn
     * centred over the player instead, keeps the focus, and BACK dismisses it ([XrPlayerControlsLink.onBack]).
     * Everywhere else this is exactly `Dialog`.
     */
    @Composable
    fun DialogOrPanel(
        onDismissRequest: () -> Unit,
        properties: DialogProperties = DialogProperties(),
        content: @Composable () -> Unit,
    ) {
        if (!LocalInXrPanel.current) {
            Dialog(onDismissRequest = onDismissRequest, properties = properties, content = content)
            return
        }
        val latest by rememberUpdatedState(onDismissRequest)
        DisposableEffect(Unit) {
            val dismiss: () -> Unit = { latest() }
            XrPlayerControlsLink.panelDialogOpened(dismiss)
            onDispose { XrPlayerControlsLink.panelDialogClosed(dismiss) }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.6f))
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup(),
            contentAlignment = Alignment.Center,
        ) { content() }
    }

    /** P2.11: the [XrPlayerControlsLink.overlays] name of upstream's player window on the recommendation page, and where
     *  upstream puts it (`postPlayRecommendationPlayerWidth` / `Padding`); the theater puts the film there. */
    const val FILM_WINDOW_KEY = "recommendationWindow"
    const val FILM_WINDOW_SHARE = 0.32f
    const val FILM_WINDOW_PAD_DP = 32

    /** HF11: the open subtitle menu has no track of any kind and no request is running. */
    internal fun shouldRefetchSubtitles(s: PlayerUiState): Boolean =
        s.showSubtitleOverlay && !s.isLoadingAddonSubtitles && s.subtitleTracks.isEmpty() &&
            s.serverSubtitleTracks.isEmpty() && s.addonSubtitles.isEmpty()
}

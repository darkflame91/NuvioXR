package com.nuvio.tv.xr.player

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalContext
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.currentCompositionLocalContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import com.nuvio.tv.ui.screens.player.PlayerEvent
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayMode
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.ui.screens.player.cancelStreamFallback
import com.nuvio.tv.xr.XrFeaturePolicy

/**
 * The seam between the 2D player and the immersive controls panel (task P2.4; ARCHITECTURE.md §4, D17, D64).
 *
 * Writers (all in the 2D `PlayerScreen`, no-ops outside xr):
 * - [attach] / [detach]: the live [PlayerViewModel] while `PlayerScreen` is composed (from hook H20,
 *   [com.nuvio.tv.xr.pointer.XrPlayerPointerBridge.Bind]).
 * - [Publish] (hook H7b): wraps upstream's `PlayerControlsOverlay(...)` call. It composes the controls in place as
 *   before and hands the very same composable lambda, plus the composition locals of that spot (theme, fonts, the
 *   back-stack ViewModel store), to the panel. The lambda reads `uiState` through its `State` delegate and the
 *   timeline through the ViewModel, so the panel stays live even when the 2D composition is paused (MainActivity
 *   stopped behind the immersive activity).
 *
 * Reader: the immersive panel ([current], [XrPlayerControlsSlot.PanelContent]); it never touches upstream code.
 *
 * P2.6a: [attach] / [detach] also report to [PlayerSessionBroker], which runs the handoff; [requestImmersive] /
 * [requestWindow] delegate to it (ARCHITECTURE-handoff.md §2.1). The panel side keeps reading [current] unchanged.
 */
object XrPlayerControlsLink {
    private const val TAG = "NuvioXR"

    /** The immersive activity (src/xr); named here because src/main cannot reference the xr source set. */
    const val IMMERSIVE_ACTIVITY = "com.nuvio.tv.xr.XrPlayerActivity"
    /** Opens the immersive theater (P2.4: controls panel over a placeholder screen; P2.6: the player handoff). */
    const val ACTION_ENTER_THEATER = "com.nuvio.xr.action.ENTER_THEATER"
    /** Makes a running immersive activity end its session and finish (`XrPlayerActivity.ACTION_EXIT_IMMERSIVE`). */
    const val ACTION_EXIT_IMMERSIVE = "com.nuvio.xr.action.EXIT_IMMERSIVE"

    /** What the panel shows. [controls] is null until the 2D controls were composed once. */
    class Source internal constructor(
        val viewModel: PlayerViewModel,
        val controls: (@Composable () -> Unit)?,
        val locals: CompositionLocalContext?,
        /** Height of the 2D window in dp, so the panel lays the controls out at the same size (PanelLayout). */
        val windowHeightDp: Int,
    )

    /** Snapshot state, main thread. */
    var current: Source? by mutableStateOf(null)
        private set

    /** Set by the immersive activity while its theater runs: closes the theater (the broker's CloseImmersive). */
    @Volatile
    var exitHandler: (() -> Unit)? = null

    internal fun attach(viewModel: PlayerViewModel) {
        if (current?.viewModel !== viewModel) {
            current = Source(viewModel, null, null, 0)
            overlays.clear()
            overlayOwner = null
        }
        PlayerSessionBroker.onPlayerAttached(viewModel)
    }

    internal fun detach(viewModel: PlayerViewModel) {
        if (current?.viewModel === viewModel) current = null
        if (overlayOwner === viewModel) {
            overlays.clear()
            overlayOwner = null
        }
        PlayerSessionBroker.onPlayerDetached(viewModel)
    }

    internal fun publishControls(
        viewModel: PlayerViewModel,
        controls: @Composable () -> Unit,
        locals: CompositionLocalContext,
        windowHeightDp: Int,
    ) {
        if (isStale(viewModel)) return
        val s = current
        if (s != null && s.viewModel === viewModel && s.controls === controls && s.locals == locals &&
            s.windowHeightDp == windowHeightDp
        ) return
        current = Source(viewModel, controls, locals, windowHeightDp)
    }

    /**
     * HF14: another player attached after [viewModel]. An older `PlayerScreen` can still be composed (its window is
     * stopped, or it is leaving) and recompose; it must not take the theater's controls and subtitles back.
     */
    private fun isStale(viewModel: PlayerViewModel): Boolean =
        current?.viewModel.let { it != null && it !== viewModel }

    /**
     * Hook H7b (two lines in `PlayerScreen`, around the `PlayerControlsOverlay(...)` call). Composes [content] in place
     * exactly as before; in xr it also publishes it for the panel.
     */
    @Composable
    fun Publish(viewModel: PlayerViewModel, content: @Composable () -> Unit) {
        content()
        if (!XrFeaturePolicy.isXr) return
        val locals = currentCompositionLocalContext
        val heightDp = LocalConfiguration.current.screenHeightDp
        SideEffect { publishControls(viewModel, content, locals, heightDp) }
    }

    /**
     * HF4, P2.11: upstream overlays that `PlayerScreen` composes beside the controls (menus, pause, side panels,
     * loading, error, recommendation page), published by hook H27 like H7b publishes the controls; the panel composes them over the controls
     * ([XrPlayerControlsSlot.PanelContent]). Each takes its own `visible` and fades itself. Main thread.
     */
    val overlays = mutableStateMapOf<String, @Composable () -> Unit>()
    private var overlayOwner: PlayerViewModel? = null

    /**
     * Hook H27 (two lines in `PlayerScreen` around an overlay call, e.g. `AudioSelectionOverlay(...)`). Composes
     * [content] in place exactly as before; in xr it also publishes it under [key] for the panel.
     */
    @Composable
    fun PublishOverlay(viewModel: PlayerViewModel, key: String, content: @Composable () -> Unit) {
        content()
        if (!XrFeaturePolicy.isXr) return
        SideEffect {
            if (isStale(viewModel)) return@SideEffect
            if (overlayOwner !== viewModel) {
                overlays.clear()
                overlayOwner = viewModel
            }
            if (overlays[key] !== content) overlays[key] = content
        }
    }

    /** P2.11: dialogs open inside the panel ([XrPlayerControlsSlot.DialogOrPanel]), newest last. Main thread. */
    private val panelDialogs = mutableStateListOf<() -> Unit>()

    internal fun panelDialogOpened(dismiss: () -> Unit) { panelDialogs += dismiss }

    internal fun panelDialogClosed(dismiss: () -> Unit) { panelDialogs -= dismiss }

    /**
     * Whether something published beside the controls ([overlays]) or a prompt ([XrPlayerPrompts]) owns the panel: error,
     * loading, side panels, prompts, menus.
     */
    fun overlayVisible(s: PlayerUiState, r: PostPlayRecommendationUiState = PostPlayRecommendationUiState()): Boolean =
        panelDialogs.isNotEmpty() || XrPlayerPrompts.modalOpen(s, r)

    /** Latest `handleBackPress` of the composed 2D `PlayerScreen` (hook H22); main thread. */
    private var backHandler: (() -> Unit)? = null

    private var exited: (() -> Boolean)? by mutableStateOf(null)

    /** RV7: upstream's `returnToDetailsFromEndPrompt` of the composed 2D `PlayerScreen` (hook H22). */
    private var endPromptExit: (() -> Unit)? = null

    /** P2.12: upstream's `exitPlayer` of the composed 2D `PlayerScreen` (hook H22). */
    private var playerExit: (() -> Unit)? = null

    /** The player whose end-of-episode question was already refused: upstream's lambda must not navigate twice. */
    private var endPromptRefusedBy: java.lang.ref.WeakReference<PlayerViewModel>? = null

    /** The composed player has left (upstream's `exitDispatched`): every exit of its screen, whoever triggered it. */
    val playerExited: Boolean get() = exited?.invoke() == true

    /**
     * Hook H22 (one line before upstream's `BackHandler {` in `PlayerScreen`): publishes the player's own back logic
     * (close panel / overlay / dialog, hide controls, ... exit) for the immersive theater's B/Y (P2.5b). Needed
     * because `MainActivity` is stopped while the immersive activity is in front, so its lifecycle-aware
     * `BackHandler` is disabled. P2.11: also publishes whether the player has left ([playerExited]): the session count
     * alone stays above zero while an older player waits in the back stack. RV7: also publishes the end-of-episode
     * question's "no" ([returnFromEndPrompt]). P2.12: also publishes the plain exit ([exitPlayer]). No-op outside xr.
     */
    @Composable
    fun PublishBack(
        handleBackPress: () -> Unit,
        returnFromEndPrompt: () -> Unit,
        exitPlayer: () -> Unit,
        exitDispatched: () -> Boolean,
    ) {
        if (!XrFeaturePolicy.isXr) return
        val latest by rememberUpdatedState(handleBackPress)
        val latestEnd by rememberUpdatedState(returnFromEndPrompt)
        val latestExit by rememberUpdatedState(exitPlayer)
        DisposableEffect(Unit) {
            val handler: () -> Unit = { latest() }
            val end: () -> Unit = { latestEnd() }
            val exit: () -> Unit = { latestExit() }
            backHandler = handler
            endPromptExit = end
            playerExit = exit
            exited = exitDispatched
            onDispose {
                if (backHandler === handler) backHandler = null
                if (endPromptExit === end) endPromptExit = null
                if (playerExit === exit) playerExit = null
                if (exited === exitDispatched) exited = null
            }
        }
    }

    /** What one BACK does in the theater ([backStep]). */
    internal enum class BackStep {
        /** Closes the newest dialog inside the panel. */
        DIALOG,
        /** What it was meant for went away by itself just before ([XrBackTarget]): this one does nothing. */
        JUST_GONE,
        /** Upstream has left the player already: this press must not act on the 2D screens behind it. */
        LEFT,
        DISMISS_SKIP,
        /** Leaves the film as the exit button does ([exitPlayer]). */
        LEAVE,
        /** "No" to the still-watching question; upstream then leaves by itself. */
        END_STILL_WATCHING,
        /** Closes the open menu while the recommendation is fetched. */
        DISMISS_MENU,
        HIDE_CONTROLS,
        /** Closes what is open the way the 2D player does. */
        UPSTREAM,
    }

    /**
     * P2.14 (D125): what is open closes first; with nothing open BACK leaves the film as the exit button does. A loading page
     * (first start, source change, next episode), the error page and "no" to the end-of-episode question leave it too.
     */
    internal fun backStep(
        s: PlayerUiState, r: PostPlayRecommendationUiState, skipShown: Boolean = false, dialogOpen: Boolean = false,
        left: Boolean = false, justGone: Boolean = false, click: Boolean = false,
    ): BackStep = nextStep(s, r, skipShown, dialogOpen, left).let {
        if (it == BackStep.LEAVE && justGone && !click) BackStep.JUST_GONE else it
    }

    private fun nextStep(
        s: PlayerUiState, r: PostPlayRecommendationUiState, skipShown: Boolean, dialogOpen: Boolean, left: Boolean,
    ): BackStep = when {
        left -> BackStep.LEFT
        dialogOpen -> BackStep.DIALOG
        // D103: BACK dismisses the skip button first, as in 2D.
        XrSkipPrompt.ownsKeys(s, skipShown) -> BackStep.DISMISS_SKIP
        exitRoute(s, r, left = false).let { it == ExitRoute.ERROR || it == ExitRoute.END_PROMPT || it == ExitRoute.BY_ITSELF } ->
            BackStep.LEAVE
        // While it searches for the next episode, upstream's back only takes the (covered) card away.
        XrPlayerPrompts.loading(s, r) && !XrMenuExit.menuOpen(s, dialogOpen = false) -> BackStep.LEAVE
        backLeavesPlayer(s, r) -> BackStep.LEAVE
        // The composed handler asks its own, possibly stale "the skip button shows" before it gets to this prompt.
        XrPlayerPrompts.cardMode(s, r) is PostPlayMode.StillWatching -> BackStep.END_STILL_WATCHING
        // P6.8c: while the recommendation is fetched, upstream's back leaves the player before it looks at what is open.
        r.isLoadingRecommendation && !r.isVisible && XrMenuExit.dismissEvent(s) != null -> BackStep.DISMISS_MENU
        r.isLoadingRecommendation && !r.isVisible && controlsVisible(s, r) -> BackStep.HIDE_CONTROLS
        else -> BackStep.UPSTREAM
    }

    private val backTarget = XrBackTarget()

    /** The panel: whether BACK would close something now; null when the panel goes. Main thread. */
    internal fun onBackTarget(open: Boolean?) =
        if (open == null) backTarget.reset() else backTarget.onChange(open, SystemClock.uptimeMillis())

    /** The viewer pressed a button, a key or the trigger in the theater. Main thread. */
    fun onViewerAct() = backTarget.onAct(SystemClock.uptimeMillis())

    /**
     * Theater BACK (B/Y), one [backStep]. Returns false when no player is composed (nothing to go back in; the caller closes
     * the theater instead, [leaveWithoutChoice]). [click]: a button on the panel did it; it was aimed at, so what went away
     * just before does not matter (BL62). Main thread.
     */
    fun onBack(click: Boolean = false): Boolean {
        val vm = current?.viewModel
        if (vm == null) {
            panelDialogs.lastOrNull()?.let {
                it()
                return true
            }
            val handler = backHandler ?: return false
            handler()
            return true
        }
        val s = vm.uiState.value
        val r = vm.postPlayRecommendationUiState.value
        val step = backStep(s, r, XrSkipPrompt.shown, panelDialogs.isNotEmpty(), hasLeft(vm),
            justGone = backTarget.justGone(SystemClock.uptimeMillis()), click = click)
        Log.i(TAG, "back: $step")
        backTarget.spend()
        val hides = step == BackStep.JUST_GONE || step == BackStep.HIDE_CONTROLS || step == BackStep.UPSTREAM && controlsVisible(s, r)
        if (hides) com.nuvio.tv.xr.pointer.XrPlayerPointerBridge.onHiddenByBack()
        when (step) {
            BackStep.JUST_GONE -> Unit
            BackStep.DIALOG -> panelDialogs.lastOrNull()?.invoke()
            BackStep.LEFT, BackStep.LEAVE -> leaveFilm(button = false)
            BackStep.DISMISS_SKIP -> vm.onEvent(PlayerEvent.OnDismissSkipIntro)
            BackStep.END_STILL_WATCHING -> vm.onEvent(PlayerEvent.OnDismissStillWatchingPrompt)
            BackStep.DISMISS_MENU -> {
                XrMenuExit.dismissEvent(s)?.let(vm::onEvent)
                vm.scheduleHideControls()
            }
            BackStep.HIDE_CONTROLS -> vm.hideControls()
            BackStep.UPSTREAM -> (backHandler ?: return false)()
        }
        return true
    }

    /** [vm]'s screen was left already ([exitPlayer] works once per player). */
    private fun hasLeft(vm: PlayerViewModel): Boolean = playerExited || endPromptRefusedBy?.get() === vm

    private fun refuseEndPrompt(vm: PlayerViewModel, end: () -> Unit) {
        if (endPromptRefusedBy?.get() !== vm) {
            endPromptRefusedBy = java.lang.ref.WeakReference(vm)
            end()
        }
        PlayerSessionBroker.onPlayerExited()  // this exit does not set upstream's exitDispatched
    }

    /**
     * P2.12, the panel's exit button, and BACK with nothing open (P2.14): stops the video and goes to the screen that leaving
     * the 2D player leads to. It closes nothing first. Upstream's own exits save the progress and navigate; the broker then
     * sees that the player has left and closes the theater (D69). They read the state live, so an episode switch in VR counts.
     * Never changes the stored start mode (D124). Main thread.
     */
    fun exitPlayer() = leaveFilm(button = true)

    /** [exitPlayer]; [button] false: B/Y or BACK, which a card that shows after all takes over (BL62). */
    private fun leaveFilm(button: Boolean) {
        val vm = current?.viewModel
        val route = if (vm == null) null else exitRoute(
            vm.uiState.value, vm.postPlayRecommendationUiState.value, left = hasLeft(vm),
        )
        val run = when (route) {
            // Left already: nothing may navigate twice, but a theater that is still open closes.
            ExitRoute.NONE -> PlayerSessionBroker::onPlayerExited
            ExitRoute.PLAYER -> playerExit
            ExitRoute.ERROR -> backHandler
            ExitRoute.END_PROMPT -> endPromptExit?.let { end -> { refuseEndPrompt(vm!!, end) } }
            ExitRoute.BY_ITSELF -> { { PlayerSessionBroker.onPlayerNeedsWindow(button) } }
            null -> null
        }
        if (vm != null && stopsSourceSearch(route, canLeave = run != null)) stopSourceSearch(vm)
        // No composed player to leave: as the toggle, so that the button always closes the theater.
        if (run == null) leaveWithoutChoice() else run()
    }

    /** Whether [exitPlayer] ends the search for a source. [canLeave] false: the player can't exit and plays on in the window. */
    internal fun stopsSourceSearch(route: ExitRoute?, canLeave: Boolean): Boolean = canLeave && when (route) {
        // BY_ITSELF may still stay, for the next episode (BL62); at a natural end no source is starting.
        null, ExitRoute.NONE, ExitRoute.BY_ITSELF -> false
        ExitRoute.PLAYER, ExitRoute.ERROR, ExitRoute.END_PROMPT -> true
    }

    /**
     * Upstream's `stopAndRelease` leaves these running until the ViewModel is cleared, which waits for the window: the next
     * source would start, with sound, after the film was left on its loading page.
     */
    private fun stopSourceSearch(vm: PlayerViewModel) {
        val c = vm.controller
        c.sourceStartupTimeoutJob?.cancel()
        c.sourceFallbackJob?.cancel()
        c.cancelStreamFallback()
        c.torrentStreamJob?.cancel()
    }

    /** Which of upstream's ways out [exitPlayer] takes. */
    internal enum class ExitRoute {
        NONE, PLAYER, ERROR, END_PROMPT,
        /** Upstream leaves as soon as its window runs again; a second exit would go back one screen too many. */
        BY_ITSELF,
    }

    /** Upstream's order in `handleBackPress`: recommendation page, end-of-episode question, error. [left]: it has left already. */
    internal fun exitRoute(s: PlayerUiState, r: PostPlayRecommendationUiState, left: Boolean): ExitRoute = when {
        left -> ExitRoute.NONE
        XrPlayerPrompts.leavesPlayer(s, r) -> ExitRoute.BY_ITSELF
        endPromptRefused(s, r) -> ExitRoute.END_PROMPT
        s.error != null && !r.isVisible && !r.isLoadingRecommendation -> ExitRoute.ERROR
        else -> ExitRoute.PLAYER
    }

    /** True when the player's "back" means "no" to the end-of-episode question (upstream's order of `handleBackPress`). */
    internal fun endPromptRefused(s: PlayerUiState, r: PostPlayRecommendationUiState): Boolean =
        !r.isVisible && !r.isLoadingRecommendation && XrPlayerPrompts.endPromptEpisode(s) != null

    /**
     * True when upstream's `handleBackPress` would reach its final `exitPlayer()`: no error, post-play, overlay,
     * panel, dialog or controls to close first (state-backed branches only; check at every upstream merge). The loading
     * page covers the controls, so there `showControls` is nothing to close (P6.8c: Back took two presses).
     */
    fun backLeavesPlayer(s: PlayerUiState, r: PostPlayRecommendationUiState = PostPlayRecommendationUiState()): Boolean =
        !r.isVisible && s.error == null && !s.playbackEnded && s.postPlayMode == null &&
            (!s.showControls || XrPlayerPrompts.loading(s, r)) &&
            !s.showAudioOverlay && !s.showSubtitleOverlay && !s.showStreamInfoOverlay && !s.showPauseOverlay &&
            !s.showMoreDialog && !s.showSubtitleTimingDialog && !s.showSubtitleDelayOverlay &&
            !s.showSubtitleStylePanel && !s.showPartyPanel && !s.showSourcesPanel && !s.showChaptersPanel &&
            !s.showEpisodesPanel

    /**
     * Theater keys: whether [keyCode] goes to the panel now: the controls, the P3.3b HMD menu ([XrHmdMenu]) or an overlay
     * are showing, or the next-episode card or the skip button takes OK. Otherwise the key only shows the controls.
     */
    fun panelTakesKey(keyCode: Int): Boolean {
        if (XrHmdMenu.isOpen) return true
        val vm = current?.viewModel ?: return false
        return panelTakesKey(keyCode, vm.uiState.value, vm.postPlayRecommendationUiState.value, XrSkipPrompt.shown)
    }

    internal fun panelTakesKey(keyCode: Int, s: PlayerUiState, r: PostPlayRecommendationUiState, skipShown: Boolean = false): Boolean =
        controlsVisible(s, r) || overlayVisible(s, r) ||
            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER && (XrPlayerPrompts.cardTakesSelect(s, r) || XrSkipPrompt.ownsKeys(s, skipShown)))

    /** P6.8c: a click beside what is open closes it ([XrMenuExit.closesOutside]); 2D window and theater, main thread. */
    fun menuClosesOutside(): Boolean {
        val vm = current?.viewModel
        if (vm == null) return XrHmdMenu.isOpen || panelDialogs.isNotEmpty()
        return XrMenuExit.closesOutside(vm.uiState.value, vm.postPlayRecommendationUiState.value, XrHmdMenu.isOpen,
            panelDialogs.isNotEmpty())
    }

    /** P6.8c: upstream's style panel shows, on top of nothing else: its empty parts are the menu too. */
    fun stylePanelOpen(): Boolean =
        !XrHmdMenu.isOpen && panelDialogs.isEmpty() && current?.viewModel?.uiState?.value?.showSubtitleStylePanel == true

    /** P6.8c: one press of BACK where [menuClosesOutside] (there it never leaves the player). Main thread. */
    fun closeTop() {
        if (!XrHmdMenu.close()) onBack(click = true)
    }

    /** P6.8c: a dialog is open inside the panel ([XrPlayerControlsSlot.DialogOrPanel]). */
    internal val panelDialogOpen: Boolean get() = panelDialogs.isNotEmpty()

    /**
     * The trigger was pressed beside the panel (P5.2, VR video: beside the bar, or while nothing shows). It closes an open
     * menu (P6.8c). With [toggleControls] (VR video) it is otherwise a tap on the bare 2D player: shows or hides the
     * controls; prompts and pages are left alone. Main thread.
     */
    fun onTapOffPanel(toggleControls: Boolean = true) {
        onViewerAct()
        if (menuClosesOutside()) {
            Log.i(TAG, "press beside the panel closes the menu")
            closeTop()
            return
        }
        if (!toggleControls) return
        val vm = current?.viewModel ?: return
        if (XrHmdMenu.isOpen || overlayVisible(vm.uiState.value, vm.postPlayRecommendationUiState.value)) return
        com.nuvio.tv.xr.pointer.XrPlayerPointerBridge.onBackgroundTap()
    }

    /** Theater keys: show the controls (or restart their hide timer) as pointer activity does (P1.3 bridge). */
    fun showControls() {
        XrSkipPrompt.onControlsByKey()
        com.nuvio.tv.xr.pointer.XrPlayerPointerBridge.onKeyActivity()
    }

    /**
     * The theater opened with the controls up: they get their full time again, most of which entering has taken. Does nothing
     * while they are hidden.
     */
    fun keepControls() {
        val vm = current?.viewModel ?: return
        if (controlsVisible(vm.uiState.value)) vm.scheduleHideControls()
    }

    /**
     * Mirrors upstream's `playerControlsVisible` in `PlayerScreen`: the panel follows the same show/hide as the 2D
     * controls; also off under the end-of-episode question, which covers them. Check at every upstream merge
     * (UPSTREAM_HOOKS "Upstream inputs reused in place").
     */
    fun controlsVisible(s: PlayerUiState, r: PostPlayRecommendationUiState = PostPlayRecommendationUiState()): Boolean =
        !r.isVisible && XrPlayerPrompts.endPromptEpisode(s) == null && s.showControls && s.error == null &&
            !s.showLoadingOverlay && !s.showPauseOverlay &&
            !s.showStreamInfoOverlay &&
            !s.showSubtitleStylePanel &&
            !s.showSubtitleDelayOverlay &&
            !s.showEpisodesPanel &&
            !s.showSourcesPanel && !s.showChaptersPanel &&
            !s.showPartyPanel &&
            !s.showAudioOverlay &&
            !s.showSubtitleOverlay &&
            !(s.showSpeedDialog || s.showDiscTitlesDialog) &&
            s.postPlayMode !is PostPlayMode.StillWatching

    /**
     * VR/window toggle in the 2D window: starts the handoff ([PlayerSessionBroker], ARCHITECTURE-handoff.md §2.1). Until P2.6b
     * the theater screen stays the placeholder (the video keeps its 2D surface) but playback no longer pauses (H4).
     */
    fun requestImmersive(context: Context) {
        PlayerSessionBroker.requestImmersive(context, byViewer = true)
    }

    /**
     * VR/window toggle on the panel: back to the window through the broker, and films open there from now on (D124). If the
     * broker has no handoff to leave, the theater is closed directly so the toggle always works.
     */
    fun requestWindow() = leaveTheater(byViewer = true)

    /** Back to the window where no player can be left (BACK or exit without one); the stored start mode stays. */
    fun leaveWithoutChoice() = leaveTheater(byViewer = false)

    private fun leaveTheater(byViewer: Boolean) {
        if (PlayerSessionBroker.requestWindow(byViewer)) return
        exitHandler?.invoke() ?: Log.w(TAG, "XrPlayerControlsLink: no immersive theater to leave")
    }
}

package com.nuvio.tv.xr.player

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.nuvio.tv.MainActivity
import com.nuvio.tv.core.player.PlayerSessionTracker
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.xr.XrFeaturePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * The VR ↔ window player handoff of NuvioXR (task P2.6a; ARCHITECTURE-handoff.md §2.1, D7, D68, D69). Executes the effects of
 * the pure [PlayerHandoff] machine: starts / closes the immersive theater, brings the 2D window back, runs the 2D
 * player's held lifecycle bodies (hook H4) and, from P2.6b, moves the video output ([video]).
 *
 * Inputs: hook H4 ([lifecycleGate]), the controls seam ([XrPlayerControlsLink]: H20 attach/detach, the VR/window
 * toggle), the immersive activity (theater sessions: [onImmersiveCreated], [onImmersiveLifecycle], [onImmersiveReady])
 * and, while a handoff is active, upstream's player session tracker and the session player's `uiState` (D69).
 *
 * Outside xr every entry point is a no-op and [lifecycleGate] runs the body at once. Main thread only.
 */
object PlayerSessionBroker {
    private const val TAG = "NuvioXR"

    /** P2.6b: moves the session player's video output onto the theater screen and back (set by the theater). */
    interface ImmersiveVideo {
        fun attach(viewModel: PlayerViewModel)
        fun detach(viewModel: PlayerViewModel)
    }

    private val machine = PlayerHandoff()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }
    private val timers = HashMap<PlayerHandoff.Timer, Runnable>()
    private var appContext: Context? = null
    private var monitor: Job? = null
    private var returnWatch: Job? = null

    /** The activity whose window showed the player when the handoff started (HF14). */
    private var window: WeakReference<Activity>? = null

    /** Set by the theater (P2.6b) while it can show video; null in P2.6a (the screen stays the placeholder). */
    var video: ImmersiveVideo? = null

    /** Current handoff state (diagnostics, theater). */
    val state: PlayerHandoff.State get() = machine.state

    /** P6.7b: see [PlayerHandoff.theaterExpected]. */
    val theaterExpected: Boolean get() = machine.theaterExpected

    private val theaterComing = MutableStateFlow(false)

    /**
     * Hook H82, before an ExoPlayer is built: waits while the theater is coming up (P2.13), so that the film's first picture and
     * sound are the theater's. Returns at once when no theater is coming, also when it failed or the viewer went back.
     */
    suspend fun awaitTheater() {
        if (!theaterComing.value) return
        Log.i(TAG, "handoff: the film waits for the theater")
        theaterComing.first { !it }
        Log.i(TAG, "handoff: the film goes on (${machine.state})")
    }

    /**
     * Hook H83, where a new player looks at the window's lifecycle to see whether the app is in the background: behind the
     * theater the window is paused or stopped, yet the player is in front. Taken for the background, errors would wait for a
     * return that never comes, and other sources would not be tried.
     */
    val playerInFront: Boolean get() = machine.playerInFront

    /** P2.14: see [PlayerHandoff.filmLeft]. */
    val filmLeft: Boolean get() = machine.filmLeft

    /** P2.14: when a film was last left from the theater (`uptimeMillis`, as key events); null: never. */
    var filmLeftAtMs: Long? = null
        private set

    // --- hook H4 ---

    /**
     * Hook H4 (two lines wrapping the `when (event)` of `PlayerScreen`'s lifecycle observer). Outside xr, and in xr while
     * no handoff is active, runs [body] at once. During a handoff the player's START/RESUME/PAUSE/STOP bodies run only
     * when the merged foreground lifecycle (window or theater) crosses their level (D68).
     */
    fun lifecycleGate(viewModel: PlayerViewModel, event: Lifecycle.Event, body: () -> Unit) {
        if (!XrFeaturePolicy.isXr) {
            body()
            return
        }
        if (machine.state != PlayerHandoff.State.WINDOW) Log.i(TAG, "handoff: window $event (${machine.state})")
        execute(machine.onWindowEvent(viewModel, event, body))
    }

    // --- the controls seam (XrPlayerControlsLink) ---

    internal fun onPlayerAttached(viewModel: PlayerViewModel) {
        if (XrFeaturePolicy.isXr) execute(machine.onPlayerAttached(viewModel))
    }

    internal fun onPlayerDetached(viewModel: PlayerViewModel) {
        if (XrFeaturePolicy.isXr) execute(machine.onPlayerDetached(viewModel))
    }

    /**
     * VR/window toggle in the 2D window. Returns false when refused (already entering / immersive); a request made while
     * leaving is queued and counts as accepted (BL39). [byViewer]: a switch on purpose, which [XrStartMode] remembers.
     */
    fun requestImmersive(context: Context, byViewer: Boolean = false): Boolean {
        if (!XrFeaturePolicy.isXr) return false
        appContext = context.applicationContext
        window = context.findActivity()?.let { WeakReference(it) }
        // A start that fails or is cancelled never moves the video, but the window's surface may still be made anew.
        (machine.player as? PlayerViewModel)?.let(::keepPaused)
        val effects = machine.requestImmersive(byViewer)
        if (effects.isEmpty()) Log.i(TAG, "handoff: VR request ignored in ${machine.state} (handoff active or already queued)")
        if (effects.any { it is PlayerHandoff.Effect.Arm && it.timer == PlayerHandoff.Timer.QUEUED }) {
            Log.i(TAG, "handoff: VR request queued in ${machine.state} until leaving is finished")
        }
        execute(effects)
        return effects.isNotEmpty()
    }

    /** The player has left its screen while in VR; harmless when the handoff already leaves. */
    internal fun onPlayerExited() {
        if (XrFeaturePolicy.isXr) execute(machine.onPlayerExited())
    }

    /** Upstream will leave the player as soon as its window runs again ([PlayerHandoff.needsWindow]); harmless when leaving. */
    internal fun onPlayerNeedsWindow() {
        if (XrFeaturePolicy.isXr) execute(machine.onPlayerNeedsWindow())
    }

    /**
     * Panel toggle / B-Y without a player. Returns false when there is no handoff to leave and nothing queued. [byViewer] as
     * in [requestImmersive].
     */
    fun requestWindow(byViewer: Boolean = false): Boolean {
        if (!XrFeaturePolicy.isXr) return false
        val effects = machine.requestWindow(byViewer)
        execute(effects)
        return effects.isNotEmpty()
    }

    // --- the immersive activity (src/xr XrPlayerActivity, theater sessions only) ---

    fun onImmersiveCreated(activity: Context) {
        if (!XrFeaturePolicy.isXr) return
        if (appContext == null) appContext = activity.applicationContext
        execute(machine.onImmersiveCreated(activity))
    }

    fun onImmersiveLifecycle(activity: Context, event: Lifecycle.Event) {
        if (!XrFeaturePolicy.isXr) return
        if (machine.state != PlayerHandoff.State.WINDOW) Log.i(TAG, "handoff: theater $event (${machine.state})")
        execute(machine.onImmersiveEvent(activity, event))
    }

    /** The theater shows (session visible). */
    fun onImmersiveReady() {
        if (XrFeaturePolicy.isXr) execute(machine.onImmersiveReady())
    }

    /**
     * To be called before the film's picture moves to another surface. Upstream starts the film at every first frame on a new
     * surface unless its own pause button was used; the headset's or headphones' media key, the system's media controls and
     * another app taking the sound pause it without that mark. So the mark is set here; upstream clears it when the film plays.
     */
    fun keepPaused(viewModel: PlayerViewModel) {
        val player = viewModel.exoPlayer ?: return
        val controller = viewModel.controller
        val marks = PlayerHandoff.marksPaused(controller.userPausedManually, controller.hasRenderedFirstFrame,
            player.playWhenReady, startHeld = controller.heldPercentResumeFrameRelease != null)
        if (!marks) return
        controller.userPausedManually = true
        Log.i(TAG, "handoff: paused without the pause button; stays paused")
    }

    // --- effects ---

    private fun execute(effects: List<PlayerHandoff.Effect>) {
        for (effect in effects) {
            when (effect) {
                is PlayerHandoff.Effect.Transition -> {
                    Log.i(TAG, "handoff: ${effect.from} -> ${effect.to} (${effect.reason})")
                    appContext?.let { XrTheaterCrash.mark(it, inTheater = effect.to != PlayerHandoff.State.WINDOW) }
                    if (effect.to == PlayerHandoff.State.LEAVING && machine.filmLeft) filmLeftAtMs = SystemClock.uptimeMillis()
                    updateMonitor()
                }
                PlayerHandoff.Effect.StartImmersive -> startImmersive()
                PlayerHandoff.Effect.CloseImmersive -> closeImmersive()
                PlayerHandoff.Effect.ShowWindow -> showWindow()
                is PlayerHandoff.Effect.AttachVideo -> (effect.player as? PlayerViewModel)?.let { vm ->
                    video?.attach(vm) ?: Log.i(TAG, "handoff: no immersive video output yet (P2.6b)")
                }
                is PlayerHandoff.Effect.DetachVideo -> (effect.player as? PlayerViewModel)?.let { vm -> video?.detach(vm) }
                is PlayerHandoff.Effect.Run -> {
                    if (machine.state != PlayerHandoff.State.WINDOW) Log.i(TAG, "handoff: lifecycle ${effect.event} runs (${machine.state})")
                    effect.body()
                }
                is PlayerHandoff.Effect.Fallback -> (effect.player as? PlayerViewModel)?.let { vm ->
                    Log.i(TAG, "handoff: lifecycle ${effect.event} fallback (no kept body, ${machine.state})")
                    if (effect.event == Lifecycle.Event.ON_PAUSE) vm.pauseForLifecycle() else vm.resumeForLifecycle()
                }
                is PlayerHandoff.Effect.SessionPlayerChanged -> {
                    Log.i(TAG, "handoff: the theater follows a new player (${machine.state})")
                    monitor?.cancel()
                    monitor = null
                    updateMonitor()
                }
                is PlayerHandoff.Effect.Chosen -> appContext?.let { XrStartMode.remember(it, effect.mode) }
                is PlayerHandoff.Effect.Arm -> arm(effect.timer, effect.delayMs)
                is PlayerHandoff.Effect.Cancel -> timers.remove(effect.timer)?.let(main::removeCallbacks)
                is PlayerHandoff.Effect.Snapshot -> snapshot(effect.label, effect.player as? PlayerViewModel)
            }
        }
        theaterComing.value = machine.theaterComing
    }

    private fun startImmersive() {
        val context = appContext ?: return execute(machine.onStartFailed())
        val intent = Intent(XrPlayerControlsLink.ACTION_ENTER_THEATER)
            .setComponent(ComponentName(context.packageName, XrPlayerControlsLink.IMMERSIVE_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            Log.w(TAG, "handoff: cannot start the immersive activity", it)
            execute(machine.onStartFailed())
        }
    }

    private fun closeImmersive() {
        XrPlayerControlsLink.exitHandler?.let {
            it()
            return
        }
        // The theater is not up yet (or never will be): ask the activity to end its session (singleTask).
        val context = appContext ?: return
        val intent = Intent(XrPlayerControlsLink.ACTION_EXIT_IMMERSIVE)
            .setComponent(ComponentName(context.packageName, XrPlayerControlsLink.IMMERSIVE_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "handoff: cannot close the immersive activity", it) }
    }

    /**
     * Brings the 2D window back to front. HF14: the launcher icon opens an icon alias activity (`launcher.AppIcon*`,
     * a `MainActivity` subclass), so starting `MainActivity` put a second window with a fresh Home on top of the player.
     * The player's own activity is started again (singleTop: it gets a new intent, no new instance) when it is its
     * task's root; Android ignores singleTop for any other activity of the task, so then the task is moved to front.
     */
    private fun showWindow() {
        val context = appContext ?: return
        val host = (machine.sessionPlayer as? PlayerViewModel)?.controller?.exoPlayerView?.context?.findActivity()
            ?: window?.get()
        if (host != null && !host.isFinishing && !host.isDestroyed) {
            if (bringToFront(context, host)) {
                watchReturn(context, host)
                return
            }
        }
        runCatching {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w(TAG, "handoff: cannot bring the window back", it) }
    }

    private fun bringToFront(context: Context, host: Activity): Boolean {
        val shown = runCatching {
            if (host.isTaskRoot) {
                context.startActivity(Intent(context, host.javaClass)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } else {
                val tasks = context.getSystemService(ActivityManager::class.java).appTasks
                @Suppress("DEPRECATION")
                tasks.first { it.taskInfo.id == host.taskId }.moveToFront()
            }
        }.onFailure { Log.w(TAG, "handoff: cannot bring ${host.javaClass.simpleName} back", it) }.isSuccess
        Log.i(TAG, "handoff: window ${host.javaClass.simpleName} root=${host.isTaskRoot} shown=$shown")
        return shown
    }

    /** Shows the window again if the headset's shell keeps it hidden ([XrWindowReturn]); a new handoff ends the watch. */
    private fun watchReturn(context: Context, host: Activity) {
        returnWatch?.cancel()
        val lifecycle = (host as? LifecycleOwner)?.lifecycle ?: return
        returnWatch = scope.launch {
            val watch = XrWindowReturn()
            while (true) {
                delay(XrWindowReturn.CHECK_MS)
                val inVr = machine.state == PlayerHandoff.State.ENTERING || machine.state == PlayerHandoff.State.IMMERSIVE
                // Headset taken off: nobody waits for the window, and it is hidden for that reason.
                val asleep = context.getSystemService(PowerManager::class.java)?.isInteractive == false
                if (inVr || asleep || host.isFinishing || host.isDestroyed) return@launch
                when (watch.onCheck(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))) {
                    XrWindowReturn.Step.WAIT -> Unit
                    XrWindowReturn.Step.DONE -> return@launch
                    XrWindowReturn.Step.SHOW_AGAIN -> {
                        Log.w(TAG, "handoff: the window is still hidden (${lifecycle.currentState}); showing it again")
                        bringToFront(context, host)
                    }
                }
            }
        }
    }

    private fun Context.findActivity(): Activity? {
        var c: Context? = this
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }

    private fun arm(timer: PlayerHandoff.Timer, delayMs: Long) {
        timers.remove(timer)?.let(main::removeCallbacks)
        val r = Runnable {
            timers.remove(timer)
            execute(machine.onTimeout(timer))
        }
        timers[timer] = r
        main.postDelayed(r, delayMs)
    }

    /** Device-check evidence: position and play state at each handoff edge (ARCHITECTURE-handoff.md §2.1 "Fallback"). */
    private fun snapshot(label: String, vm: PlayerViewModel?) {
        val exo = vm?.exoPlayer
        val s = vm?.uiState?.value
        Log.i(
            TAG,
            "handoff snapshot $label: state=${machine.state} player=${exo?.let { System.identityHashCode(it) }} " +
                "positionMs=${exo?.currentPosition ?: vm?.playbackTimeline?.value?.currentPosition} " +
                "playWhenReady=${exo?.playWhenReady} playbackState=${exo?.playbackState} isPlaying=${s?.isPlaying}",
        )
    }

    /**
     * D69: while ENTERING / IMMERSIVE, watch upstream's player session (open → closed = the player was exited) and the
     * session player's state ([PlayerHandoff.needsWindow] turning true). Only changes count, not the first value.
     */
    private fun updateMonitor() {
        val active = machine.state == PlayerHandoff.State.ENTERING || machine.state == PlayerHandoff.State.IMMERSIVE
        val vm = machine.sessionPlayer as? PlayerViewModel
        if (!active || vm == null) {
            monitor?.cancel()
            monitor = null
            return
        }
        if (monitor?.isActive == true) return
        monitor = scope.launch {
            launch {
                var wasOpen: Boolean? = null
                PlayerSessionTracker.isSessionOpen.collect { open ->
                    if (wasOpen == true && !open) execute(machine.onPlayerExited())
                    wasOpen = open
                }
            }
            launch {
                var before: Boolean? = null
                snapshotFlow { XrPlayerControlsLink.playerExited }.collect { now ->
                    if (now && before == false) onPlayerExited()
                    before = now
                }
            }
            launch {
                var needed: Boolean? = null
                combine(vm.uiState, vm.postPlayRecommendationUiState) { s, r -> PlayerHandoff.needsWindow(s, r) }
                    .distinctUntilChanged()
                    .collectLatest { now ->
                        val was = needed
                        if (now && was == false) {
                            delay(PlayerHandoff.NEEDS_WINDOW_SETTLE_MS)
                            needed = true
                            execute(machine.onPlayerNeedsWindow())
                        } else {
                            needed = now
                        }
                    }
            }
        }
    }
}

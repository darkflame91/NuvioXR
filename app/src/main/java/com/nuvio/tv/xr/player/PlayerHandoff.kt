package com.nuvio.tv.xr.player

import androidx.lifecycle.Lifecycle
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PostPlayRecommendationUiState

/**
 * Pure state machine of the VR ↔ window player handoff (task P2.6a; ARCHITECTURE-handoff.md §2.1, D7, D68, D69). No Android
 * calls: every input returns the [Effect]s that [PlayerSessionBroker] executes in order, so the logic is JVM-tested.
 *
 * - [State]: WINDOW (no handoff) → ENTERING (immersive activity starting) → IMMERSIVE (theater up) → LEAVING (window
 *   coming back) → WINDOW. LEAVING also ends when the theater is destroyed and the player is gone; a VR request made
 *   meanwhile is queued (BL39).
 * - Lifecycle gate (hook H4): while a handoff is active the 2D player's lifecycle observer bodies are kept and run only
 *   when the merged foreground lifecycle max(window, immersive) crosses their level, so a VR ↔ window round trip runs
 *   no pause/stop at all and the app leaving the foreground from the theater pauses as upstream does.
 * - Player keys are opaque (the attached `PlayerViewModel` in the app, any object in tests).
 *
 * Main thread only (not synchronised).
 */
class PlayerHandoff(
    private val enterTimeoutMs: Long = ENTER_TIMEOUT_MS,
    private val leaveTimeoutMs: Long = LEAVE_TIMEOUT_MS,
    private val settleMs: Long = SETTLE_MS,
) {
    enum class State { WINDOW, ENTERING, IMMERSIVE, LEAVING }

    enum class Reason {
        /** VR/window toggle in the 2D window. */
        REQUESTED,
        /** A theater started without a request (adb `ACTION_ENTER_THEATER`); adopted as a handoff. */
        EXTERNAL,
        /** Panel toggle / B-Y without a player while immersive, or a cancel while entering. */
        WINDOW_REQUESTED,
        /** The immersive activity could not start, died before it was ready, or never came up. */
        ENTER_FAILED,
        /** The player was exited (back chain or error exit; upstream's session tracker closed). */
        PLAYER_EXITED,
        /** Upstream needs the 2D composition (playback end, exit reason, still-watching prompt; D69). */
        PLAYER_NEEDS_WINDOW,
        /** The player's ViewModel was detached (2D side destroyed) during the handoff. */
        PLAYER_LOST,
        /** The immersive activity was destroyed without a request (Meta menu quit, session lost, crash). */
        IMMERSIVE_CLOSED,
        /** The window resumed (normal end of LEAVING). */
        WINDOW_RESUMED,
        /** The window did not come back within the leave timeout. */
        LEAVE_TIMEOUT,
        /** BL39: the theater is destroyed and the session player was exited or is gone: nothing left to wait for. */
        PLAYER_GONE,
    }

    enum class Timer { ENTER, LEAVE, CLOSE, SETTLE, QUEUED }

    sealed interface Effect {
        data class Transition(val from: State, val to: State, val reason: Reason) : Effect
        /** Start `XrPlayerActivity` with `ACTION_ENTER_THEATER`. */
        data object StartImmersive : Effect
        /** Close the theater (its exit handler, else `ACTION_EXIT_IMMERSIVE`). */
        data object CloseImmersive : Effect
        /** Bring the 2D window that runs the app back to front. */
        data object ShowWindow : Effect
        /** P2.6b: move [player]'s video output onto the theater screen (the key is carried: the machine has moved on by execution). */
        data class AttachVideo(val player: Any?) : Effect
        /** P2.6b: take [player]'s video output off the theater and rebind the 2D view. */
        data class DetachVideo(val player: Any?) : Effect
        /** Run a 2D player lifecycle observer body now (upstream's own code). */
        data class Run(val event: Lifecycle.Event, val body: () -> Unit) : Effect
        /**
         * BL9 (D68 update): ON_PAUSE / ON_RESUME crossed while no observer body of that event was kept (the hidden window
         * never paused, e.g. Quest home from the theater). The broker calls the player's own `pauseForLifecycle()` /
         * `resumeForLifecycle()`: upstream's bodies for these two events have no condition (ON_STOP has one, so it gets
         * no fallback).
         */
        data class Fallback(val event: Lifecycle.Event, val player: Any?) : Effect
        /** HF14: [player] opened while the handoff ran and is the session player now: watch it instead of the old one. */
        data class SessionPlayerChanged(val player: Any) : Effect
        /** P2.13 (D124): the viewer switched on purpose, and the switch worked: films open in this player from now on. */
        data class Chosen(val mode: XrStartMode.Mode) : Effect
        data class Arm(val timer: Timer, val delayMs: Long) : Effect
        data class Cancel(val timer: Timer) : Effect
        /** Log the session player's position and play state (device-check evidence; ARCHITECTURE-handoff.md §2.1). */
        data class Snapshot(val label: String, val player: Any?) : Effect
    }

    var state: State = State.WINDOW
        private set

    /** The attached player (hook H20), or null. */
    var player: Any? = null
        private set

    /**
     * The player of the current handoff (its lifecycle bodies are kept): the one it was started with, or a newer one
     * that attached meanwhile ([onPlayerAttached]); null in WINDOW.
     */
    var sessionPlayer: Any? = null
        private set

    /** Last reason that changed [state]. */
    var lastReason: Reason? = null
        private set

    /** The attached player's back-stack entry, from its observer events. */
    private var window: Lifecycle.State = Lifecycle.State.INITIALIZED

    /** The immersive (theater) activity of this handoff; DESTROYED when none. */
    private var immersive: Lifecycle.State = Lifecycle.State.DESTROYED
    private var immersiveCreated = false

    /** A theater activity was created during this handoff (P2.6b: the desktop is hidden, so leaving brings the window back). */
    private var immersiveSeen = false

    /** Identity of that activity: events of an older instance (still finishing) are ignored. */
    private var immersiveInstance: Any? = null

    /** The immersive activity reported ON_RESUME, ON_STOP or ON_DESTROY since the handoff started. */
    private var immersiveSettled = false

    /** Merged lifecycle last delivered to the player during the handoff. */
    private var delivered: Lifecycle.State = Lifecycle.State.INITIALIZED

    private var videoAttached = false

    /** LEAVING began with the merged lifecycle at STARTED or above: the window then counts as RESUMED (no pause/stop). */
    private var leavingForcesResumed = false

    /**
     * LEAVING, the window resumed once ([Timer.SETTLE] runs). HF14: closing the theater makes Quest stop and restart the
     * window it just resumed (~1 s); ending the handoff at the first ON_RESUME let that ON_PAUSE pause playback.
     */
    private var settling = false

    /** A theater that may still come (or is closing) was told to close after the handoff left: do not adopt it. */
    private var closePending = false

    /**
     * BL39: a VR request for [queuedPlayer] that arrived while the theater could not start (LEAVING, or the old theater
     * activity not yet destroyed, D57). It runs as soon as leaving is finished; [Timer.QUEUED] drops it.
     */
    private var queued = false
    private var queuedPlayer: Any? = null
    private var queuedByViewer = false

    /** P2.13: the viewer asked for the theater that is coming up (not the start rule, not adb). */
    private var enteringByViewer = false

    /** BL39: LEAVING and the session player was exited or detached: there is no lifecycle body left to hold. */
    private var sessionGone = false

    /** Latest observer body per event (ON_START, ON_RESUME, ON_PAUSE, ON_STOP) of [player]. */
    private val bodies = HashMap<Lifecycle.Event, () -> Unit>()

    val handoffActive: Boolean get() = state != State.WINDOW

    /** P2.13: a theater is on its way for a player: nothing of the film should start in the window meanwhile. */
    val theaterComing: Boolean get() = state == State.ENTERING || queued

    /** P2.13: during a handoff: the player is in front, in the theater or in the window that is coming back. */
    val playerInFront: Boolean get() = handoffActive && delivered == Lifecycle.State.RESUMED

    /** P2.14: the film was left from the theater, which is still closing ([XrBackAfterExit]). */
    val filmLeft: Boolean get() = state == State.LEAVING &&
        (lastReason == Reason.PLAYER_EXITED || lastReason == Reason.PLAYER_NEEDS_WINDOW || lastReason == Reason.PLAYER_LOST)

    /** P6.7b: a theater that was asked for is still to come (to be closed: the request was taken back meanwhile). */
    val theaterExpected: Boolean get() = closePending

    // --- requests ---

    /**
     * VR/window toggle in the window. While leaving (or the old theater is still closing) the request is kept and runs
     * once that is finished (BL39). No effects = refused: already entering / immersive, or already queued.
     * [byViewer]: a switch on purpose, reported as [Effect.Chosen] once the theater shows.
     */
    fun requestImmersive(byViewer: Boolean = false): List<Effect> {
        if (state == State.ENTERING || state == State.IMMERSIVE) return emptyList()
        val out = ArrayList<Effect>()
        // A theater activity that has not reported ON_DESTROY would drop the ENTER intent (D57).
        if (immersiveInstance == null) {
            if (settling && window == Lifecycle.State.RESUMED) toWindow(Reason.WINDOW_RESUMED, out)
            if (state == State.WINDOW) {
                enter(byViewer, out)
                return out
            }
        }
        if (player == null || (queued && queuedPlayer === player)) return out
        queued = true
        queuedByViewer = byViewer
        queuedPlayer = player
        out += Effect.Arm(Timer.QUEUED, leaveTimeoutMs)
        return out
    }

    /**
     * Panel toggle (or B/Y without a player); also takes back a queued VR request. No effects = nothing to leave.
     * [byViewer]: a switch on purpose, out of a theater that showed ([Effect.Chosen]).
     */
    fun requestWindow(byViewer: Boolean = false): List<Effect> = when (state) {
        State.ENTERING, State.IMMERSIVE -> {
            val chosen = byViewer && state == State.IMMERSIVE && sessionPlayer != null
            leave(Reason.WINDOW_REQUESTED) + (if (chosen) listOf(Effect.Chosen(XrStartMode.Mode.WINDOW)) else emptyList())
        }
        else -> ArrayList<Effect>().also { dropQueued(it) }
    }

    /** `startActivity` for the immersive activity threw. */
    fun onStartFailed(): List<Effect> {
        if (state != State.ENTERING || immersiveCreated) return emptyList()
        immersiveSettled = true  // nothing is coming, so nothing to close
        return leave(Reason.ENTER_FAILED)
    }

    // --- the 2D player (hooks H20, H4) ---

    fun onPlayerAttached(key: Any): List<Effect> {
        if (player === key) return emptyList()
        player = key
        window = Lifecycle.State.INITIALIZED
        bodies.clear()
        if (key === sessionPlayer) sessionGone = false  // RV12: the same player is back
        if (state != State.ENTERING && state != State.IMMERSIVE) return emptyList()
        // HF14: another player opened behind the theater (next episode as a new screen). Quest has stopped the window, so
        // the old screen is not disposed yet and its player would go on: pause it and give the theater to the new one.
        val old = sessionPlayer
        val out = ArrayList<Effect>()
        if (videoAttached && old != null) out += Effect.DetachVideo(old)
        if (old != null) out += Effect.Fallback(Lifecycle.Event.ON_PAUSE, old)
        sessionPlayer = key
        out += Effect.SessionPlayerChanged(key)
        if (state == State.IMMERSIVE) {
            videoAttached = true
            out += Effect.AttachVideo(key)
        }
        out += Effect.Snapshot("new player", key)
        return out
    }

    fun onPlayerDetached(key: Any): List<Effect> {
        if (player !== key) return emptyList()
        player = null
        window = Lifecycle.State.INITIALIZED
        bodies.clear()
        if (sessionPlayer !== key) return emptyList()
        return when (state) {
            State.ENTERING, State.IMMERSIVE -> leave(Reason.PLAYER_LOST)
            State.LEAVING -> playerGone()
            State.WINDOW -> emptyList()
        }
    }

    /**
     * Hook H4: one lifecycle event of a 2D player's back-stack entry with its observer [body]. Returns a [Effect.Run] for
     * [body] when it has to run now; during a handoff the session player's START/RESUME/PAUSE/STOP bodies are kept and
     * run on crossings of the merged lifecycle instead.
     */
    fun onWindowEvent(key: Any, event: Lifecycle.Event, body: () -> Unit): List<Effect> {
        if (event == Lifecycle.Event.ON_ANY || key !== player) return listOf(Effect.Run(event, body))
        window = event.targetState
        if (event in GATED) bodies[event] = body
        if (state == State.LEAVING && event == Lifecycle.Event.ON_RESUME) {
            val out = ArrayList<Effect>()
            if (key === sessionPlayer && leavingForcesResumed) {
                if (!settling) {
                    settling = true
                    out += Effect.Arm(Timer.SETTLE, settleMs)
                }
                proceed(out)
                return out
            }
            // A player attached during LEAVING (2D side recreated) runs its own resume; the session player's
            // lifecycle never dropped (the window counted as resumed), so nothing to run for it.
            if (key !== sessionPlayer) out += Effect.Run(event, body)
            toWindow(Reason.WINDOW_RESUMED, out)
            proceed(out)
            return out
        }
        if (state == State.WINDOW || key !== sessionPlayer || event !in GATED) return listOf(Effect.Run(event, body))
        val out = ArrayList<Effect>()
        deliver(out)
        return out
    }

    // --- the immersive activity (XrPlayerActivity, theater sessions only) ---

    /** The immersive activity [instance] was created for (or handed) a theater. */
    fun onImmersiveCreated(instance: Any): List<Effect> {
        val out = ArrayList<Effect>()
        when (state) {
            State.WINDOW -> if (closePending) {
                // The handoff left while this theater was on its way: close it instead of adopting it.
                markCreated(instance, out)
                out += Effect.CloseImmersive
            } else {
                begin(Reason.EXTERNAL, out)
                markCreated(instance, out)
                deliver(out)
            }
            State.ENTERING, State.IMMERSIVE -> markCreated(instance, out)
            State.LEAVING -> {
                markCreated(instance, out)
                out += Effect.CloseImmersive
            }
        }
        return out
    }

    /** Lifecycle event of the immersive activity [instance] (theater sessions only). */
    fun onImmersiveEvent(instance: Any, event: Lifecycle.Event): List<Effect> {
        if (event == Lifecycle.Event.ON_ANY || instance !== immersiveInstance) return emptyList()
        immersive = event.targetState
        if (event == Lifecycle.Event.ON_RESUME || event == Lifecycle.Event.ON_STOP ||
            event == Lifecycle.Event.ON_DESTROY
        ) immersiveSettled = true
        val destroyed = event == Lifecycle.Event.ON_DESTROY
        if (destroyed) {
            immersiveCreated = false
            immersiveInstance = null
        }
        val out = ArrayList<Effect>()
        when (state) {
            State.WINDOW -> if (destroyed && closePending) {
                closePending = false
                out += Effect.Cancel(Timer.CLOSE)
            }
            State.ENTERING -> if (destroyed) return leave(Reason.ENTER_FAILED) else deliver(out)
            State.IMMERSIVE -> if (destroyed) toWindow(Reason.IMMERSIVE_CLOSED, out) else deliver(out)
            State.LEAVING -> deliver(out)
        }
        if (destroyed) proceed(out)
        return out
    }

    /** The theater is showing (session visible); P2.6b attaches the video here. */
    fun onImmersiveReady(): List<Effect> {
        val out = ArrayList<Effect>()
        when (state) {
            State.ENTERING -> {
                transition(State.IMMERSIVE, lastReason ?: Reason.REQUESTED, out)
                out += Effect.Cancel(Timer.ENTER)
                videoAttached = true
                out += Effect.AttachVideo(sessionPlayer)
                out += Effect.Snapshot("immersive", sessionPlayer)
                deliver(out)
                if (enteringByViewer) out += Effect.Chosen(XrStartMode.Mode.THEATER)
                enteringByViewer = false
            }
            // A theater that came up after a cancel: it has an exit handler now.
            State.LEAVING -> out += Effect.CloseImmersive
            State.WINDOW -> if (closePending) out += Effect.CloseImmersive
            else -> Unit
        }
        return out
    }

    // --- player signals while a handoff is active (D69) ---

    /** Upstream's player session closed (back chain or error exit). */
    fun onPlayerExited(): List<Effect> = when (state) {
        State.ENTERING, State.IMMERSIVE -> leave(Reason.PLAYER_EXITED)
        State.LEAVING -> playerGone()
        State.WINDOW -> emptyList()
    }

    /** [needsWindow] turned true for the session player. */
    fun onPlayerNeedsWindow(): List<Effect> = when (state) {
        State.ENTERING, State.IMMERSIVE -> leave(Reason.PLAYER_NEEDS_WINDOW)
        else -> emptyList()
    }

    fun onTimeout(timer: Timer): List<Effect> {
        val out = ArrayList<Effect>()
        when {
            timer == Timer.ENTER && state == State.ENTERING && !immersiveCreated -> return leave(Reason.ENTER_FAILED)
            timer == Timer.LEAVE && state == State.LEAVING -> toWindow(Reason.LEAVE_TIMEOUT, out)
            // Still bouncing: the next ON_RESUME settles again, or the leave timeout ends it.
            timer == Timer.SETTLE && state == State.LEAVING -> {
                settling = false
                if (window == Lifecycle.State.RESUMED) toWindow(Reason.WINDOW_RESUMED, out)
            }
            timer == Timer.CLOSE -> closePending = false
            timer == Timer.QUEUED -> {
                queued = false
                queuedPlayer = null
            }
        }
        proceed(out)
        return out
    }

    // --- internals ---

    private fun enter(byViewer: Boolean, out: MutableList<Effect>) {
        begin(Reason.REQUESTED, out)
        enteringByViewer = byViewer
        out += Effect.Arm(Timer.ENTER, enterTimeoutMs)
        deliver(out)
        // Last: a start failure feeds onStartFailed() back in while these effects run.
        out += Effect.StartImmersive
    }

    private fun playerGone(): List<Effect> {
        sessionGone = true
        return ArrayList<Effect>().also { proceed(it) }
    }

    /**
     * BL39: ends LEAVING when nothing is left to wait for (the theater is destroyed, and either the session player is gone
     * or a queued request waits and the window has resumed), then runs the queued request. Call it last: it may start
     * the theater.
     */
    private fun proceed(out: MutableList<Effect>) {
        if (immersiveInstance != null || closePending) return
        if (state == State.LEAVING) {
            if (sessionGone) toWindow(Reason.PLAYER_GONE, out)
            else if (queued && settling && window == Lifecycle.State.RESUMED) toWindow(Reason.WINDOW_RESUMED, out)
        }
        if (queued && state == State.WINDOW) {
            val stillThere = queuedPlayer === player
            val byViewer = queuedByViewer
            dropQueued(out)
            if (stillThere) enter(byViewer, out)
        }
    }

    private fun dropQueued(out: MutableList<Effect>) {
        if (!queued) return
        queued = false
        queuedPlayer = null
        out += Effect.Cancel(Timer.QUEUED)
    }

    private fun begin(reason: Reason, out: MutableList<Effect>) {
        dropQueued(out)
        enteringByViewer = false
        sessionGone = false
        sessionPlayer = player
        delivered = window
        immersive = Lifecycle.State.DESTROYED
        immersiveCreated = false
        immersiveSeen = false
        immersiveInstance = null
        immersiveSettled = false
        videoAttached = false
        leavingForcesResumed = false
        if (closePending) {
            closePending = false
            out += Effect.Cancel(Timer.CLOSE)
        }
        transition(State.ENTERING, reason, out)
        out += Effect.Snapshot("enter", sessionPlayer)
    }

    private fun markCreated(instance: Any, out: MutableList<Effect>) {
        if (instance !== immersiveInstance) {
            immersiveInstance = instance
            immersive = Lifecycle.State.CREATED
        }
        immersiveCreated = true
        immersiveSeen = true
        if (state == State.ENTERING) out += Effect.Cancel(Timer.ENTER)
    }

    /** ENTERING / IMMERSIVE → LEAVING; straight on to WINDOW if the window is already resumed. */
    private fun leave(reason: Reason): List<Effect> {
        val out = ArrayList<Effect>()
        val wasEntering = state == State.ENTERING
        leavingForcesResumed = level(delivered) >= LEVEL_STARTED
        // P2.6b (device run): on Quest the window can stay RESUMED behind the theater. Bringing it to front then delivers
        // a new intent to a resumed activity, i.e. ON_PAUSE, onNewIntent, ON_RESUME; that pair must fall inside LEAVING
        // (window counted as resumed) or its pause body pauses playback. So after a theater was shown, always bring the
        // window back and wait for its ON_RESUME (or the leave timeout); only a cancel while entering, before any theater
        // activity was created and with the window still resumed, returns at once without bringing it to front.
        val windowInFront = window == Lifecycle.State.RESUMED && sessionPlayer != null && sessionPlayer === player
        val returnAtOnce = windowInFront && wasEntering && !immersiveSeen
        sessionGone = reason == Reason.PLAYER_EXITED || reason == Reason.PLAYER_LOST
        transition(State.LEAVING, reason, out)
        if (wasEntering) out += Effect.Cancel(Timer.ENTER)
        if (videoAttached) {
            videoAttached = false
            out += Effect.DetachVideo(sessionPlayer)
        }
        if (!returnAtOnce) out += Effect.ShowWindow
        // Close the theater if its activity runs or may still come (requested, not created yet).
        val immersivePending = wasEntering && !immersiveCreated && !immersiveSettled
        if (immersiveCreated || immersivePending) out += Effect.CloseImmersive
        if (immersivePending) {
            closePending = true
            out += Effect.Arm(Timer.CLOSE, enterTimeoutMs)
        }
        if (returnAtOnce) {
            toWindow(Reason.WINDOW_RESUMED, out)
        } else {
            out += Effect.Arm(Timer.LEAVE, leaveTimeoutMs)
            deliver(out)
        }
        return out
    }

    private fun toWindow(reason: Reason, out: MutableList<Effect>) {
        val from = state
        transition(State.WINDOW, reason, out)
        out += Effect.Cancel(if (from == State.ENTERING) Timer.ENTER else Timer.LEAVE)
        if (settling) {
            settling = false
            out += Effect.Cancel(Timer.SETTLE)
        }
        if (videoAttached) {
            videoAttached = false
            out += Effect.DetachVideo(sessionPlayer)
        }
        // An exited player is released: nothing of it is left to pause or resume.
        if (!sessionGone) cross(delivered, window, out)
        delivered = window
        out += Effect.Snapshot("window", sessionPlayer)
        sessionPlayer = null
        sessionGone = false
        leavingForcesResumed = false
    }

    private fun transition(to: State, reason: Reason, out: MutableList<Effect>) {
        val from = state
        state = to
        lastReason = reason
        out += Effect.Transition(from, to, reason)
    }

    /** Recomputes the merged lifecycle and runs the kept bodies for every level it crossed. */
    private fun deliver(out: MutableList<Effect>) {
        if (state == State.WINDOW) return
        val merged = merged()
        cross(delivered, merged, out)
        delivered = merged
    }

    private fun merged(): Lifecycle.State {
        // IMMERSIVE (P2.6d): the theater alone decides. On Quest the hidden window stays RESUMED without any events,
        // so max(window, immersive) would never fall when the headset goes home (D68 update 2026-12-19).
        if (state == State.IMMERSIVE) return if (immersiveSettled) immersive else Lifecycle.State.RESUMED
        val w = if (state == State.LEAVING && leavingForcesResumed) Lifecycle.State.RESUMED else window
        val immersivePending = state == State.ENTERING && !immersiveSettled
        val i = if (immersivePending) Lifecycle.State.RESUMED else immersive
        return if (w >= i) w else i
    }

    private fun cross(from: Lifecycle.State, to: Lifecycle.State, out: MutableList<Effect>) {
        val a = level(from)
        val b = level(to)
        if (b < a) {
            if (a >= LEVEL_RESUMED && b < LEVEL_RESUMED) run(Lifecycle.Event.ON_PAUSE, out)
            if (a >= LEVEL_STARTED && b < LEVEL_STARTED) run(Lifecycle.Event.ON_STOP, out)
        } else if (b > a) {
            if (a < LEVEL_STARTED && b >= LEVEL_STARTED) run(Lifecycle.Event.ON_START, out)
            if (a < LEVEL_RESUMED && b >= LEVEL_RESUMED) run(Lifecycle.Event.ON_RESUME, out)
        }
    }

    private fun run(event: Lifecycle.Event, out: MutableList<Effect>) {
        // Only the session player's own bodies; a different or missing player has nothing to run.
        if (sessionPlayer == null || sessionPlayer !== player) return
        val body = bodies[event]
        if (body != null) out += Effect.Run(event, body)
        else if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_RESUME) out += Effect.Fallback(event, sessionPlayer)
    }

    /** CREATED or lower counts as CREATED: the gate only cares about the STARTED and RESUMED crossings. */
    private fun level(s: Lifecycle.State): Int = when (s) {
        Lifecycle.State.RESUMED -> LEVEL_RESUMED
        Lifecycle.State.STARTED -> LEVEL_STARTED
        else -> 0
    }

    companion object {
        const val ENTER_TIMEOUT_MS = 10_000L
        const val LEAVE_TIMEOUT_MS = 5_000L
        const val SETTLE_MS = 2_000L
        private const val LEVEL_STARTED = 1
        private const val LEVEL_RESUMED = 2
        private val GATED = setOf(
            Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME, Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP,
        )

        /**
         * D69, D72: upstream is about to leave the player by itself, which only `PlayerScreen`'s composition can do, and
         * that is paused while `MainActivity` is stopped. States that stay in the player (prompts, next episode, errors)
         * stay in VR (P2.11, [XrPlayerPrompts]). Check at every upstream merge (UPSTREAM_HOOKS "Upstream inputs reused
         * in place").
         */
        fun needsWindow(s: PlayerUiState, r: PostPlayRecommendationUiState = PostPlayRecommendationUiState()): Boolean =
            XrPlayerPrompts.leavesPlayer(s, r)

        /**
         * Whether to mark the film as paused by its viewer, so that it stays paused when its picture moves to another surface:
         * it is paused and not yet [alreadyMarked]. Upstream holds `playWhenReady` back itself before the first frame, and
         * while [startHeld] (a resume by percent only, which waits for the stream's duration); those are no pause.
         */
        fun marksPaused(alreadyMarked: Boolean, firstFrameShown: Boolean, playWhenReady: Boolean, startHeld: Boolean): Boolean =
            !alreadyMarked && firstFrameShown && !playWhenReady && !startHeld

        /** [needsWindow] must hold this long: the end of a stream sets `playbackEnded` just before what follows it. */
        const val NEEDS_WINDOW_SETTLE_MS = 300L
    }
}

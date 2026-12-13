package com.nuvio.xr.runtime

import java.util.Locale

/**
 * Lifecycle of one OpenXR session (P2.1). Pure and JVM-tested; the source of truth for what the native render loop
 * does after each session state change ([onState] returns [Action] bits, executed by `xr_session_runner.cpp`, whose
 * `DefaultLifecycleActions` is the same table and is only used if this callback cannot answer). Also derives a
 * [Phase] for app code and keeps counters and a bounded transition history for diagnostics (soak probe, reports).
 *
 * What the states mean on Meta Quest (device findings: RESEARCH.md, P2.1 journal):
 * - IDLE → READY → begin → SYNCHRONIZED → VISIBLE → FOCUSED: start (and every resume).
 * - FOCUSED ↔ VISIBLE: input focus lost/regained (system menu, a system dialog, Guardian), frames still shown.
 * - VISIBLE → SYNCHRONIZED → STOPPING → end → IDLE: the runtime stops the session (headset asleep or taken off, app
 *   sent to the background, tracking lost). Everything is kept; READY follows on wake and the session begins again.
 * - exit requested (back, EXIT_IMMERSIVE, close) → xrRequestExitSession → … STOPPING → end → IDLE → EXITING → teardown.
 * - LOSS_PENDING: the session is being lost; it is destroyed and recreated (bounded), else the loop ends.
 *
 * Thread-safe: the native render thread calls [onState]; any thread may read.
 */
class XrSessionLifecycle(private val historySize: Int = 64) {

    /** Native loop actions; bit values match `LifecycleAction` in xr_session_runner.h. */
    object Action {
        const val NONE = 0
        const val BEGIN_SESSION = 1
        const val END_SESSION = 2
        const val EXIT_LOOP = 4
        const val RECREATE_SESSION = 8

        fun describe(actions: Int): String {
            if (actions == NONE) return "none"
            return listOfNotNull(
                "begin".takeIf { actions and BEGIN_SESSION != 0 },
                "end".takeIf { actions and END_SESSION != 0 },
                "exit".takeIf { actions and EXIT_LOOP != 0 },
                "recreate".takeIf { actions and RECREATE_SESSION != 0 },
            ).joinToString("+")
        }
    }

    enum class Phase {
        /** Created, waiting for the first READY (UNKNOWN / first IDLE / first READY). */
        STARTING,
        /** READY after the runtime stopped the session: about to run again. */
        RESUMING,
        /** Running, frames paced but not shown (SYNCHRONIZED). */
        HIDDEN,
        /** Frames shown without input focus (system menu, a system dialog, Guardian). */
        VISIBLE,
        /** Frames shown with input focus. */
        FOCUSED,
        /** The runtime is stopping the session (STOPPING without an exit request). */
        STOPPING,
        /** Stopped by the runtime with every resource kept (IDLE after a stop): asleep / in the background. */
        PAUSED,
        /** Ending for good: exit requested, EXITING, or a loss that cannot be recovered. */
        EXITING,
        /** LOSS_PENDING: the session is being recreated. */
        RECOVERING,
        /** The native loop ended. */
        ENDED;

        /** Frames reach the display. */
        val showsFrames: Boolean get() = this == VISIBLE || this == FOCUSED
    }

    data class Transition(
        /** System.nanoTime() of the change. */
        val atNs: Long,
        val from: XrSessionState,
        val to: XrSessionState,
        val actions: Int,
        val phase: Phase,
        /** False for a transition the OpenXR state graph does not have (recorded, not acted on differently). */
        val expected: Boolean,
    )

    data class Snapshot(
        val state: XrSessionState,
        val phase: Phase,
        val running: Boolean,
        val exitRequested: Boolean,
        val begins: Int,
        val ends: Int,
        /** STOPPING without an exit request (sleep, background, tracking loss). */
        val runtimeStops: Int,
        /** Begins after the first (each one ends a runtime stop). */
        val resumes: Int,
        val focusLosses: Int,
        val focusGains: Int,
        /** Changes from VISIBLE/FOCUSED to a state that shows nothing. */
        val visibilityLosses: Int,
        val lossPending: Int,
        val recoveries: Int,
        val failedRecoveries: Int,
        val referenceSpaceChanges: Int,
        /** XR_EXT_user_presence: last value, null if never reported. */
        val userPresent: Boolean?,
        val userPresenceChanges: Int,
        val unexpectedTransitions: Int,
        val history: List<Transition>,
    ) {
        /** For probe reports; [history] as compact "+12.345s FROM->TO actions" lines relative to [originNs]. */
        fun toMap(originNs: Long = history.firstOrNull()?.atNs ?: 0L): Map<String, Any?> = linkedMapOf(
            "state" to state.name,
            "phase" to phase.name,
            "running" to running,
            "exitRequested" to exitRequested,
            "begins" to begins,
            "ends" to ends,
            "runtimeStops" to runtimeStops,
            "resumes" to resumes,
            "focusLosses" to focusLosses,
            "focusGains" to focusGains,
            "visibilityLosses" to visibilityLosses,
            "lossPending" to lossPending,
            "recoveries" to recoveries,
            "failedRecoveries" to failedRecoveries,
            "referenceSpaceChanges" to referenceSpaceChanges,
            "userPresent" to userPresent,
            "userPresenceChanges" to userPresenceChanges,
            "unexpectedTransitions" to unexpectedTransitions,
            "history" to history.map { describe(it, originNs) },
        )
    }

    private var state = XrSessionState.UNKNOWN
    private var phase = Phase.STARTING
    private var running = false
    private var exitRequested = false
    private var begins = 0
    /** Begins of the current session (reset by a recreation). */
    private var sessionBegins = 0
    private var ends = 0
    private var runtimeStops = 0
    private var focusLosses = 0
    private var focusGains = 0
    private var visibilityLosses = 0
    private var lossPending = 0
    private var recoveries = 0
    private var failedRecoveries = 0
    private var referenceSpaceChanges = 0
    private var userPresent: Boolean? = null
    private var userPresenceChanges = 0
    private var unexpected = 0
    private val history = ArrayDeque<Transition>()

    val currentPhase: Phase @Synchronized get() = phase

    /**
     * A session state change reported by the native loop. [exitRequested]: the native side's flag (OR-ed with
     * [onExitRequested]); [canRecreate]: recreations left. Returns the [Action] bits to execute.
     */
    @Synchronized
    fun onState(newState: XrSessionState, nowNs: Long, exitRequested: Boolean, canRecreate: Boolean): Int {
        if (exitRequested) this.exitRequested = true
        val from = state
        val actions = decide(newState, this.exitRequested, canRecreate)
        val expected = isExpected(from, newState)
        if (!expected) unexpected++
        if (from != XrSessionState.FOCUSED && newState == XrSessionState.FOCUSED) focusGains++
        if (from == XrSessionState.FOCUSED && newState != XrSessionState.FOCUSED) focusLosses++
        if (from.isVisible && !newState.isVisible) visibilityLosses++
        if (newState == XrSessionState.STOPPING && !this.exitRequested) runtimeStops++
        if (newState == XrSessionState.LOSS_PENDING) lossPending++
        if (actions and Action.BEGIN_SESSION != 0) {
            begins++
            sessionBegins++
            running = true
        }
        if (actions and Action.END_SESSION != 0) {
            ends++
            running = false
        }
        if (actions and Action.RECREATE_SESSION != 0) running = false
        phase = phaseFor(newState, actions)
        state = newState
        history.addLast(Transition(nowNs, from, newState, actions, phase, expected))
        while (history.size > historySize) history.removeFirst()
        return actions
    }

    /** The app asked the session to end (back, EXIT_IMMERSIVE, close). */
    @Synchronized
    fun onExitRequested() {
        exitRequested = true
        if (phase == Phase.PAUSED || phase == Phase.STARTING || phase == Phase.RESUMING) phase = Phase.EXITING
    }

    /** The native loop finished a LOSS_PENDING recreation; on success the new session starts from UNKNOWN. */
    @Synchronized
    fun onSessionRecreated(success: Boolean) {
        if (success) {
            recoveries++
            sessionBegins = 0
            state = XrSessionState.UNKNOWN
            phase = Phase.STARTING
            running = false
        } else {
            failedRecoveries++
            phase = Phase.EXITING
        }
    }

    @Synchronized
    fun onReferenceSpaceChange() {
        referenceSpaceChanges++
    }

    @Synchronized
    fun onUserPresence(present: Boolean) {
        if (userPresent != present) userPresenceChanges++
        userPresent = present
    }

    /** The native loop ended (any reason). */
    @Synchronized
    fun onEnded() {
        phase = Phase.ENDED
        running = false
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(
        state = state,
        phase = phase,
        running = running,
        exitRequested = exitRequested,
        begins = begins,
        ends = ends,
        runtimeStops = runtimeStops,
        resumes = (begins - 1).coerceAtLeast(0),
        focusLosses = focusLosses,
        focusGains = focusGains,
        visibilityLosses = visibilityLosses,
        lossPending = lossPending,
        recoveries = recoveries,
        failedRecoveries = failedRecoveries,
        referenceSpaceChanges = referenceSpaceChanges,
        userPresent = userPresent,
        userPresenceChanges = userPresenceChanges,
        unexpectedTransitions = unexpected,
        history = history.toList(),
    )

    private fun phaseFor(newState: XrSessionState, actions: Int): Phase = when {
        actions and Action.EXIT_LOOP != 0 -> Phase.EXITING
        else -> when (newState) {
            XrSessionState.UNKNOWN -> Phase.STARTING
            XrSessionState.IDLE -> when {
                exitRequested -> Phase.EXITING
                sessionBegins == 0 -> Phase.STARTING
                else -> Phase.PAUSED
            }
            XrSessionState.READY -> if (sessionBegins <= 1) Phase.STARTING else Phase.RESUMING
            XrSessionState.SYNCHRONIZED -> Phase.HIDDEN
            XrSessionState.VISIBLE -> Phase.VISIBLE
            XrSessionState.FOCUSED -> Phase.FOCUSED
            XrSessionState.STOPPING -> if (exitRequested) Phase.EXITING else Phase.STOPPING
            XrSessionState.LOSS_PENDING -> if (actions and Action.RECREATE_SESSION != 0) Phase.RECOVERING else Phase.EXITING
            XrSessionState.EXITING -> Phase.EXITING
        }
    }

    companion object {
        /**
         * The lifecycle table (identical to `DefaultLifecycleActions` in xr_session_runner.cpp): READY → begin (or
         * exit, if an exit was requested before the session ever ran); STOPPING → end; EXITING → exit; LOSS_PENDING →
         * recreate while allowed and no exit was requested, else exit; every other state → nothing (IDLE after an exit
         * request waits for EXITING, bounded by the native exit timeout).
         */
        fun decide(state: XrSessionState, exitRequested: Boolean, canRecreate: Boolean): Int = when (state) {
            XrSessionState.READY -> if (exitRequested) Action.EXIT_LOOP else Action.BEGIN_SESSION
            XrSessionState.STOPPING -> Action.END_SESSION
            XrSessionState.EXITING -> Action.EXIT_LOOP
            XrSessionState.LOSS_PENDING ->
                if (canRecreate && !exitRequested) Action.RECREATE_SESSION else Action.EXIT_LOOP
            else -> Action.NONE
        }

        /** Transitions of the OpenXR session state graph (any state may go to LOSS_PENDING). */
        fun isExpected(from: XrSessionState, to: XrSessionState): Boolean {
            if (to == XrSessionState.LOSS_PENDING) return true
            return when (from) {
                XrSessionState.UNKNOWN -> to == XrSessionState.IDLE
                XrSessionState.IDLE -> to == XrSessionState.READY || to == XrSessionState.EXITING
                XrSessionState.READY -> to == XrSessionState.SYNCHRONIZED
                XrSessionState.SYNCHRONIZED -> to == XrSessionState.VISIBLE || to == XrSessionState.STOPPING
                XrSessionState.VISIBLE -> to == XrSessionState.FOCUSED || to == XrSessionState.SYNCHRONIZED
                XrSessionState.FOCUSED -> to == XrSessionState.VISIBLE
                XrSessionState.STOPPING -> to == XrSessionState.IDLE
                XrSessionState.LOSS_PENDING, XrSessionState.EXITING -> false
            }
        }

        /** "+12.345s VISIBLE->SYNCHRONIZED [none] HIDDEN" (with " unexpected" when off the state graph). */
        fun describe(t: Transition, originNs: Long): String =
            String.format(
                Locale.ROOT, "+%.3fs %s->%s [%s] %s%s", (t.atNs - originNs) / 1e9, t.from.name, t.to.name, Action.describe(t.actions), t.phase.name,
                if (t.expected) "" else " unexpected",
            )
    }
}

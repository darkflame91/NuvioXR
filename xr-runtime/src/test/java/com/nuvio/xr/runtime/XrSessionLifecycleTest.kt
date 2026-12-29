package com.nuvio.xr.runtime

import com.nuvio.xr.runtime.XrSessionLifecycle.Action
import com.nuvio.xr.runtime.XrSessionLifecycle.Phase
import com.nuvio.xr.runtime.XrSessionState.EXITING
import com.nuvio.xr.runtime.XrSessionState.FOCUSED
import com.nuvio.xr.runtime.XrSessionState.IDLE
import com.nuvio.xr.runtime.XrSessionState.LOSS_PENDING
import com.nuvio.xr.runtime.XrSessionState.READY
import com.nuvio.xr.runtime.XrSessionState.STOPPING
import com.nuvio.xr.runtime.XrSessionState.SYNCHRONIZED
import com.nuvio.xr.runtime.XrSessionState.UNKNOWN
import com.nuvio.xr.runtime.XrSessionState.VISIBLE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrSessionLifecycleTest {

    private var now = 0L

    private fun XrSessionLifecycle.feed(
        vararg states: XrSessionState,
        exitRequested: Boolean = false,
        canRecreate: Boolean = true,
    ): List<Int> = states.map { now += 1_000_000; onState(it, now, exitRequested, canRecreate) }

    private fun started(): XrSessionLifecycle =
        XrSessionLifecycle().also { it.feed(IDLE, READY, SYNCHRONIZED, VISIBLE, FOCUSED) }

    @Test
    fun `decision table`() {
        assertEquals(Action.BEGIN_SESSION, XrSessionLifecycle.decide(READY, exitRequested = false, canRecreate = true))
        assertEquals(Action.EXIT_LOOP, XrSessionLifecycle.decide(READY, exitRequested = true, canRecreate = true))
        assertEquals(Action.END_SESSION, XrSessionLifecycle.decide(STOPPING, exitRequested = false, canRecreate = true))
        assertEquals(Action.END_SESSION, XrSessionLifecycle.decide(STOPPING, exitRequested = true, canRecreate = true))
        assertEquals(Action.EXIT_LOOP, XrSessionLifecycle.decide(EXITING, exitRequested = false, canRecreate = true))
        assertEquals(
            Action.RECREATE_SESSION, XrSessionLifecycle.decide(LOSS_PENDING, exitRequested = false, canRecreate = true),
        )
        assertEquals(Action.EXIT_LOOP, XrSessionLifecycle.decide(LOSS_PENDING, exitRequested = false, canRecreate = false))
        assertEquals(Action.EXIT_LOOP, XrSessionLifecycle.decide(LOSS_PENDING, exitRequested = true, canRecreate = true))
        for (state in listOf(UNKNOWN, IDLE, SYNCHRONIZED, VISIBLE, FOCUSED)) {
            assertEquals(Action.NONE, XrSessionLifecycle.decide(state, exitRequested = false, canRecreate = true), "$state")
            assertEquals(Action.NONE, XrSessionLifecycle.decide(state, exitRequested = true, canRecreate = true), "$state")
        }
    }

    @Test
    fun `decision table matches the native default table`() {
        val bits = Regex("""\b(kAction\w+)\s*=\s*(\d+)""").findAll(nativeSource("xr_session_runner.h"))
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }
        val body = nativeFunction("xr_session_runner.cpp", "int32_t DefaultLifecycleActions")
        val cases = Regex("""(?:case XR_SESSION_STATE_(\w+)|default):\s*return\s+([^;]+);""").findAll(body)
            .associate { it.groupValues[1] to it.groupValues[2] } // "" = default
        assertEquals(emptySet(), cases.keys - XrSessionState.entries.map { it.name }.toSet() - "")
        for (state in XrSessionState.entries) for (exit in listOf(false, true)) for (recreate in listOf(false, true)) {
            val flags = mapOf("exitRequested" to exit, "canRecreate" to recreate)
            var result = cases[state.name] ?: cases.getValue("")
            if ('?' in result) {
                val (yes, no) = result.substringAfter('?').split(':')
                val holds = result.substringBefore('?').split("&&").map { it.trim() }
                    .all { flags.getValue(it.removePrefix("!")) != it.startsWith("!") }
                result = if (holds) yes else no
            }
            assertEquals(bits.getValue(result.trim()), XrSessionLifecycle.decide(state, exit, recreate),
                "$state exitRequested=$exit canRecreate=$recreate")
        }
    }

    @Test
    fun `start reaches FOCUSED with one begin`() {
        val l = XrSessionLifecycle()
        val actions = l.feed(IDLE, READY, SYNCHRONIZED, VISIBLE, FOCUSED)
        assertEquals(listOf(Action.NONE, Action.BEGIN_SESSION, Action.NONE, Action.NONE, Action.NONE), actions)
        val s = l.snapshot()
        assertEquals(Phase.FOCUSED, s.phase)
        assertTrue(s.running)
        assertEquals(1, s.begins)
        assertEquals(0, s.resumes)
        assertEquals(1, s.focusGains)
        assertEquals(0, s.unexpectedTransitions)
        assertEquals(5, s.history.size)
    }

    @Test
    fun `phase while starting is STARTING until frames are shown`() {
        val l = XrSessionLifecycle()
        assertEquals(Phase.STARTING, l.currentPhase)
        l.feed(IDLE)
        assertEquals(Phase.STARTING, l.currentPhase)
        l.feed(READY)
        assertEquals(Phase.STARTING, l.currentPhase)
        l.feed(SYNCHRONIZED)
        assertEquals(Phase.HIDDEN, l.currentPhase)
        l.feed(VISIBLE)
        assertTrue(l.currentPhase.showsFrames)
    }

    @Test
    fun `headset sleep and wake pause and resume the same session`() {
        val l = started()
        // Sleep: the runtime stops the session.
        val sleep = l.feed(VISIBLE, SYNCHRONIZED, STOPPING, IDLE)
        assertEquals(listOf(Action.NONE, Action.NONE, Action.END_SESSION, Action.NONE), sleep)
        assertEquals(Phase.PAUSED, l.currentPhase)
        assertFalse(l.snapshot().running)
        // Wake.
        val wake = l.feed(READY)
        assertEquals(listOf(Action.BEGIN_SESSION), wake)
        assertEquals(Phase.RESUMING, l.currentPhase)
        l.feed(SYNCHRONIZED, VISIBLE, FOCUSED)
        val s = l.snapshot()
        assertEquals(Phase.FOCUSED, s.phase)
        assertEquals(2, s.begins)
        assertEquals(1, s.ends)
        assertEquals(1, s.resumes)
        assertEquals(1, s.runtimeStops)
        assertEquals(1, s.focusLosses)
        assertEquals(2, s.focusGains)
        assertEquals(1, s.visibilityLosses)
        assertEquals(0, s.unexpectedTransitions)
    }

    @Test
    fun `focus loss keeps rendering`() {
        val l = started()
        assertEquals(listOf(Action.NONE), l.feed(VISIBLE))
        assertEquals(Phase.VISIBLE, l.currentPhase)
        assertTrue(l.snapshot().running)
        l.feed(FOCUSED)
        val s = l.snapshot()
        assertEquals(1, s.focusLosses)
        assertEquals(2, s.focusGains)
        assertEquals(0, s.visibilityLosses)
    }

    @Test
    fun `requested exit ends the session and exits on EXITING`() {
        val l = started()
        l.onExitRequested()
        val actions = l.feed(VISIBLE, SYNCHRONIZED, STOPPING, IDLE, EXITING, exitRequested = true)
        assertEquals(listOf(Action.NONE, Action.NONE, Action.END_SESSION, Action.NONE, Action.EXIT_LOOP), actions)
        val s = l.snapshot()
        assertEquals(Phase.EXITING, s.phase)
        assertEquals(0, s.runtimeStops) // not a pause
        assertTrue(s.exitRequested)
        l.onEnded()
        assertEquals(Phase.ENDED, l.currentPhase)
    }

    @Test
    fun `exit requested while paused goes straight to EXITING`() {
        val l = started()
        l.feed(VISIBLE, SYNCHRONIZED, STOPPING, IDLE)
        assertEquals(Phase.PAUSED, l.currentPhase)
        l.onExitRequested()
        assertEquals(Phase.EXITING, l.currentPhase)
        // A READY arriving after the exit request must not begin the session again.
        assertEquals(listOf(Action.EXIT_LOOP), l.feed(READY))
    }

    @Test
    fun `native exit flag is sticky`() {
        val l = started()
        l.feed(VISIBLE, exitRequested = true)
        assertEquals(listOf(Action.EXIT_LOOP), l.feed(READY, exitRequested = false))
    }

    @Test
    fun `loss pending recreates while allowed, then the new session starts from UNKNOWN`() {
        val l = started()
        assertEquals(listOf(Action.RECREATE_SESSION), l.feed(LOSS_PENDING))
        assertEquals(Phase.RECOVERING, l.currentPhase)
        assertFalse(l.snapshot().running)
        l.onSessionRecreated(success = true)
        assertEquals(Phase.STARTING, l.currentPhase)
        assertEquals(UNKNOWN, l.snapshot().state)
        l.feed(IDLE, READY)
        assertEquals(Phase.STARTING, l.currentPhase) // first begin of the new session
        l.feed(SYNCHRONIZED, VISIBLE, FOCUSED)
        val s = l.snapshot()
        assertEquals(1, s.lossPending)
        assertEquals(1, s.recoveries)
        assertEquals(0, s.unexpectedTransitions)
        assertEquals(2, s.begins)
    }

    @Test
    fun `loss pending without recreations left exits`() {
        val l = started()
        assertEquals(listOf(Action.EXIT_LOOP), l.feed(LOSS_PENDING, canRecreate = false))
        assertEquals(Phase.EXITING, l.currentPhase)
    }

    @Test
    fun `failed recreation ends in EXITING`() {
        val l = started()
        l.feed(LOSS_PENDING)
        l.onSessionRecreated(success = false)
        assertEquals(Phase.EXITING, l.currentPhase)
        assertEquals(1, l.snapshot().failedRecoveries)
    }

    @Test
    fun `transitions off the OpenXR state graph are counted`() {
        assertTrue(XrSessionLifecycle.isExpected(UNKNOWN, IDLE))
        assertTrue(XrSessionLifecycle.isExpected(SYNCHRONIZED, STOPPING))
        assertTrue(XrSessionLifecycle.isExpected(FOCUSED, LOSS_PENDING))
        assertFalse(XrSessionLifecycle.isExpected(FOCUSED, STOPPING))
        assertFalse(XrSessionLifecycle.isExpected(IDLE, FOCUSED))
        val l = started()
        l.feed(STOPPING) // skipped VISIBLE and SYNCHRONIZED
        val s = l.snapshot()
        assertEquals(1, s.unexpectedTransitions)
        assertFalse(s.history.last().expected)
        assertTrue(XrSessionLifecycle.describe(s.history.last(), 0).endsWith(" unexpected"))
    }

    @Test
    fun `history is bounded and described relative to its origin`() {
        val l = XrSessionLifecycle(historySize = 4)
        l.feed(IDLE, READY, SYNCHRONIZED, VISIBLE, FOCUSED, VISIBLE)
        val s = l.snapshot()
        assertEquals(4, s.history.size)
        assertEquals(SYNCHRONIZED, s.history.first().to)
        val lines = s.toMap()["history"] as List<*>
        assertEquals("+0.000s READY->SYNCHRONIZED [none] HIDDEN", lines.first())
        assertEquals("+0.003s FOCUSED->VISIBLE [none] VISIBLE", lines.last())
        assertEquals("begin", XrSessionLifecycle.Action.describe(Action.BEGIN_SESSION))
        assertEquals("end+exit", XrSessionLifecycle.Action.describe(Action.END_SESSION or Action.EXIT_LOOP))
    }

    @Test
    fun `user presence and reference space changes are counted`() {
        val l = started()
        assertNull(l.snapshot().userPresent)
        l.onUserPresence(true)
        l.onUserPresence(true)
        l.onUserPresence(false)
        l.onReferenceSpaceChange()
        val s = l.snapshot()
        assertEquals(false, s.userPresent)
        assertEquals(2, s.userPresenceChanges)
        assertEquals(1, s.referenceSpaceChanges)
    }
}

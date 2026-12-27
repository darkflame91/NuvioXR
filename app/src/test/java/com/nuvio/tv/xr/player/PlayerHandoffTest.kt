package com.nuvio.tv.xr.player

import androidx.lifecycle.Lifecycle.Event
import com.nuvio.tv.ui.screens.player.PlayerExitReason
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.xr.player.PlayerHandoff.Effect
import com.nuvio.tv.xr.player.PlayerHandoff.Reason
import com.nuvio.tv.xr.player.PlayerHandoff.State
import com.nuvio.tv.xr.player.PlayerHandoff.Timer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P2.6a: the VR ↔ window handoff state machine and its lifecycle gate (hook H4; ARCHITECTURE-handoff.md §2.1b, D68, D69). */
class PlayerHandoffTest {

    private val m = PlayerHandoff()
    private val vm = Any()
    private val activity = Any()

    /** Lifecycle bodies of the 2D player that actually ran (upstream's pause / stop / start / resume handling). */
    private val ran = mutableListOf<Event>()

    private fun runBodies(effects: List<Effect>) = effects.also { e -> e.filterIsInstance<Effect.Run>().forEach { it.body() } }

    private fun window(event: Event, key: Any = vm) = runBodies(m.onWindowEvent(key, event) { ran += event })

    /** The window came back and Quest's stop/start bounce is over (HF14). */
    private fun settle() = runBodies(m.onTimeout(Timer.SETTLE))

    private fun immersive(event: Event, instance: Any = activity) = runBodies(m.onImmersiveEvent(instance, event))

    private fun List<Effect>.fallbacks() = filterIsInstance<Effect.Fallback>().map { it.event }

    private fun List<Effect>.has(effect: Effect) = contains(effect)

    private fun List<Effect>.transition() = filterIsInstance<Effect.Transition>().lastOrNull()

    private fun openWindow() {
        m.onPlayerAttached(vm)
        window(Event.ON_CREATE)
        window(Event.ON_START)
        window(Event.ON_RESUME)
        ran.clear()
    }

    /** The usual order on entering: window pauses, theater activity starts, window stops, theater shows. */
    private fun enterImmersive() {
        openWindow()
        m.requestImmersive()
        window(Event.ON_PAUSE)
        m.onImmersiveCreated(activity)
        immersive(Event.ON_START)
        immersive(Event.ON_RESUME)
        window(Event.ON_STOP)
        runBodies(m.onImmersiveReady())
        assertEquals(State.IMMERSIVE, m.state)
    }

    @Test
    fun `window mode runs every lifecycle event at once`() {
        m.onPlayerAttached(vm)
        window(Event.ON_CREATE)
        window(Event.ON_START)
        window(Event.ON_RESUME)
        window(Event.ON_PAUSE)
        window(Event.ON_STOP)
        assertEquals(listOf(Event.ON_CREATE, Event.ON_START, Event.ON_RESUME, Event.ON_PAUSE, Event.ON_STOP), ran)
        assertEquals(State.WINDOW, m.state)
    }

    @Test
    fun `P2_14 a left film counts as left until its theater has closed, a switch to the window does not`() {
        enterImmersive()
        assertFalse(m.filmLeft)
        m.onPlayerExited()
        assertTrue(m.filmLeft)
        window(Event.ON_START)
        window(Event.ON_RESUME)
        assertTrue(m.filmLeft, "the theater still closes")
        m.onPlayerDetached(vm)
        immersive(Event.ON_DESTROY)
        assertEquals(State.WINDOW, m.state)
        assertFalse(m.filmLeft)

        val other = PlayerHandoff()
        other.onPlayerAttached(vm)
        other.requestImmersive()
        other.onImmersiveCreated(activity)
        other.onImmersiveReady()
        other.requestWindow(byViewer = true)
        assertEquals(State.LEAVING, other.state)
        assertFalse(other.filmLeft)
    }

    @Test
    fun `a VR and back round trip runs no pause or stop`() {
        openWindow()
        val enter = m.requestImmersive()
        assertEquals(State.ENTERING, m.state)
        assertTrue(enter.has(Effect.Arm(Timer.ENTER, PlayerHandoff.ENTER_TIMEOUT_MS)) && enter.has(Effect.Snapshot("enter", vm)))
        assertEquals(Effect.StartImmersive, enter.last(), "start last: a start failure re-enters the machine")
        assertTrue(window(Event.ON_PAUSE).none { it is Effect.Run })
        assertTrue(m.onImmersiveCreated(activity).has(Effect.Cancel(Timer.ENTER)))
        immersive(Event.ON_START)
        immersive(Event.ON_RESUME)
        window(Event.ON_STOP)
        val ready = m.onImmersiveReady()
        assertEquals(State.IMMERSIVE, m.state)
        assertTrue(ready.has(Effect.AttachVideo(vm)) && ready.has(Effect.Snapshot("immersive", vm)))

        val leave = m.requestWindow()
        assertEquals(State.LEAVING, m.state)
        assertEquals(Reason.WINDOW_REQUESTED, leave.transition()?.reason)
        val detach = leave.indexOf(Effect.DetachVideo(vm))
        val show = leave.indexOf(Effect.ShowWindow)
        val close = leave.indexOf(Effect.CloseImmersive)
        assertTrue(detach in 0 until show && show < close, "video off the theater, window up, then theater closed: $leave")
        assertTrue(leave.has(Effect.Arm(Timer.LEAVE, PlayerHandoff.LEAVE_TIMEOUT_MS)))
        immersive(Event.ON_PAUSE)
        immersive(Event.ON_STOP)
        immersive(Event.ON_DESTROY)
        window(Event.ON_START)
        assertTrue(window(Event.ON_RESUME).has(Effect.Arm(Timer.SETTLE, PlayerHandoff.SETTLE_MS)))
        assertEquals(State.LEAVING, m.state)
        val back = settle()
        assertEquals(State.WINDOW, m.state)
        assertEquals(Reason.WINDOW_RESUMED, m.lastReason)
        assertTrue(back.has(Effect.Cancel(Timer.LEAVE)) && back.has(Effect.Snapshot("window", vm)))
        assertEquals(emptyList(), ran, "position and play state are kept: upstream never paused or released")
    }

    @Test
    fun `Quest stopping and restarting the window right after it came back does not pause playback`() {
        // HF14 device run: the window resumed, then got ON_PAUSE ~0.2 s later while the theater closed.
        enterImmersive()
        m.requestWindow()
        window(Event.ON_START)
        window(Event.ON_RESUME)
        window(Event.ON_PAUSE)
        window(Event.ON_STOP)
        settle()
        assertEquals(State.LEAVING, m.state, "still bouncing")
        window(Event.ON_START)
        assertTrue(window(Event.ON_RESUME).has(Effect.Arm(Timer.SETTLE, PlayerHandoff.SETTLE_MS)))
        settle()
        assertEquals(State.WINDOW, m.state)
        assertEquals(emptyList(), ran)
        // From here on the window pauses as upstream does.
        window(Event.ON_PAUSE)
        assertEquals(listOf(Event.ON_PAUSE), ran)
    }

    @Test
    fun `a window that goes away for good after coming back pauses on the leave timeout`() {
        enterImmersive()
        m.requestWindow()
        window(Event.ON_START)
        window(Event.ON_RESUME)
        window(Event.ON_PAUSE)
        window(Event.ON_STOP)
        settle()
        runBodies(m.onTimeout(Timer.LEAVE))
        assertEquals(State.WINDOW, m.state)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP), ran)
    }

    @Test
    fun `a VR request while the window settles starts the next handoff`() {
        enterImmersive()
        m.requestWindow()
        window(Event.ON_START)
        window(Event.ON_RESUME)
        immersive(Event.ON_DESTROY)
        assertTrue(m.requestImmersive().has(Effect.StartImmersive))
        assertEquals(State.ENTERING, m.state)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `ten round trips stay clean`() {
        openWindow()
        repeat(10) { n ->
            val a = Any()
            m.requestImmersive()
            window(Event.ON_PAUSE)
            m.onImmersiveCreated(a)
            immersive(Event.ON_START, a)
            immersive(Event.ON_RESUME, a)
            window(Event.ON_STOP)
            m.onImmersiveReady()
            assertEquals(State.IMMERSIVE, m.state, "trip $n")
            m.requestWindow()
            window(Event.ON_START)
            window(Event.ON_RESUME)
            settle()
            // The old theater finishes after the window is back.
            immersive(Event.ON_PAUSE, a)
            immersive(Event.ON_STOP, a)
            immersive(Event.ON_DESTROY, a)
            assertEquals(State.WINDOW, m.state, "trip $n")
        }
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `a window that stays resumed behind the theater is brought back without a pause`() {
        // P2.6b device run (Quest 2): no window events while immersive; bringing the window to front then pauses and
        // resumes it (new intent to a resumed activity).
        openWindow()
        m.requestImmersive()
        m.onImmersiveCreated(activity)
        immersive(Event.ON_START)
        immersive(Event.ON_RESUME)
        runBodies(m.onImmersiveReady())
        assertEquals(State.IMMERSIVE, m.state)
        val leave = m.requestWindow()
        assertEquals(State.LEAVING, m.state)
        assertTrue(leave.has(Effect.ShowWindow) && leave.has(Effect.CloseImmersive) && leave.has(Effect.DetachVideo(vm)))
        window(Event.ON_PAUSE)
        assertEquals(emptyList(), ran, "the window counts as resumed while it is brought back")
        window(Event.ON_RESUME)
        settle()
        assertEquals(State.WINDOW, m.state)
        assertEquals(Reason.WINDOW_RESUMED, m.lastReason)
        immersive(Event.ON_PAUSE)
        immersive(Event.ON_STOP)
        immersive(Event.ON_DESTROY)
        assertEquals(emptyList(), ran, "no pause, stop, start or resume ran")
    }

    /** P2.6d: Quest 2 keeps the hidden window RESUMED without any events (device run P2.6c); only the theater reports. */
    private fun enterWithResumedWindow() {
        openWindow()
        // The kept bodies come from the window's own earlier events (the entry was paused and stopped once before).
        window(Event.ON_PAUSE)
        window(Event.ON_STOP)
        window(Event.ON_START)
        window(Event.ON_RESUME)
        ran.clear()
        m.requestImmersive()
        m.onImmersiveCreated(activity)
        immersive(Event.ON_START)
        immersive(Event.ON_RESUME)
        runBodies(m.onImmersiveReady())
        assertEquals(State.IMMERSIVE, m.state)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `quest home pauses even though the hidden window stays resumed`() {
        enterWithResumedWindow()
        immersive(Event.ON_PAUSE)
        assertEquals(listOf(Event.ON_PAUSE), ran)
        immersive(Event.ON_STOP)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP), ran)
        immersive(Event.ON_START)
        immersive(Event.ON_RESUME)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP, Event.ON_START, Event.ON_RESUME), ran,
            "back from home: resumeForLifecycle, no auto-play")
        assertEquals(State.IMMERSIVE, m.state)
    }

    @Test
    fun `quest home pauses through the fallback when no body was kept`() {
        // BL9 (device run P2.6d): the window never paused, so no ON_PAUSE body exists; the pause is the broker's fallback.
        openWindow()  // attached, CREATE/START/RESUME only: bodies for START and RESUME, none for PAUSE or STOP
        m.requestImmersive()
        m.onImmersiveCreated(activity)
        immersive(Event.ON_START)
        immersive(Event.ON_RESUME)
        runBodies(m.onImmersiveReady())
        assertEquals(State.IMMERSIVE, m.state)
        val pause = immersive(Event.ON_PAUSE)
        assertEquals(listOf(Event.ON_PAUSE), pause.fallbacks())
        assertEquals(Effect.Fallback(Event.ON_PAUSE, vm), pause.filterIsInstance<Effect.Fallback>().single())
        assertEquals(emptyList(), ran)
        assertEquals(emptyList(), immersive(Event.ON_STOP).fallbacks(), "ON_STOP has a condition upstream: no fallback")
        immersive(Event.ON_START)
        val resume = immersive(Event.ON_RESUME)
        assertEquals(listOf(Event.ON_START, Event.ON_RESUME), ran, "the kept ON_START and ON_RESUME bodies run (resumeForLifecycle, no auto-play)")
        assertEquals(emptyList(), resume.fallbacks())
        assertEquals(State.IMMERSIVE, m.state)
    }

    @Test
    fun `a kept pause body runs instead of the fallback`() {
        enterWithResumedWindow()
        assertEquals(emptyList(), immersive(Event.ON_PAUSE).fallbacks())
        assertEquals(listOf(Event.ON_PAUSE), ran)
    }

    @Test
    fun `leaving from quest home brings the window back and starts it once`() {
        enterWithResumedWindow()
        immersive(Event.ON_PAUSE)
        immersive(Event.ON_STOP)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP), ran)
        val leave = runBodies(m.requestWindow())
        assertEquals(State.LEAVING, m.state)
        assertTrue(leave.has(Effect.ShowWindow) && leave.has(Effect.CloseImmersive))
        // The window is still RESUMED, so leaving lifts the merged level: one START and one RESUME.
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP, Event.ON_START, Event.ON_RESUME), ran)
        // The new intent to the resumed window then pauses and resumes it once more (the handoff was not forced up
        // because the player was stopped when leaving began). The player ends paused: resumeForLifecycle never plays.
        window(Event.ON_PAUSE)
        window(Event.ON_RESUME)
        assertEquals(State.WINDOW, m.state)
        assertEquals(Reason.WINDOW_RESUMED, m.lastReason)
        val expected = listOf(Event.ON_PAUSE, Event.ON_STOP, Event.ON_START, Event.ON_RESUME, Event.ON_PAUSE, Event.ON_RESUME)
        assertEquals(expected, ran)
        immersive(Event.ON_DESTROY)
        assertEquals(expected, ran, "the old theater finishing runs nothing")
    }

    @Test
    fun `theater closed after it paused and stopped does not pause again`() {
        enterWithResumedWindow()
        immersive(Event.ON_PAUSE)
        immersive(Event.ON_STOP)
        val closed = immersive(Event.ON_DESTROY)
        assertEquals(State.WINDOW, m.state)
        assertEquals(Reason.IMMERSIVE_CLOSED, m.lastReason)
        assertFalse(closed.has(Effect.ShowWindow))
        assertEquals(1, ran.count { it == Event.ON_PAUSE }, "no second pause: $ran")
        assertEquals(1, ran.count { it == Event.ON_STOP }, "$ran")
    }

    @Test
    fun `theater that never paused leaves the resumed window alone`() {
        enterWithResumedWindow()
        immersive(Event.ON_DESTROY)
        assertEquals(State.WINDOW, m.state)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `a resumed window that gets no new-intent pause returns on the leave timeout without running anything`() {
        openWindow()
        m.requestImmersive()
        m.onImmersiveCreated(activity)
        immersive(Event.ON_RESUME)
        runBodies(m.onImmersiveReady())
        m.requestWindow()
        runBodies(m.onTimeout(Timer.LEAVE))
        assertEquals(State.WINDOW, m.state)
        assertEquals(Reason.LEAVE_TIMEOUT, m.lastReason)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `repeated and conflicting requests`() {
        assertTrue(m.requestWindow().isEmpty(), "nothing to leave in WINDOW")
        enterImmersive()
        assertTrue(m.requestImmersive().isEmpty(), "already immersive")
        assertTrue(m.requestWindow().isNotEmpty())
        assertTrue(m.requestWindow().isEmpty(), "already leaving")
        assertFalse(m.requestImmersive().has(Effect.StartImmersive), "not started while leaving (queued, BL39)")
        assertEquals(State.LEAVING, m.state)
    }

    @Test
    fun `a second VR request while entering is a no-op`() {
        openWindow()
        m.requestImmersive()
        assertTrue(m.requestImmersive().isEmpty())
        assertEquals(State.ENTERING, m.state)
    }

    @Test
    fun `window request while entering cancels and closes the pending theater`() {
        openWindow()
        m.requestImmersive()
        window(Event.ON_PAUSE)
        val cancel = m.requestWindow()
        assertEquals(State.LEAVING, m.state)
        assertTrue(cancel.has(Effect.Cancel(Timer.ENTER)) && cancel.has(Effect.ShowWindow) && cancel.has(Effect.CloseImmersive))
        assertFalse(cancel.any { it is Effect.DetachVideo }, "no video was attached")
        assertTrue(m.onImmersiveCreated(activity).has(Effect.CloseImmersive), "a late theater is closed")
        assertTrue(m.onImmersiveReady().has(Effect.CloseImmersive), "and closed again once it has an exit handler")
        window(Event.ON_RESUME)
        settle()
        assertEquals(State.WINDOW, m.state)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `cancel before the window paused goes straight back to the window`() {
        openWindow()
        m.requestImmersive()
        val cancel = m.requestWindow()
        assertEquals(State.WINDOW, m.state)
        assertTrue(cancel.has(Effect.CloseImmersive))
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `theater activity destroyed while entering falls back to the window`() {
        openWindow()
        m.requestImmersive()
        window(Event.ON_PAUSE)
        m.onImmersiveCreated(activity)
        val failed = immersive(Event.ON_DESTROY)
        assertEquals(State.LEAVING, m.state)
        assertEquals(Reason.ENTER_FAILED, m.lastReason)
        assertTrue(failed.has(Effect.ShowWindow))
        assertFalse(failed.has(Effect.CloseImmersive), "it is gone already")
        window(Event.ON_STOP)
        window(Event.ON_START)
        window(Event.ON_RESUME)
        settle()
        assertEquals(State.WINDOW, m.state)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `theater never created times out and the window not coming back pauses`() {
        openWindow()
        m.requestImmersive()
        window(Event.ON_PAUSE)
        window(Event.ON_STOP)
        val failed = runBodies(m.onTimeout(Timer.ENTER))
        assertEquals(Reason.ENTER_FAILED, m.lastReason)
        assertTrue(failed.has(Effect.CloseImmersive), "it may still come")
        assertTrue(ran.isEmpty(), "the window counts as resumed while it is brought back")
        runBodies(m.onTimeout(Timer.LEAVE))
        assertEquals(State.WINDOW, m.state)
        assertEquals(Reason.LEAVE_TIMEOUT, m.lastReason)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP), ran, "app in the background: upstream's own handling")
    }

    @Test
    fun `stale timeouts do nothing`() {
        enterImmersive()
        assertTrue(m.onTimeout(Timer.ENTER).isEmpty())
        assertTrue(m.onTimeout(Timer.LEAVE).isEmpty())
        assertEquals(State.IMMERSIVE, m.state)
    }

    @Test
    fun `start failure returns to the window without closing anything`() {
        openWindow()
        m.requestImmersive()
        val failed = m.onStartFailed()
        assertEquals(State.WINDOW, m.state)
        assertEquals(Reason.WINDOW_RESUMED, m.lastReason)
        assertTrue(failed.any { it is Effect.Transition && it.reason == Reason.ENTER_FAILED })
        assertFalse(failed.has(Effect.CloseImmersive))
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `theater in the background pauses like upstream and comes back without auto-play`() {
        enterImmersive()
        immersive(Event.ON_PAUSE)
        assertEquals(listOf(Event.ON_PAUSE), ran)
        immersive(Event.ON_STOP)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP), ran)
        immersive(Event.ON_START)
        immersive(Event.ON_RESUME)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP, Event.ON_START, Event.ON_RESUME), ran,
            "the window's last ON_START / ON_RESUME bodies (resumeForLifecycle: no auto-play)")
        assertEquals(State.IMMERSIVE, m.state)
    }

    @Test
    fun `theater closed without a request pauses and does not start the window`() {
        enterImmersive()
        immersive(Event.ON_PAUSE)
        immersive(Event.ON_STOP)
        val closed = immersive(Event.ON_DESTROY)
        assertEquals(State.WINDOW, m.state)
        assertEquals(Reason.IMMERSIVE_CLOSED, m.lastReason)
        assertFalse(closed.has(Effect.ShowWindow), "the user may have quit")
        assertTrue(closed.has(Effect.DetachVideo(vm)))
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP), ran)
        window(Event.ON_START)
        window(Event.ON_RESUME)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP, Event.ON_START, Event.ON_RESUME), ran, "window mode again")
    }

    @Test
    fun `player exit or a state that needs the window leaves the theater`() {
        enterImmersive()
        val exited = m.onPlayerExited()
        assertEquals(Reason.PLAYER_EXITED, m.lastReason)
        assertTrue(exited.has(Effect.DetachVideo(vm)) && exited.has(Effect.ShowWindow) && exited.has(Effect.CloseImmersive))

        val other = PlayerHandoff()
        other.onPlayerAttached(vm)
        other.onWindowEvent(vm, Event.ON_RESUME) {}
        assertTrue(other.onPlayerExited().isEmpty() && other.onPlayerNeedsWindow().isEmpty(), "no-ops in WINDOW")
        other.requestImmersive()
        val needs = other.onPlayerNeedsWindow()
        assertTrue(needs.any { it is Effect.Transition && it.reason == Reason.PLAYER_NEEDS_WINDOW }, "$needs")
        assertEquals(State.WINDOW, other.state, "the window had not paused yet, so straight back")
    }

    @Test
    fun `player lost while immersive drops its lifecycle bodies`() {
        enterImmersive()
        val lost = m.onPlayerDetached(vm)
        assertEquals(State.LEAVING, m.state)
        assertEquals(Reason.PLAYER_LOST, m.lastReason)
        assertTrue(lost.has(Effect.ShowWindow))
        runBodies(m.onTimeout(Timer.LEAVE))
        assertEquals(State.WINDOW, m.state)
        assertEquals(emptyList(), ran, "the cleared ViewModel's bodies are never run")
    }

    @Test
    fun `a player opened while immersive takes over the theater and the old one pauses`() {
        enterImmersive()
        val next = Any()
        val out = m.onPlayerAttached(next)
        val moves = out.filterNot { it is Effect.Snapshot }
        assertEquals(
            listOf(Effect.DetachVideo(vm), Effect.Fallback(Event.ON_PAUSE, vm), Effect.SessionPlayerChanged(next), Effect.AttachVideo(next)),
            moves,
        )
        assertEquals(State.IMMERSIVE, m.state)
        // The old screen goes away later: nothing happens to the theater.
        assertTrue(m.onPlayerDetached(vm).isEmpty())
        assertEquals(State.IMMERSIVE, m.state)
        // Quest home pauses the new player; leaving gives its video back.
        assertEquals(listOf(Event.ON_PAUSE), immersive(Event.ON_PAUSE).fallbacks())
        assertTrue(m.requestWindow().has(Effect.DetachVideo(next)))
    }

    @Test
    fun `a player opened while entering gets the video when the theater shows`() {
        openWindow()
        m.requestImmersive()
        val next = Any()
        assertFalse(m.onPlayerAttached(next).any { it is Effect.AttachVideo || it is Effect.DetachVideo })
        m.onImmersiveCreated(activity)
        assertTrue(m.onImmersiveReady().has(Effect.AttachVideo(next)))
    }

    @Test
    fun `a player recreated while leaving ends the handoff with its own resume`() {
        enterImmersive()
        m.onPlayerDetached(vm)
        val vm2 = Any()
        m.onPlayerAttached(vm2)
        window(Event.ON_CREATE, vm2)
        window(Event.ON_START, vm2)
        assertEquals(State.LEAVING, m.state)
        window(Event.ON_RESUME, vm2)
        assertEquals(State.WINDOW, m.state)
        assertEquals(listOf(Event.ON_CREATE, Event.ON_START, Event.ON_RESUME), ran)
    }

    @Test
    fun `the same player back before the theater is gone does not end leaving as gone`() {
        enterImmersive()
        m.requestWindow()
        m.onPlayerDetached(vm)
        m.onPlayerAttached(vm)
        immersive(Event.ON_DESTROY)
        assertEquals(State.LEAVING, m.state, "waits for the window")
        window(Event.ON_CREATE)
        window(Event.ON_START)
        window(Event.ON_RESUME)
        settle()
        assertEquals(State.WINDOW, m.state)
    }

    @Test
    fun `another player's events and ON_CREATE or ON_DESTROY are never held`() {
        enterImmersive()
        assertTrue(m.onWindowEvent(Any(), Event.ON_PAUSE) {}.any { it is Effect.Run }, "not the session player")
        assertTrue(window(Event.ON_DESTROY).any { it is Effect.Run })
        assertEquals(listOf(Event.ON_DESTROY), ran)
    }

    @Test
    fun `a theater started without a request is adopted`() {
        openWindow()
        val adopted = m.onImmersiveCreated(activity)
        assertEquals(State.ENTERING, m.state)
        assertEquals(Reason.EXTERNAL, m.lastReason)
        assertFalse(adopted.has(Effect.StartImmersive))
        window(Event.ON_PAUSE)
        immersive(Event.ON_RESUME)
        m.onImmersiveReady()
        assertEquals(State.IMMERSIVE, m.state)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `events of an older theater activity are ignored`() {
        enterImmersive()
        m.requestWindow()
        window(Event.ON_RESUME)
        settle()
        assertEquals(State.WINDOW, m.state)
        immersive(Event.ON_DESTROY, activity)
        val next = Any()
        m.requestImmersive()
        window(Event.ON_PAUSE)
        m.onImmersiveCreated(next)
        assertTrue(immersive(Event.ON_DESTROY, activity).isEmpty(), "the previous theater reporting late")
        assertEquals(State.ENTERING, m.state)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `effects carry the player key so the video leaves the right player after the machine moved on`() {
        enterImmersive()
        val closed = immersive(Event.ON_DESTROY)
        assertTrue(closed.has(Effect.DetachVideo(vm)) && closed.has(Effect.Snapshot("window", vm)), "$closed")
        assertEquals(null, m.sessionPlayer, "the machine has moved on by the time the broker executes")

        val other = PlayerHandoff()
        other.onPlayerAttached(vm)
        other.onWindowEvent(vm, Event.ON_RESUME) {}
        other.requestImmersive()
        other.onWindowEvent(vm, Event.ON_PAUSE) {}
        other.onImmersiveCreated(activity)
        other.onImmersiveEvent(activity, Event.ON_RESUME)
        val ready = other.onImmersiveReady()
        assertTrue(ready.has(Effect.AttachVideo(vm)) && ready.has(Effect.Snapshot("immersive", vm)))
        val lost = other.onPlayerDetached(vm)
        assertTrue(lost.has(Effect.DetachVideo(vm)), "$lost")
    }

    @Test
    fun `leaving with the app in the background does not start or resume the window`() {
        enterImmersive()
        immersive(Event.ON_PAUSE)
        immersive(Event.ON_STOP)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP), ran)
        val leave = runBodies(m.requestWindow())
        assertEquals(State.LEAVING, m.state)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP), ran, "no START/RESUME while stopped: $leave")
        runBodies(m.onTimeout(Timer.LEAVE))
        assertEquals(State.WINDOW, m.state)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP), ran, "and no second pause/stop on the timeout")
        window(Event.ON_START)
        window(Event.ON_RESUME)
        assertEquals(listOf(Event.ON_PAUSE, Event.ON_STOP, Event.ON_START, Event.ON_RESUME), ran, "when it really comes back")
    }

    @Test
    fun `leaving the stopped window and a real resume run START and RESUME once`() {
        enterImmersive()
        immersive(Event.ON_PAUSE)
        immersive(Event.ON_STOP)
        ran.clear()
        m.requestWindow()
        window(Event.ON_START)
        assertEquals(listOf(Event.ON_START), ran)
        window(Event.ON_RESUME)
        assertEquals(State.WINDOW, m.state)
        assertEquals(listOf(Event.ON_START, Event.ON_RESUME), ran)
    }

    @Test
    fun `a theater that arrives after the handoff left is closed, not adopted`() {
        openWindow()
        m.requestImmersive()
        window(Event.ON_PAUSE)
        val cancel = m.requestWindow()
        assertTrue(cancel.has(Effect.Arm(Timer.CLOSE, PlayerHandoff.ENTER_TIMEOUT_MS)), "$cancel")
        window(Event.ON_RESUME)
        settle()
        assertEquals(State.WINDOW, m.state)

        val late = m.onImmersiveCreated(activity)
        assertEquals(State.WINDOW, m.state, "not adopted")
        assertTrue(late.has(Effect.CloseImmersive) && late.none { it is Effect.Transition }, "$late")
        assertTrue(m.onImmersiveReady().has(Effect.CloseImmersive))
        assertFalse(m.requestImmersive().has(Effect.StartImmersive), "alive until it reports ON_DESTROY")
        m.requestWindow()  // takes the queued request back
        val gone = immersive(Event.ON_DESTROY)
        assertTrue(gone.has(Effect.Cancel(Timer.CLOSE)))
        assertEquals(State.WINDOW, m.state)

        // A later adb-started theater is adopted again.
        val adopted = Any()
        m.onImmersiveCreated(adopted)
        assertEquals(State.ENTERING, m.state)
        assertEquals(Reason.EXTERNAL, m.lastReason)
    }

    @Test
    fun `the close-pending mark expires`() {
        openWindow()
        m.requestImmersive()
        m.requestWindow()
        assertEquals(State.WINDOW, m.state)
        assertTrue(m.onTimeout(Timer.CLOSE).isEmpty())
        m.onImmersiveCreated(activity)
        assertEquals(State.ENTERING, m.state, "after the timeout a theater is adopted")
        assertEquals(Reason.EXTERNAL, m.lastReason)
    }

    @Test
    fun `a VR request waits until the previous theater has been destroyed`() {
        enterImmersive()
        m.requestWindow()
        window(Event.ON_START)
        window(Event.ON_RESUME)
        settle()
        assertEquals(State.WINDOW, m.state)
        assertFalse(m.requestImmersive().has(Effect.StartImmersive), "D57: an ENTER intent into a dying theater is dropped")
        assertEquals(State.WINDOW, m.state)
        assertEquals(1, immersive(Event.ON_DESTROY).count { it == Effect.StartImmersive })
        assertEquals(State.ENTERING, m.state)
    }

    // --- BL39: requests and exits around LEAVING ---

    private fun queuedArm() = Effect.Arm(Timer.QUEUED, PlayerHandoff.LEAVE_TIMEOUT_MS)

    /** Panel toggle: the handoff leaves and waits for the window and the theater. */
    private fun leaveToWindow() {
        enterImmersive()
        runBodies(m.requestWindow())
        ran.clear()
    }

    @Test
    fun `a request while leaving runs once the window resumed and the theater is destroyed`() {
        leaveToWindow()
        val queued = m.requestImmersive()
        assertEquals(listOf<Effect>(queuedArm()), queued)
        assertTrue(m.requestImmersive().isEmpty(), "already queued")
        assertFalse(window(Event.ON_START).has(Effect.StartImmersive))
        assertFalse(window(Event.ON_RESUME).has(Effect.StartImmersive), "the theater is still up")
        immersive(Event.ON_PAUSE)
        immersive(Event.ON_STOP)
        val gone = immersive(Event.ON_DESTROY)
        assertEquals(1, gone.count { it == Effect.StartImmersive }, "$gone")
        assertEquals(Effect.StartImmersive, gone.last())
        assertTrue(gone.has(Effect.Cancel(Timer.QUEUED)) && gone.has(Effect.Cancel(Timer.SETTLE)), "$gone")
        assertEquals(State.ENTERING, m.state)
        assertEquals(emptyList(), ran, "no pause or stop in the whole round trip")
    }

    @Test
    fun `a queued request also runs when the window resumes after the theater is gone`() {
        leaveToWindow()
        m.requestImmersive()
        assertFalse(immersive(Event.ON_DESTROY).has(Effect.StartImmersive), "the window has not come back")
        assertEquals(State.LEAVING, m.state)
        window(Event.ON_START)
        assertTrue(window(Event.ON_RESUME).has(Effect.StartImmersive))
        assertEquals(State.ENTERING, m.state)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `exiting the player ends leaving as soon as the theater is destroyed`() {
        enterImmersive()
        ran.clear()
        runBodies(m.onPlayerExited())
        assertEquals(State.LEAVING, m.state, "the theater is still there")
        val gone = immersive(Event.ON_DESTROY)
        assertEquals(State.WINDOW, m.state)
        assertEquals(Reason.PLAYER_GONE, m.lastReason)
        assertTrue(gone.has(Effect.Cancel(Timer.LEAVE)))
        assertEquals(emptyList(), ran, "nothing runs on a released player")

        // The next film can enter at once, no 5 s wait.
        val next = Any()
        m.onPlayerDetached(vm)
        m.onPlayerAttached(next)
        assertTrue(m.requestImmersive().has(Effect.StartImmersive))
    }

    @Test
    fun `a request for the next player before the theater is gone is queued and runs once`() {
        enterImmersive()
        m.onPlayerExited()
        m.onPlayerDetached(vm)
        val next = Any()
        m.onPlayerAttached(next)
        assertEquals(listOf<Effect>(queuedArm()), m.requestImmersive())
        val gone = immersive(Event.ON_DESTROY)
        assertEquals(1, gone.count { it == Effect.StartImmersive }, "$gone")
        assertEquals(State.ENTERING, m.state)
        assertEquals(next, m.sessionPlayer)
        assertTrue(m.onTimeout(Timer.LEAVE).none { it == Effect.StartImmersive })
    }

    @Test
    fun `a queued request is dropped by its timeout, by the window toggle and with its player`() {
        leaveToWindow()
        m.requestImmersive()
        assertTrue(m.onTimeout(Timer.QUEUED).isEmpty())
        assertFalse(immersive(Event.ON_DESTROY).has(Effect.StartImmersive))

        val other = PlayerHandoff()
        other.onPlayerAttached(vm)
        other.requestImmersive()
        other.onImmersiveCreated(activity)
        other.onImmersiveReady()
        other.requestWindow()
        other.requestImmersive()
        assertEquals(listOf<Effect>(Effect.Cancel(Timer.QUEUED)), other.requestWindow())
        other.requestImmersive()
        other.onPlayerDetached(vm)
        val gone = other.onImmersiveEvent(activity, Event.ON_DESTROY)
        assertFalse(gone.has(Effect.StartImmersive), "$gone")
        assertEquals(State.WINDOW, other.state)
    }

    @Test
    fun `the leave timeout runs a queued request only when the theater is gone`() {
        leaveToWindow()
        m.requestImmersive()
        val late = m.onTimeout(Timer.LEAVE)
        assertEquals(State.WINDOW, m.state)
        assertFalse(late.has(Effect.StartImmersive), "the theater never reported its destroy")
        assertTrue(immersive(Event.ON_DESTROY).has(Effect.StartImmersive))
    }

    @Test
    fun `only the exits upstream would make need the window, everything inside the player stays in VR`() {
        val playing = PlayerUiState(showLoadingOverlay = false)
        assertFalse(PlayerHandoff.needsWindow(playing))
        assertTrue(PlayerHandoff.needsWindow(playing.copy(playbackEnded = true)))
        assertTrue(PlayerHandoff.needsWindow(playing.copy(pendingExitReason = PlayerExitReason.StillWatchingPrompt)))
        // The full table is in XrPlayerPromptsTest.
    }

    /**
     * A film paused by a media key started again on every change between window and theater: upstream's first frame on the new
     * surface plays unless `userPausedManually` ([PlayerSessionBroker.keepPaused] sets it from this).
     */
    @Test
    fun `a paused film stays paused when its picture moves, a playing or loading one is left alone`() {
        fun marks(marked: Boolean = false, shown: Boolean = true, playing: Boolean = false, held: Boolean = false) =
            PlayerHandoff.marksPaused(marked, shown, playing, held)
        assertTrue(marks())
        assertFalse(marks(marked = true), "its own pause button has marked it")
        assertFalse(marks(playing = true))
        assertFalse(marks(shown = false), "upstream starts it at its first frame")
        assertFalse(marks(held = true), "upstream starts it once the resume position is known")
    }
}

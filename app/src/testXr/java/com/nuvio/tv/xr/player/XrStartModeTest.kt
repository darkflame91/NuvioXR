package com.nuvio.tv.xr.player

import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import androidx.lifecycle.Lifecycle.Event
import com.nuvio.tv.TestPreferencesStore
import com.nuvio.tv.xr.player.PlayerHandoff.Effect
import com.nuvio.tv.xr.player.PlayerHandoff.Reason
import com.nuvio.tv.xr.player.PlayerHandoff.State
import com.nuvio.tv.xr.player.PlayerHandoff.Timer
import com.nuvio.tv.xr.player.XrStartMode.Mode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** P2.13 (D124): the player a film opens in, and what changes it. */
class XrStartModeTest {
    private val m = PlayerHandoff()
    private val film = Any()
    private val theater = Any()

    private fun List<Effect>.chosen() = filterIsInstance<Effect.Chosen>().map { it.mode }

    /** A player whose screen is still sliding in: started, not resumed. */
    private fun open(key: Any = film) {
        m.onPlayerAttached(key)
        listOf(Event.ON_CREATE, Event.ON_START).forEach { m.onWindowEvent(key, it) {} }
    }

    private fun show(): List<Effect> {
        m.onImmersiveCreated(theater)
        m.onImmersiveEvent(theater, Event.ON_START)
        m.onImmersiveEvent(theater, Event.ON_RESUME)
        return m.onImmersiveReady()
    }

    @Test
    fun `the first film opens in the theater, later ones in the player last chosen`() {
        assertEquals(Mode.THEATER, XrStartMode.decide(explicit = null, chosen = null, crashedInTheater = false))
        for (mode in Mode.entries) assertEquals(mode, XrStartMode.decide(null, mode, false))
    }

    @Test
    fun `an explicit mode wins, a crash in the theater means the window`() {
        for (explicit in Mode.entries) for (chosen in Mode.entries + null) for (crashed in listOf(false, true)) {
            assertEquals(explicit, XrStartMode.decide(explicit, chosen, crashed))
        }
        for (chosen in Mode.entries + null) assertEquals(Mode.WINDOW, XrStartMode.decide(null, chosen, true))
    }

    @Test
    fun `the start rule itself chooses nothing, and the film waits until the theater shows`() {
        open()
        assertFalse(m.theaterComing)
        val asked = m.requestImmersive()
        assertTrue(m.theaterComing)
        val shown = show()
        assertFalse(m.theaterComing)
        assertTrue(m.playerInFront, "though the window never resumed")
        assertEquals(emptyList(), (asked + shown).chosen())
    }

    @Test
    fun `the button chooses the theater once it shows`() {
        open()
        assertEquals(emptyList(), m.requestImmersive(byViewer = true).chosen())
        assertEquals(listOf(Mode.THEATER), show().chosen())
    }

    @Test
    fun `the corner button back to the window chooses the window`() {
        open()
        m.requestImmersive()
        show()
        assertEquals(listOf(Mode.WINDOW), m.requestWindow(byViewer = true).chosen())
        assertEquals(emptyList(), m.requestWindow(byViewer = true).chosen(), "once")
    }

    @Test
    fun `exit, the end of the film, a lost player and a closed theater choose nothing`() {
        val ways = listOf<(PlayerHandoff) -> List<Effect>>(
            { it.onPlayerExited() }, { it.onPlayerNeedsWindow() }, { it.onPlayerDetached(film) }, { it.requestWindow() },
            { it.onImmersiveEvent(theater, Event.ON_PAUSE) + it.onImmersiveEvent(theater, Event.ON_STOP) },
            { it.onImmersiveEvent(theater, Event.ON_DESTROY) },
        )
        for ((i, way) in ways.withIndex()) {
            val h = PlayerHandoff()
            h.onPlayerAttached(film)
            h.requestImmersive()
            h.onImmersiveCreated(theater)
            h.onImmersiveEvent(theater, Event.ON_RESUME)
            h.onImmersiveReady()
            assertEquals(emptyList(), way(h).chosen(), "way $i")
            assertFalse(h.theaterComing, "way $i")
        }
    }

    @Test
    fun `a theater that fails chooses nothing and lets the film start in the window`() {
        val failures = listOf<() -> List<Effect>>(
            { m.onStartFailed() },
            { m.onTimeout(Timer.ENTER) },
            { m.onImmersiveCreated(theater) + m.onImmersiveEvent(theater, Event.ON_DESTROY) },
        )
        for ((i, fail) in failures.withIndex()) {
            open(film)
            m.requestImmersive(byViewer = i % 2 == 0)
            val out = fail()
            assertEquals(Reason.ENTER_FAILED, out.filterIsInstance<Effect.Transition>().first().reason)
            assertEquals(emptyList(), out.chosen())
            assertFalse(m.theaterComing, "failure $i")
            m.onWindowEvent(film, Event.ON_RESUME) {}
            m.onTimeout(Timer.SETTLE)
            m.onTimeout(Timer.LEAVE)
            m.onTimeout(Timer.CLOSE)
            assertEquals(State.WINDOW, m.state)
        }
    }

    @Test
    fun `the next film waits while the last theater closes, and a dropped request lets it go`() {
        open()
        m.requestImmersive()
        show()
        m.onPlayerExited()
        val next = Any()
        open(next)
        m.requestImmersive()
        assertEquals(State.LEAVING, m.state)
        assertTrue(m.theaterComing, "queued")
        m.onImmersiveEvent(theater, Event.ON_DESTROY)
        assertEquals(State.ENTERING, m.state)
        assertTrue(m.theaterComing)

        val h = PlayerHandoff()
        h.onPlayerAttached(film)
        h.requestImmersive()
        h.onImmersiveCreated(theater)
        h.onImmersiveReady()
        h.requestWindow()
        h.requestImmersive(byViewer = true)
        assertTrue(h.theaterComing)
        h.onTimeout(Timer.QUEUED)
        assertFalse(h.theaterComing)
    }

    @Test
    fun `a queued press of the button still chooses`() {
        open()
        m.requestImmersive()
        show()
        m.requestWindow(byViewer = true)
        m.requestImmersive(byViewer = true)
        m.onImmersiveEvent(theater, Event.ON_DESTROY)
        m.onWindowEvent(film, Event.ON_RESUME) {}
        assertEquals(State.ENTERING, m.state)
        assertEquals(listOf(Mode.THEATER), show().chosen())
    }

    @Test
    fun `the choice is kept per profile and can be forgotten`() = runTest {
        val stores = mapOf(1 to TestPreferencesStore(), 2 to TestPreferencesStore())
        var profile = 1
        val store = XrStartModeStore({ stores.getValue(it) }) { profile }
        assertNull(store.get())
        store.set(Mode.WINDOW)
        assertEquals(Mode.WINDOW, store.get())
        profile = 2
        assertNull(store.get())
        profile = 1
        store.set(null)
        assertNull(store.get())
    }

    @Test
    fun `only failures of the app count as a crash`() {
        val front = RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        val cached = RunningAppProcessInfo.IMPORTANCE_CACHED
        for (importance in listOf(front, cached)) {
            for (reason in listOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE)) {
                assertTrue(XrTheaterCrash.isFailure(reason, importance), "reason $reason, importance $importance")
            }
            assertFalse(XrTheaterCrash.isFailure(ApplicationExitInfo.REASON_USER_REQUESTED, importance))
            assertFalse(XrTheaterCrash.isFailure(ApplicationExitInfo.REASON_EXIT_SELF, importance))
        }
    }

    @Test
    fun `memory, resource use and no answer count only with the app in front`() {
        for (reason in listOf(ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_ANR)) {
            assertTrue(XrTheaterCrash.isFailure(reason, RunningAppProcessInfo.IMPORTANCE_FOREGROUND), "reason $reason")
            assertTrue(XrTheaterCrash.isFailure(reason, RunningAppProcessInfo.IMPORTANCE_VISIBLE), "reason $reason")
            assertFalse(XrTheaterCrash.isFailure(reason, RunningAppProcessInfo.IMPORTANCE_SERVICE), "reason $reason")
            assertFalse(XrTheaterCrash.isFailure(reason, RunningAppProcessInfo.IMPORTANCE_CACHED), "reason $reason")
        }
    }

    @Test
    fun `where the system cannot report memory kills, signal 9 with the app in front counts`() {
        val signaled = ApplicationExitInfo.REASON_SIGNALED
        val front = RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        assertTrue(XrTheaterCrash.isFailure(signaled, front, status = 9, memoryKillsReported = false))
        assertFalse(XrTheaterCrash.isFailure(signaled, front, status = 9, memoryKillsReported = true))
        assertFalse(XrTheaterCrash.isFailure(signaled, front, status = 15, memoryKillsReported = false))
        assertFalse(XrTheaterCrash.isFailure(signaled, RunningAppProcessInfo.IMPORTANCE_CACHED, status = 9, memoryKillsReported = false))
    }

    /** Android 10: each [Verdict][XrTheaterCrash.Verdict] is a new process, the file outlives them. */
    @Test
    fun `without the system's reasons a file left by the theater counts as a crash, once`() {
        val file = File.createTempFile("theater", null).also { it.delete() }
        fun process(body: XrTheaterCrash.Marker.() -> Unit = {}): Boolean {
            val verdict = XrTheaterCrash.Verdict()
            val marker = XrTheaterCrash.Marker(file, verdict)
            val crashed = verdict.get(marker::take)
            marker.body()
            assertEquals(crashed, verdict.get(marker::take), "the same answer for this process's later films")
            return crashed
        }
        fun XrTheaterCrash.Marker.on(state: State, event: Event) { XrTheaterCrash.inFront(state, event)?.let(::set) }
        try {
            assertFalse(process { set(true); set(false) }, "the first start ever")
            assertFalse(process { set(true) }, "after going back to the window")
            assertTrue(process(), "after a crash in the theater")
            assertFalse(process { set(true); on(State.ENTERING, Event.ON_STOP) }, "films opened in the window since")
            assertTrue(process { set(true); on(State.IMMERSIVE, Event.ON_STOP) }, "died while the theater started")
            assertFalse(process { set(true); on(State.IMMERSIVE, Event.ON_STOP); on(State.IMMERSIVE, Event.ON_START) }, "ended while asleep")
            assertTrue(process { on(State.WINDOW, Event.ON_START) }, "died after waking up")
            assertFalse(process { set(true); set(true) }, "no player handed over")
            // The theater entered before any film asked: the old file still counts, for this process.
            val verdict = XrTheaterCrash.Verdict()
            val marker = XrTheaterCrash.Marker(file, verdict)
            marker.set(true)
            assertTrue(verdict.get { error("already answered") })
            marker.set(false)
            assertFalse(file.exists())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `a crash holds for every film of the process until the viewer chooses the theater`() {
        var reads = 0
        val verdict = XrTheaterCrash.Verdict()
        val read = { reads++; true }
        assertTrue(verdict.get(read))
        assertTrue(verdict.get(read), "the second film")
        verdict.dismiss()
        assertFalse(verdict.get(read))
        assertEquals(1, reads)
    }
}

package com.nuvio.tv.xr

import androidx.lifecycle.Lifecycle.Event
import com.nuvio.tv.xr.player.PlayerHandoff
import com.nuvio.tv.xr.player.PlayerHandoff.Effect
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P6.7b: stray launches of the immersive activity are refused, the app's own never. */
class XrLaunchGateTest {

    private val m = PlayerHandoff()
    private val player = Any()
    private val activity = Any()

    private fun refused(action: String? = XrPlayerControlsLink.ACTION_ENTER_THEATER, debug: Boolean = false) =
        XrLaunchGate.isStrayLaunch(debug, action, m.state, m.theaterExpected)

    private fun window(vararg events: Event) = events.forEach { m.onWindowEvent(player, it) {} }

    private fun openPlayer() {
        m.onPlayerAttached(player)
        window(Event.ON_CREATE, Event.ON_START, Event.ON_RESUME)
    }

    @Test
    fun `nothing asked for VR, as in a new process`() {
        assertTrue(refused())
        assertTrue(refused("android.intent.action.MAIN"))
        assertTrue(refused(null))
        openPlayer()
        assertTrue(refused(), "a playing window alone is no request")
    }

    @Test
    fun `the exit request and debug builds are never refused`() {
        assertFalse(refused(XrPlayerControlsLink.ACTION_EXIT_IMMERSIVE))
        assertFalse(refused(debug = true))
        assertFalse(refused("android.intent.action.MAIN", debug = true))
    }

    @Test
    fun `the app's own request has left WINDOW before the activity is started`() {
        openPlayer()
        val effects = m.requestImmersive()
        assertEquals(Effect.StartImmersive, effects.last(), "the state is set, then the activity starts")
        assertFalse(refused())
    }

    @Test
    fun `a request queued while leaving has left WINDOW before the activity is started`() {
        openPlayer()
        m.requestImmersive()
        window(Event.ON_PAUSE)
        m.onImmersiveCreated(activity)
        m.onImmersiveEvent(activity, Event.ON_RESUME)
        window(Event.ON_STOP)
        m.onImmersiveReady()
        m.requestWindow()
        assertFalse(m.requestImmersive().contains(Effect.StartImmersive), "queued")
        val effects = ArrayList<Effect>()
        effects += m.onImmersiveEvent(activity, Event.ON_STOP)
        effects += m.onImmersiveEvent(activity, Event.ON_DESTROY)
        effects += m.onWindowEvent(player, Event.ON_START) {}
        effects += m.onWindowEvent(player, Event.ON_RESUME) {}
        effects += m.onTimeout(PlayerHandoff.Timer.SETTLE)
        assertTrue(Effect.StartImmersive in effects, "$effects")
        assertFalse(refused())
    }

    @Test
    fun `a theater on its way after the request was taken back is left to the handoff`() {
        openPlayer()
        m.requestImmersive()
        m.requestWindow()
        assertEquals(PlayerHandoff.State.WINDOW, m.state)
        assertFalse(refused())
        assertTrue(m.onImmersiveCreated(activity).contains(Effect.CloseImmersive))
        m.onImmersiveEvent(activity, Event.ON_DESTROY)
        assertTrue(refused(), "it is gone: the next one is a stray")
    }
}

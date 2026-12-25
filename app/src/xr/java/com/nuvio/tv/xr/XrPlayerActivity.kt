package com.nuvio.tv.xr

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.util.withAppLocale
import com.nuvio.tv.xr.probe.ExoTextureProbe
import com.nuvio.tv.xr.probe.HybridSwitchProbe
import com.nuvio.tv.xr.probe.ImmersiveProbe
import com.nuvio.tv.xr.probe.MpvTextureProbe
import com.nuvio.tv.xr.probe.PanelProbe
import com.nuvio.tv.xr.probe.ProbeHost
import com.nuvio.tv.xr.probe.SceneProbe
import com.nuvio.tv.xr.probe.SoakProbe
import com.nuvio.tv.xr.probe.XrProbes
import com.nuvio.tv.xr.player.PlayerSessionBroker
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import com.nuvio.tv.xr.theater.XrTheater
import com.nuvio.xr.runtime.FoveationLevel
import com.nuvio.xr.runtime.XrEnvironment
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrSessionLifecycle
import com.nuvio.xr.runtime.XrSessionState

/**
 * Immersive (OpenXR) activity of NuvioXR. Declared in src/xr/AndroidManifest.xml with the immersive categories for
 * Meta Quest / Khronos and the Android XR full-space start mode; runs in its own task so MainActivity (the 2D panel)
 * stays alive behind it.
 *
 * Release builds start VR only for the app's own request ([XrLaunchGate], P6.7b).
 * Today: hosts the session from :xr-runtime (black frames) and finishes when the session ends. In debug builds an
 * extra `probe=<a..e|s>` (P0.6, P2.1 soak; see [XrProbes]) runs a probe in the session and leaves when it is done, and
 * `render` / `foveation` / `multiview` / `environment` extras set the render-core options ([XrProbes.applySessionOptions]).
 * Headset sleep, background and focus loss pause and resume the same session (XrSessionLifecycle); onDestroy never
 * waits for the render thread (P2.1: XrImmersiveSession.close is asynchronous).
 * P2.4: `-a com.nuvio.xr.action.ENTER_THEATER` ([XrPlayerControlsLink.ACTION_ENTER_THEATER], sent by the VR/window
 * toggle of the 2D player) shows the theater ([XrTheater]: screen-rig screen + the player controls panel). P2.6a:
 * theater sessions report their lifecycle to [PlayerSessionBroker] (handoff state, H4 lifecycle gate); P2.6b: the
 * session player's video is shown on the screen ([com.nuvio.tv.xr.theater.TheaterVideo], ARCHITECTURE-handoff.md §2.1, §2.1b, §2.2).
 */
class XrPlayerActivity : ComponentActivity(), XrImmersiveSession.Listener {

    private var session: XrImmersiveSession? = null
    private var probe: ImmersiveProbe? = null
    private var theater: XrTheater? = null

    /** P2.6a: this activity hosts (or was started for) a theater, so its lifecycle is reported to the broker. */
    private var theaterSession = false
    private var probeStarted = false
    private val createdNs = System.nanoTime()
    private val handler = Handler(Looper.getMainLooper())
    private val probeStartTimeout = Runnable {
        if (!probeStarted) {
            XrLog.w(COMPONENT, "probe start timeout: session not visible", "state" to session?.state)
            probe?.onStartTimeout()
        }
    }

    /** The app's language, as in MainActivity; the manifest keeps the activity alive over a language change. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase.withAppLocale())
        XrAppLanguage.applyDefault(newBase)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        XrAppLanguage.applyDefault(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        XrLog.i(COMPONENT, "onCreate", "task" to taskId)
        if (intent?.action == ACTION_EXIT_IMMERSIVE) {
            finish()  // exit request while not running: nothing to do
            return
        }
        if (refuseStrayLaunch(intent)) return  // P6.7b
        if (intent?.action == XrPlayerControlsLink.ACTION_ENTER_THEATER && XrProbes.immersiveRequest(intent) == null) {
            // Before the session starts: a failed start finishes and reports ON_DESTROY (ENTER_FAILED).
            theaterSession = true
            PlayerSessionBroker.onImmersiveCreated(this)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // P2.5b: in the theater a system BACK is the player's BACK (de-duplicated against the B/Y action).
                theater?.let {
                    XrLog.i(COMPONENT, "back pressed; theater handles it")
                    it.onSystemBack()
                    return
                }
                XrLog.i(COMPONENT, "back pressed; requesting session exit")
                session?.requestExit() ?: finish()
            }
        })

        val newSession = XrImmersiveSession(this)
        // Debug builds: P2.0 A/B switch `--es render projection` (P0.6 projection-layer path) and the P2.1 options
        // (`--es foveation high`, `--ez multiview false`, `--es environment passthrough`) and the P2.0a quad-edge switch
        // `--ez edgeAa false`.
        val options = XrProbes.applySessionOptions(intent, newSession)
        XrLog.i(COMPONENT, "render path", "path" to newSession.renderPath, "options" to options)
        if (!newSession.start(this)) {
            XrLog.w(COMPONENT, "OpenXR session unavailable on this device; finishing")
            finish()
            return
        }
        session = newSession
        val request = XrProbes.immersiveRequest(intent)
        if (request != null) startProbe(newSession, request)
        else if (intent?.action == XrPlayerControlsLink.ACTION_ENTER_THEATER) theater = XrTheater(this, newSession)
    }

    private fun startProbe(session: XrImmersiveSession, request: XrProbes.Request, startNs: Long = createdNs) {
        val host = ProbeHost(this, session, request, startNs) { session.requestExit() }
        probe = when (request.id) {
            "a" -> SceneProbe(host)
            "b" -> ExoTextureProbe(host)
            "c" -> MpvTextureProbe(host)
            "d" -> PanelProbe(host)
            "r" -> PanelProbe(host, rigMode = true)
            "e" -> HybridSwitchProbe.vrLeg(host)
            "s" -> SoakProbe(host)
            else -> null
        }
        XrLog.i(COMPONENT, "probe requested", "probe" to request.id, "runId" to request.runId, "url" to request.url)
        handler.postDelayed(probeStartTimeout, PROBE_START_TIMEOUT_MS)
    }

    /**
     * `adb shell am start -n <appId>/com.nuvio.tv.xr.XrPlayerActivity -a com.nuvio.xr.action.EXIT_IMMERSIVE` ends
     * the session cleanly (singleTask delivers it here); used by tests and, later, by the 2D handoff.
     *
     * A probe request (`--es probe <a..e>`) that arrives while the activity is already running starts that probe in the
     * current session (at once if the session is visible, else on the next VISIBLE state, with the usual start
     * timeout). If a probe is already loaded, the request is ignored with a warning: a probe ends by leaving immersive
     * mode, so launch again after it finished (`device.sh probe` force-stops the app before every run).
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        XrLog.i(COMPONENT, "onNewIntent", "action" to intent.action, "probe" to intent.getStringExtra(XrProbes.EXTRA_PROBE))
        if (intent.action == ACTION_EXIT_IMMERSIVE) {
            session?.requestExit() ?: finish()
            return
        }
        if (theater == null && probe == null && refuseStrayLaunch(intent)) return  // P6.7b: a running theater stays
        if (intent.action == XrPlayerControlsLink.ACTION_ENTER_THEATER) {
            val current = session
            if (current != null && probe == null && theater == null) {
                theaterSession = true
                PlayerSessionBroker.onImmersiveCreated(this)
                theater = XrTheater(this, current).also { if (current.state.isVisible) it.start() }
            }
            return
        }
        val request = XrProbes.immersiveRequest(intent) ?: return
        val current = session
        when {
            current == null -> XrLog.w(COMPONENT, "probe request ignored: no session", "probe" to request.id)
            probe != null -> XrLog.w(
                COMPONENT, "probe request ignored: a probe is already loaded", "probe" to request.id,
                "running" to probe?.id,
            )
            else -> {
                setIntent(intent)
                XrProbes.applySessionOptions(intent, current)
                probeStarted = false
                startProbe(current, request, System.nanoTime())
                val loaded = probe ?: return
                if (current.state.isVisible) {
                    loaded.onSessionState(current.state)
                    probeStarted = true
                    handler.removeCallbacks(probeStartTimeout)
                    loaded.start()
                }
            }
        }
    }

    /**
     * P6.7b: outside debug builds only the app's own VR request may start VR. Anything else (the system bringing this
     * activity back after the process died; other apps cannot start it at all) finishes here and brings the app's window
     * to the front.
     */
    private fun refuseStrayLaunch(intent: Intent?): Boolean {
        val stray = XrLaunchGate.isStrayLaunch(
            BuildConfig.BUILD_TYPE == "debug", intent?.action, PlayerSessionBroker.state, PlayerSessionBroker.theaterExpected,
        )
        if (!stray) return false
        XrLog.i(COMPONENT, "launch without a VR request; back to the app", "action" to intent?.action)
        runCatching {
            val window = getSystemService(ActivityManager::class.java).appTasks.firstOrNull { task ->
                val info = task.taskInfo
                @Suppress("DEPRECATION")
                info.id != taskId && info.baseIntent.component?.className != javaClass.name
            }
            if (window != null) window.moveToFront()
            else packageManager.getLaunchIntentForPackage(packageName)?.let(::startActivity)
        }.onFailure { XrLog.w(COMPONENT, "could not return to the app", throwable = it) }
        finish()
        return true
    }

    override fun onStart() {
        super.onStart()
        if (theaterSession) PlayerSessionBroker.onImmersiveLifecycle(this, Lifecycle.Event.ON_START)
    }

    override fun onResume() {
        super.onResume()
        XrLog.i(COMPONENT, "onResume")
        if (theaterSession) PlayerSessionBroker.onImmersiveLifecycle(this, Lifecycle.Event.ON_RESUME)
        probe?.onLifecycleEvent("activity", "onResume")
    }

    override fun onPause() {
        XrLog.i(COMPONENT, "onPause")
        probe?.onLifecycleEvent("activity", "onPause")
        if (theaterSession) PlayerSessionBroker.onImmersiveLifecycle(this, Lifecycle.Event.ON_PAUSE)
        super.onPause()
    }

    override fun onStop() {
        XrLog.i(COMPONENT, "onStop")
        probe?.onLifecycleEvent("activity", "onStop")
        if (theaterSession) PlayerSessionBroker.onImmersiveLifecycle(this, Lifecycle.Event.ON_STOP)
        super.onStop()
    }

    // --- P2.1 lifecycle news (main thread). The session handles all of it itself; logged and forwarded to probes. ---

    override fun onPhaseChanged(phase: XrSessionLifecycle.Phase) {
        XrLog.i(COMPONENT, "session phase", "phase" to phase)
        probe?.onLifecycleEvent("phase", phase.name)
        theater?.onPhaseChanged(phase)
    }

    override fun onEnvironmentChanged(requested: XrEnvironment, effective: XrEnvironment, xrResultCode: Int) {
        XrLog.i(COMPONENT, "environment", "requested" to requested, "effective" to effective, "result" to xrResultCode)
        probe?.onLifecycleEvent("environment", "requested=$requested effective=$effective result=$xrResultCode")
        if (requested == XrEnvironment.PASSTHROUGH && effective == XrEnvironment.BLACK) theater?.onPassthroughUnavailable()  // P7.1
    }

    override fun onSceneChanged(name: String, status: XrImmersiveSession.SceneStatus, gpuBytes: Long) {  // P7.1
        theater?.onSceneChanged(name, status)
    }

    override fun onReferenceSpaceChanged(referenceSpaceType: Int, poseValid: Boolean) {
        // LOCAL space recentred: every quad is placed in it, so the scene follows without our help.
        XrLog.i(COMPONENT, "recenter", "space" to referenceSpaceType, "poseValid" to poseValid)
        probe?.onLifecycleEvent("referenceSpace", "type=$referenceSpaceType poseValid=$poseValid")
    }

    override fun onUserPresenceChanged(present: Boolean) {
        XrLog.i(COMPONENT, "user presence", "present" to present)
        probe?.onLifecycleEvent("userPresence", if (present) "present" else "absent")
    }

    override fun onSessionRecreated(attempt: Int, xrResultCode: Int) {
        XrLog.w(COMPONENT, "session recreated", "attempt" to attempt, "result" to xrResultCode)
        probe?.onLifecycleEvent("sessionRecreated", "attempt=$attempt result=$xrResultCode")
    }

    override fun onFoveationApplied(level: FoveationLevel, xrResultCode: Int) {
        probe?.onLifecycleEvent("foveation", "level=$level result=$xrResultCode")
    }

    override fun onStateChanged(state: XrSessionState) {
        XrLog.d(COMPONENT, "session state", "state" to state)
        if (state.isVisible) theater?.start()
        val current = probe ?: return
        current.onSessionState(state)
        if (!probeStarted && state.isVisible) {
            probeStarted = true
            handler.removeCallbacks(probeStartTimeout)
            current.start()
        }
    }

    override fun onRefreshRateRequested(hz: Float, xrResultCode: Int) {
        if (theater != null) XrLog.i(COMPONENT, "refresh rate requested", "hz" to hz, "result" to xrResultCode)
        probe?.onRefreshRateRequested(hz, xrResultCode)
    }

    override fun onRefreshRateChanged(fromHz: Float, toHz: Float) {
        if (theater != null) XrLog.i(COMPONENT, "refresh rate changed", "fromHz" to fromHz, "currentHz" to toHz)
        probe?.onRefreshRateChanged(fromHz, toHz)
    }

    override fun onPassthroughChanged(requested: Boolean, enabled: Boolean, xrResultCode: Int) {
        probe?.onPassthroughChanged(requested, enabled, xrResultCode)
    }

    override fun onInteractionProfileChanged(left: String, right: String) {
        probe?.onInteractionProfileChanged(left, right)
    }

    override fun onSessionEnded(xrResultCode: Int, reason: String) {
        XrLog.i(COMPONENT, "session ended; finishing", "result" to xrResultCode, "reason" to reason)
        handler.removeCallbacks(probeStartTimeout)
        probe?.onSessionEnded(xrResultCode, reason)
        if (!isFinishing) finish()
    }

    override fun onDestroy() {
        XrLog.i(COMPONENT, "onDestroy", "finishing" to isFinishing)
        handler.removeCallbacks(probeStartTimeout)
        probe?.onActivityDestroyed()
        probe = null
        theater?.close()
        theater = null
        session?.close()
        session = null
        if (theaterSession) PlayerSessionBroker.onImmersiveLifecycle(this, Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    companion object {
        /** Intent action that makes a running XrPlayerActivity end its session and finish. */
        const val ACTION_EXIT_IMMERSIVE = XrPlayerControlsLink.ACTION_EXIT_IMMERSIVE
        private const val COMPONENT = "XrPlayerActivity"
        private const val PROBE_START_TIMEOUT_MS = 20_000L
    }
}

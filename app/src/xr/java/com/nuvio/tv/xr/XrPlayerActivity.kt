package com.nuvio.tv.xr

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.util.withAppLocale
import com.nuvio.tv.xr.player.PlayerSessionBroker
import com.nuvio.tv.xr.player.XrPlayerControlsLink
import com.nuvio.tv.xr.theater.XrTheater
import com.nuvio.xr.runtime.XrEnvironment
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrSessionLifecycle
import com.nuvio.xr.runtime.XrSessionState

/**
 * Immersive (OpenXR) activity. Runs in its own task so that MainActivity (the 2D panel) stays alive behind it. Release
 * builds start VR only for the app's own request ([XrLaunchGate]).
 *
 * [XrPlayerControlsLink.ACTION_ENTER_THEATER] shows the theater ([XrTheater]); its lifecycle is reported to
 * [PlayerSessionBroker], and the session player's video goes to its screen ([com.nuvio.tv.xr.theater.TheaterVideo]).
 * Headset sleep, background and focus loss pause and resume the same session (XrSessionLifecycle); onDestroy never
 * waits for the render thread (XrImmersiveSession.close is asynchronous).
 */
class XrPlayerActivity : ComponentActivity(), XrImmersiveSession.Listener {

    private var session: XrImmersiveSession? = null
    private var theater: XrTheater? = null

    /** This activity hosts (or was started for) a theater, so its lifecycle is reported to the broker. */
    private var theaterSession = false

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
        if (refuseStrayLaunch(intent)) return
        if (intent?.action == XrPlayerControlsLink.ACTION_ENTER_THEATER) {
            // Before the session starts: a failed start finishes and reports ON_DESTROY (ENTER_FAILED).
            theaterSession = true
            PlayerSessionBroker.onImmersiveCreated(this)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // In the theater a system BACK is the player's BACK (de-duplicated against the B/Y action).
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
        XrLog.i(COMPONENT, "render path", "path" to newSession.renderPath)
        if (!newSession.start(this)) {
            XrLog.w(COMPONENT, "OpenXR session unavailable on this device; finishing")
            finish()
            return
        }
        session = newSession
        if (intent?.action == XrPlayerControlsLink.ACTION_ENTER_THEATER) theater = XrTheater(this, newSession)
    }

    /**
     * `adb shell am start -n <appId>/com.nuvio.tv.xr.XrPlayerActivity -a com.nuvio.xr.action.EXIT_IMMERSIVE` ends the
     * session cleanly (singleTask delivers it here); the handoff sends it too.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        XrLog.i(COMPONENT, "onNewIntent", "action" to intent.action)
        if (intent.action == ACTION_EXIT_IMMERSIVE) {
            session?.requestExit() ?: finish()
            return
        }
        if (theater == null && refuseStrayLaunch(intent)) return  // A running theater stays
        if (intent.action == XrPlayerControlsLink.ACTION_ENTER_THEATER) {
            val current = session
            if (current != null && theater == null) {
                theaterSession = true
                PlayerSessionBroker.onImmersiveCreated(this)
                theater = XrTheater(this, current).also { if (current.state.isVisible) it.start() }
            }
        }
    }

    /**
     * Outside debug builds only the app's own VR request may start VR. Anything else (the system bringing this activity
     * back after the process died; other apps cannot start it at all) finishes here and brings the app's window to the
     * front.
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
    }

    override fun onPause() {
        XrLog.i(COMPONENT, "onPause")
        if (theaterSession) PlayerSessionBroker.onImmersiveLifecycle(this, Lifecycle.Event.ON_PAUSE)
        super.onPause()
    }

    override fun onStop() {
        XrLog.i(COMPONENT, "onStop")
        if (theaterSession) PlayerSessionBroker.onImmersiveLifecycle(this, Lifecycle.Event.ON_STOP)
        super.onStop()
    }

    // --- Session lifecycle news (main thread). The session handles all of it itself; logged and passed on to the theater.
    // ---

    override fun onPhaseChanged(phase: XrSessionLifecycle.Phase) {
        XrLog.i(COMPONENT, "session phase", "phase" to phase)
        theater?.onPhaseChanged(phase)
    }

    override fun onEnvironmentChanged(requested: XrEnvironment, effective: XrEnvironment, xrResultCode: Int) {
        XrLog.i(COMPONENT, "environment", "requested" to requested, "effective" to effective, "result" to xrResultCode)
        if (requested == XrEnvironment.PASSTHROUGH && effective == XrEnvironment.BLACK) theater?.onPassthroughUnavailable()
    }

    override fun onSceneChanged(name: String, status: XrImmersiveSession.SceneStatus, gpuBytes: Long) {
        theater?.onSceneChanged(name, status)
    }

    override fun onReferenceSpaceChanged(referenceSpaceType: Int, poseValid: Boolean) {
        // LOCAL space recentred: every quad is placed in it, so the scene follows without our help.
        XrLog.i(COMPONENT, "recenter", "space" to referenceSpaceType, "poseValid" to poseValid)
    }

    override fun onUserPresenceChanged(present: Boolean) {
        XrLog.i(COMPONENT, "user presence", "present" to present)
    }

    override fun onSessionRecreated(attempt: Int, xrResultCode: Int) {
        XrLog.w(COMPONENT, "session recreated", "attempt" to attempt, "result" to xrResultCode)
    }

    override fun onStateChanged(state: XrSessionState) {
        XrLog.d(COMPONENT, "session state", "state" to state)
        if (state.isVisible) theater?.start()
    }

    override fun onRefreshRateRequested(hz: Float, xrResultCode: Int) {
        if (theater != null) XrLog.i(COMPONENT, "refresh rate requested", "hz" to hz, "result" to xrResultCode)
    }

    override fun onRefreshRateChanged(fromHz: Float, toHz: Float) {
        if (theater != null) XrLog.i(COMPONENT, "refresh rate changed", "fromHz" to fromHz, "currentHz" to toHz)
    }

    override fun onSessionEnded(xrResultCode: Int, reason: String) {
        XrLog.i(COMPONENT, "session ended; finishing", "result" to xrResultCode, "reason" to reason)
        if (!isFinishing) finish()
    }

    override fun onDestroy() {
        XrLog.i(COMPONENT, "onDestroy", "finishing" to isFinishing)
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
    }
}

package com.nuvio.tv.xr

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrSessionState

/**
 * Immersive (OpenXR) activity of NuvioXR. Declared in src/xr/AndroidManifest.xml with the immersive categories for
 * Meta Quest / Khronos and the Android XR full-space start mode; runs in its own task so MainActivity (the 2D panel)
 * stays alive behind it.
 *
 * P0.2 skeleton: hosts the minimal session from :xr-runtime (black frames) and finishes when the session ends.
 * Later tasks add the screen rig, video texture, controls panel and the player handoff (ARCHITECTURE.md §2–§4).
 */
class XrPlayerActivity : ComponentActivity(), XrImmersiveSession.Listener {

    private var session: XrImmersiveSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        XrLog.i(COMPONENT, "onCreate", "task" to taskId)
        if (intent?.action == ACTION_EXIT_IMMERSIVE) {
            finish()  // exit request while not running: nothing to do
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                XrLog.i(COMPONENT, "back pressed; requesting session exit")
                session?.requestExit() ?: finish()
            }
        })

        val newSession = XrImmersiveSession(this)
        if (!newSession.start(this)) {
            XrLog.w(COMPONENT, "OpenXR session unavailable on this device; finishing")
            finish()
            return
        }
        session = newSession
    }

    /** `adb shell am start -n <appId>/com.nuvio.tv.xr.XrPlayerActivity -a com.nuvio.xr.action.EXIT_IMMERSIVE` ends
     *  the session cleanly (singleTask delivers it here); used by tests and, later, by the 2D handoff. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        XrLog.i(COMPONENT, "onNewIntent", "action" to intent.action)
        if (intent.action == ACTION_EXIT_IMMERSIVE) session?.requestExit() ?: finish()
    }

    override fun onResume() {
        super.onResume()
        XrLog.i(COMPONENT, "onResume")
    }

    override fun onPause() {
        XrLog.i(COMPONENT, "onPause")
        super.onPause()
    }

    override fun onStateChanged(state: XrSessionState) {
        XrLog.d(COMPONENT, "session state", "state" to state)
    }

    override fun onSessionEnded(xrResultCode: Int, reason: String) {
        XrLog.i(COMPONENT, "session ended; finishing", "result" to xrResultCode, "reason" to reason)
        if (!isFinishing) finish()
    }

    override fun onDestroy() {
        XrLog.i(COMPONENT, "onDestroy", "finishing" to isFinishing)
        session?.close()
        session = null
        super.onDestroy()
    }

    companion object {
        /** Intent action that makes a running XrPlayerActivity end its session and finish. */
        const val ACTION_EXIT_IMMERSIVE = "com.nuvio.xr.action.EXIT_IMMERSIVE"
        private const val COMPONENT = "XrPlayerActivity"
    }
}

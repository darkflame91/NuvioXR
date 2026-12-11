package com.nuvio.xr.runtime

import android.app.Activity
import android.os.Handler
import android.os.Looper

/**
 * Minimal OpenXR session owned by an immersive activity: creates the instance, HMD system, GLES context, session
 * and swapchains on its own render thread and submits black frames until the runtime or [requestExit] ends it.
 *
 * Usage from the activity: [start] in onCreate, [close] in onDestroy. When the runtime ends the session
 * (user quits from the system menu, EXITING, LOSS_PENDING, errors) [Listener.onSessionEnded] fires on the main
 * thread; the activity should then finish(). P2.1 grows this into the render core.
 */
class XrImmersiveSession(private val listener: Listener) {

    interface Listener {
        /** Main thread. */
        fun onStateChanged(state: XrSessionState) {}

        /** Main thread, once. [xrResultCode] is the last failing XrResult (0 when the session ended normally). */
        fun onSessionEnded(xrResultCode: Int, reason: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var handle = 0L
    @Volatile var state: XrSessionState = XrSessionState.UNKNOWN
        private set

    val isStarted: Boolean get() = handle != 0L

    /** Starts the session thread. Returns false if native code or the session could not be created. */
    fun start(activity: Activity): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) { "start() must run on the main thread" }
        if (handle != 0L) return true
        if (!XrRuntime.loadNative()) return false
        // Registers this session so diagnostics never create a second XrInstance meanwhile (Quest: one per process).
        // Waits for a running capability probe to finish first (bounded: the probe takes well under a second).
        XrRuntime.immersiveSessionStarting()
        val newHandle = XrNative.nativeCreateSession(activity, this)
        if (newHandle == 0L) {
            XrRuntime.immersiveSessionClosed()
            XrLog.e(COMPONENT, "native session creation failed")
            return false
        }
        if (!XrNative.nativeStartSession(newHandle)) {
            XrNative.nativeDestroySession(newHandle)
            XrRuntime.immersiveSessionClosed()
            XrLog.e(COMPONENT, "render thread failed to start")
            return false
        }
        handle = newHandle
        XrLog.i(COMPONENT, "started")
        return true
    }

    /** Asks the runtime to end the session (asynchronous; [Listener.onSessionEnded] follows). */
    fun requestExit() {
        if (handle != 0L) XrNative.nativeRequestExit(handle)
    }

    /** Ends the session if needed and waits (bounded, ~3 s worst case) for teardown. Main thread, idempotent. */
    fun close() {
        val current = handle
        if (current == 0L) return
        handle = 0L
        XrNative.nativeDestroySession(current)
        XrRuntime.immersiveSessionClosed()
        XrLog.i(COMPONENT, "closed")
    }

    // Called by native code on the render thread.
    @Suppress("unused")
    private fun onNativeStateChanged(nativeState: Int) {
        val newState = XrSessionState.fromNative(nativeState)
        state = newState
        XrLog.i(COMPONENT, "state", "state" to newState)
        mainHandler.post { listener.onStateChanged(newState) }
    }

    // Called by native code on the render thread, once, before teardown.
    @Suppress("unused")
    private fun onNativeSessionEnded(xrResultCode: Int, reason: String) {
        XrLog.i(COMPONENT, "ended", "result" to xrResultCode, "reason" to reason)
        mainHandler.post { listener.onSessionEnded(xrResultCode, reason) }
    }

    private companion object {
        const val COMPONENT = "session"
    }
}

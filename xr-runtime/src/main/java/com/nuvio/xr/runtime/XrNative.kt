package com.nuvio.xr.runtime

import android.app.Activity
import android.content.Context

/** JNI entry points of `libnuvio_xr.so`. Only call after [XrRuntime.loadNative] returned true. */
internal object XrNative {
    @JvmStatic external fun nativeProbe(context: Context): Array<String?>

    /** OpenXR capability report as UTF-8 JSON (fields: xr_capabilities.cpp). Creates and destroys its own instance. */
    @JvmStatic external fun nativeCollectCapabilities(context: Context, withSession: Boolean): ByteArray?

    /** Returns a native handle (0 on failure). [target] receives onNativeStateChanged/onNativeSessionEnded. */
    @JvmStatic external fun nativeCreateSession(activity: Activity, target: XrImmersiveSession): Long

    @JvmStatic external fun nativeStartSession(handle: Long): Boolean

    @JvmStatic external fun nativeRequestExit(handle: Long)

    /** Blocks until the render thread finished, then frees the handle. Never call from a session callback. */
    @JvmStatic external fun nativeDestroySession(handle: Long)
}

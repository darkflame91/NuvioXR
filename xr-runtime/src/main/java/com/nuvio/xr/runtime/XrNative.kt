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

    // P0.6: scene, textures, display, timing (see XrImmersiveSession).
    @JvmStatic external fun nativeSetQuad(
        handle: Long, id: Int, content: Int, textureId: Int, zOrder: Int, visible: Boolean, params: FloatArray,
        contentWidth: Int, contentHeight: Int, layerFilter: Int,
    )

    @JvmStatic external fun nativeRemoveQuad(handle: Long, id: Int)

    @JvmStatic external fun nativeCreateExternalTexture(handle: Long, id: Int)

    /** Render thread only. */
    @JvmStatic external fun nativeSetExternalTextureFrame(handle: Long, id: Int, transform: FloatArray, timestampNs: Long)

    @JvmStatic external fun nativeRequestRefreshRate(handle: Long, hz: Float)

    /** [current, supported...]; empty without XR_FB_display_refresh_rate. */
    @JvmStatic external fun nativeGetRefreshRates(handle: Long): FloatArray?

    @JvmStatic external fun nativeSetPassthrough(handle: Long, enabled: Boolean)

    @JvmStatic external fun nativeGetFeatures(handle: Long): Int

    /** 5 longs per sample: displayTimeNs, periodNs, cpuNs, waitNs, layers. */
    @JvmStatic external fun nativeDrainFrameSamples(handle: Long): LongArray?

    // P2.0: compositor-layer path.
    @JvmStatic external fun nativeSetRenderPath(handle: Long, path: Int)

    /** [XrLayerStats.FLOATS_PER_LAYER] floats per layer (layout: XrLayerStats.fromNative). */
    @JvmStatic external fun nativeGetLayerStats(handle: Long): FloatArray?
}

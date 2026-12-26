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

    /**
     * P2.1: never blocks. Requests exit and hands the session to its render thread, which tears down, calls
     * [XrImmersiveSession.onNativeReleased] and frees the handle (here and now if the thread already finished). The
     * handle is invalid afterwards. Never call from a session callback.
     */
    @JvmStatic external fun nativeReleaseSession(handle: Long)

    // P0.6: scene, textures, display, timing (see XrImmersiveSession).
    @JvmStatic external fun nativeSetQuad(
        handle: Long, id: Int, content: Int, textureId: Int, zOrder: Int, visible: Boolean, params: FloatArray,
        contentWidth: Int, contentHeight: Int, layerFilter: Int,
    )

    @JvmStatic external fun nativeRemoveQuad(handle: Long, id: Int)

    @JvmStatic external fun nativeCreateExternalTexture(handle: Long, id: Int)

    /** Render thread only. */
    /** eye (P4.3): -1 untagged, 0 left, 1 right. */
    @JvmStatic external fun nativeSetExternalTextureFrame(handle: Long, id: Int, transform: FloatArray, timestampNs: Long, eye: Int)
    /** P4.3: copy the eye texture [id] holds now into its frame-sequential swapchains (render thread, in onNativeFrame). */
    @JvmStatic external fun nativeFlushExternalTextureEye(handle: Long, id: Int)

    /** Render thread only (P2.2): ColorMath.uniforms for texture [id]. */
    @JvmStatic external fun nativeSetExternalTextureColor(handle: Long, id: Int, params: FloatArray)

    /** P3.5: nearness map (width × height bytes, row 0 = picture bottom) of texture [id]; null = remove. Any thread. */
    @JvmStatic external fun nativeSetExternalTextureDepth(handle: Long, id: Int, width: Int, height: Int, nearness: ByteArray?)

    /** HF10: see [XrRuntime.keepQueuedFrames]. */
    @JvmStatic external fun nativeSetDequeueTimeout(surface: android.view.Surface, timeoutNs: Long): Boolean

    /** P2.2 YUV diagnostic samples (6 floats per point), empty if none yet. */
    @JvmStatic external fun nativeGetYuvSamples(handle: Long, id: Int): FloatArray?

    /** P3.5b ZD-3a: one-shot request for a [width] × [height] RGBA capture of texture [id]'s next frame. Any thread. */
    @JvmStatic external fun nativeRequestDepthCapture(handle: Long, id: Int, width: Int, height: Int, restart: Boolean)

    /** P3.5b: copies the newest capture (rows top-down, RGBA) into [out] if newer than [lastSeq]; its sequence or 0. */
    @JvmStatic external fun nativeTakeDepthCapture(handle: Long, id: Int, lastSeq: Long, out: ByteArray): Long

    /** P2.2 XR_FB_color_space source colour space (XrColorSpaceFB value, -1 = runtime default). */
    @JvmStatic external fun nativeSetColorSpace(handle: Long, colorSpace: Int)

    @JvmStatic external fun nativeRequestRefreshRate(handle: Long, hz: Float)

    /** [current, supported...]; empty without XR_FB_display_refresh_rate. */
    @JvmStatic external fun nativeGetRefreshRates(handle: Long): FloatArray?

    @JvmStatic external fun nativeSetPassthrough(handle: Long, enabled: Boolean)

    /** P7.1 (D98) surroundings: folder in assets/env, empty = none. */
    @JvmStatic external fun nativeSetScene(handle: Long, name: String)

    /** Layout: [SceneState.toFloats]. */
    @JvmStatic external fun nativeSetSceneState(handle: Long, values: FloatArray)

    /** Debug tuning: MSAA samples, scale of the recommended resolution, foveation level. */
    @JvmStatic external fun nativeSetSceneQuality(handle: Long, samples: Int, scale: Float, foveation: Int)

    @JvmStatic external fun nativeGetFeatures(handle: Long): Int

    /** [com.nuvio.xr.runtime.diag.FrameStatsAggregator.LONGS_PER_SAMPLE] longs per sample (layout: fromNative). */
    @JvmStatic external fun nativeDrainFrameSamples(handle: Long): LongArray?

    // HF20: XR_META_performance_metrics for the stats overlay (XrPerfMetrics); the native object outlives the session.
    @JvmStatic external fun nativePerfOpen(handle: Long): Long

    @JvmStatic external fun nativePerfClose(perf: Long)

    @JvmStatic external fun nativePerfSetEnabled(perf: Long, enabled: Boolean): Int

    /** [XrPerfMetrics.Counter] values, NaN where unavailable; false while not enabled. */
    @JvmStatic external fun nativePerfQuery(perf: Long, out: FloatArray): Boolean

    // P2.0: compositor-layer path.
    @JvmStatic external fun nativeSetRenderPath(handle: Long, path: Int)

    /** P2.0a: transparent border around each layer's content (smooth quad edges). */
    @JvmStatic external fun nativeSetEdgeAa(handle: Long, enabled: Boolean)

    /** [XrLayerStats.FLOATS_PER_LAYER] floats per layer (layout: XrLayerStats.fromNative). */
    @JvmStatic external fun nativeGetLayerStats(handle: Long): FloatArray?

    // P2.1: render core.
    @JvmStatic external fun nativeSetMultiview(handle: Long, enabled: Boolean)

    @JvmStatic external fun nativeSetFoveation(handle: Long, level: Int, dynamic: Boolean, verticalOffsetDeg: Float)
    @JvmStatic external fun nativeSetCpuPerfLevel(handle: Long, level: Int)

    /** Render thread only (inside onNativeFrame), after the texture's SurfaceTexture was released. */
    @JvmStatic external fun nativeDeleteExternalTexture(handle: Long, id: Int)

    /** Layout: [XrImmersiveSession.RenderInfo.fromNative]. */
    @JvmStatic external fun nativeGetRenderInfo(handle: Long): IntArray?

    /** Process-wide GL / OpenXR object counts in the order of [XrImmersiveSession.RESOURCE_NAMES]. */
    @JvmStatic external fun nativeGetResourceCounts(): IntArray?
}

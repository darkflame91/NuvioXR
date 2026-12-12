package com.nuvio.xr.runtime

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.nuvio.xr.runtime.diag.FrameSampleData
import com.nuvio.xr.runtime.diag.FrameStatsAggregator
import com.nuvio.xr.runtime.input.ControllerFrame
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * OpenXR session owned by an immersive activity: creates the instance, HMD system, GLES context, session and
 * swapchains on its own render thread and renders until the runtime or [requestExit] ends it. The scene is black (or
 * passthrough) with the [XrQuad]s on top: since P2.0 each content quad is its own OpenXR compositor quad layer
 * ([renderPath], [layerStats]); the P0.6 projection-layer drawing stays selectable for A/B comparison.
 *
 * Usage from the activity: [start] in onCreate, [close] in onDestroy. When the runtime ends the session
 * (user quits from the system menu, EXITING, LOSS_PENDING, errors) [Listener.onSessionEnded] fires on the main
 * thread; the activity should then finish().
 *
 * P0.6 added the scene API ([setQuad]), external textures ([createExternalTexture]: video/UI surfaces), per-frame
 * controller input and texture latches ([frameListener], render thread), refresh-rate control, passthrough and frame
 * timing samples. P2.1 grows this into the render core.
 *
 * Threading: every method is safe from any thread. Calls after [close] are ignored.
 */
class XrImmersiveSession(private val listener: Listener) {

    interface Listener {
        /** Main thread. */
        fun onStateChanged(state: XrSessionState) {}

        /** Main thread, once. [xrResultCode] is the last failing XrResult (0 when the session ended normally). */
        fun onSessionEnded(xrResultCode: Int, reason: String)

        /** Main thread. Result of [requestDisplayRefreshRate] (XrResult code, 0 = accepted). */
        fun onRefreshRateRequested(hz: Float, xrResultCode: Int) {}

        /** Main thread. XR_FB_display_refresh_rate change event. */
        fun onRefreshRateChanged(fromHz: Float, toHz: Float) {}

        /** Main thread. Result of [setPassthrough]. */
        fun onPassthroughChanged(requested: Boolean, enabled: Boolean, xrResultCode: Int) {}

        /** Main thread. Interaction profile paths ("" = none), e.g. /interaction_profiles/oculus/touch_controller. */
        fun onInteractionProfileChanged(left: String, right: String) {}
    }

    /** Called on the render thread for every frame, after textures were latched and before drawing. Keep it short. */
    fun interface FrameListener {
        fun onFrame(frame: XrFrame)
    }

    data class XrFrame(
        val index: Long,
        /** Predicted display time on CLOCK_MONOTONIC (comparable with System.nanoTime()). */
        val predictedDisplayNs: Long,
        val displayPeriodNs: Long,
        val shouldRender: Boolean,
        val focused: Boolean,
        val controllers: ControllerFrame,
        val latches: List<XrExternalTexture.Latch>,
    )

    data class RefreshRates(val currentHz: Float, val supportedHz: List<Float>)

    /** How quads reach the compositor (see [XrQuad]). */
    enum class RenderPath(val nativeValue: Int) {
        /** P2.0 default: one OpenXR quad layer per content quad, cursor/laser in a top projection layer. */
        COMPOSITOR_LAYERS(0),

        /** P0.6: every quad drawn into the projection layer. Kept only for A/B comparison. */
        PROJECTION(1);

        companion object {
            /** Parses `layers` / `projection` (also the enum names); null for anything else. */
            fun parse(value: String?): RenderPath? = when (value?.trim()?.lowercase()) {
                "layers", "layer", "compositor", "compositor_layers" -> COMPOSITOR_LAYERS
                "projection", "proj", "legacy" -> PROJECTION
                else -> null
            }
        }
    }

    /**
     * Render path of the native loop; any thread, takes effect on the next frame (switching to PROJECTION frees the
     * layer swapchains). Kept across [start] (set it before or after).
     */
    @Volatile var renderPath: RenderPath = RenderPath.COMPOSITOR_LAYERS
        set(value) {
            field = value
            withHandle { XrNative.nativeSetRenderPath(it, value.nativeValue) }
        }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var handle = 0L
    @Volatile var state: XrSessionState = XrSessionState.UNKNOWN
        private set

    @Volatile var frameListener: FrameListener? = null

    private val textures = ConcurrentHashMap<Int, XrExternalTexture>()
    private val pendingTextures = ConcurrentHashMap<Int, PendingTexture>()
    private val nextTextureId = AtomicInteger(1)

    private class PendingTexture(val width: Int, val height: Int, val onReady: (XrExternalTexture) -> Unit)

    val isStarted: Boolean get() = synchronized(lock) { handle != 0L }

    /** Starts the session thread. Returns false if native code or the session could not be created. */
    fun start(activity: Activity): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) { "start() must run on the main thread" }
        if (isStarted) return true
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
        // Set before the thread starts so render-thread callbacks can already reach native code.
        synchronized(lock) { handle = newHandle }
        XrNative.nativeSetRenderPath(newHandle, renderPath.nativeValue)
        if (!XrNative.nativeStartSession(newHandle)) {
            synchronized(lock) { handle = 0L }
            XrNative.nativeDestroySession(newHandle)
            XrRuntime.immersiveSessionClosed()
            XrLog.e(COMPONENT, "render thread failed to start")
            return false
        }
        XrLog.i(COMPONENT, "started")
        return true
    }

    /** Asks the runtime to end the session (asynchronous; [Listener.onSessionEnded] follows). */
    fun requestExit() {
        withHandle { XrNative.nativeRequestExit(it) }
    }

    /** Ends the session if needed and waits (bounded, ~3 s worst case) for teardown. Main thread, idempotent. */
    fun close() {
        val current = synchronized(lock) { handle.also { handle = 0L } }
        if (current == 0L) return
        XrNative.nativeDestroySession(current)
        XrRuntime.immersiveSessionClosed()
        XrLog.i(COMPONENT, "closed")
    }

    // --- Scene ---

    fun setQuad(quad: XrQuad) {
        val params = quad.nativeParams()
        withHandle {
            XrNative.nativeSetQuad(
                it, quad.id, quad.content.nativeValue, quad.textureId, quad.zOrder, quad.visible, params,
                quad.contentWidthPx, quad.contentHeightPx, quad.layerFilter.nativeValue,
            )
        }
    }

    fun removeQuad(id: Int) {
        withHandle { XrNative.nativeRemoveQuad(it, id) }
    }

    /**
     * Creates an external texture; [onReady] runs on the main thread with it once the render thread created it (needs
     * a running session loop, i.e. after setup). [width]/[height] set the default buffer size (needed for
     * VirtualDisplay producers; MediaCodec sets its own).
     */
    fun createExternalTexture(width: Int = 0, height: Int = 0, onReady: (XrExternalTexture) -> Unit) {
        val id = nextTextureId.getAndIncrement()
        pendingTextures[id] = PendingTexture(width, height, onReady)
        if (!withHandle { XrNative.nativeCreateExternalTexture(it, id) }) pendingTextures.remove(id)
    }

    // --- Display ---

    /** XR_FB_display_refresh_rate request; result in [Listener.onRefreshRateRequested] / [Listener.onRefreshRateChanged]. */
    fun requestDisplayRefreshRate(hz: Float) {
        withHandle { XrNative.nativeRequestRefreshRate(it, hz) }
    }

    /** Null without XR_FB_display_refresh_rate (or before the session exists). */
    fun displayRefreshRates(): RefreshRates? {
        val values = synchronized(lock) { if (handle != 0L) XrNative.nativeGetRefreshRates(handle) else null }
        if (values == null || values.isEmpty()) return null
        return RefreshRates(values[0], values.drop(1))
    }

    /** XR_FB_passthrough on/off; result in [Listener.onPassthroughChanged]. */
    fun setPassthrough(enabled: Boolean) {
        withHandle { XrNative.nativeSetPassthrough(it, enabled) }
    }

    /**
     * Native feature bits: 1 refresh rate ext, 2 passthrough ext, 4 timespec conversion, 8 controller input,
     * [FEATURE_LAYER_SETTINGS] XR_FB_composition_layer_settings, [FEATURE_COMPOSITOR_LAYERS] layer path ready.
     */
    val features: Int get() = synchronized(lock) { if (handle != 0L) XrNative.nativeGetFeatures(handle) else 0 }

    /**
     * Compositor layers currently shown (swapchain size, mips, copies, texel-to-pixel ratio); empty on the
     * PROJECTION path or before the first frame.
     */
    fun layerStats(): List<XrLayerStats> {
        val raw = synchronized(lock) { if (handle != 0L) XrNative.nativeGetLayerStats(handle) else null }
        return raw?.let(XrLayerStats::fromNative).orEmpty()
    }

    /** Frame timing samples since the previous call (aggregate with [FrameStatsAggregator]). */
    fun drainFrameSamples(): List<FrameSampleData> {
        val raw = synchronized(lock) { if (handle != 0L) XrNative.nativeDrainFrameSamples(handle) else null }
        return raw?.let(FrameStatsAggregator::fromNative).orEmpty()
    }

    /** Runs [block] with the live handle under the lock (so [close] cannot free it meanwhile). False if closed. */
    private inline fun withHandle(block: (Long) -> Unit): Boolean = synchronized(lock) {
        if (handle == 0L) return false
        block(handle)
        true
    }

    // --- Called by native code on the render thread ---

    @Suppress("unused")
    private fun onNativeStateChanged(nativeState: Int) {
        val newState = XrSessionState.fromNative(nativeState)
        state = newState
        XrLog.i(COMPONENT, "state", "state" to newState)
        mainHandler.post { listener.onStateChanged(newState) }
    }

    // Once, before teardown (GL context still current): release SurfaceTextures here.
    @Suppress("unused")
    private fun onNativeSessionEnded(xrResultCode: Int, reason: String) {
        XrLog.i(COMPONENT, "ended", "result" to xrResultCode, "reason" to reason)
        textures.values.forEach { it.release() }
        textures.clear()
        pendingTextures.clear()
        mainHandler.post { listener.onSessionEnded(xrResultCode, reason) }
    }

    @Suppress("unused")
    private fun onNativeFrame(index: Long, displayNs: Long, periodNs: Long, flags: Int, input: FloatArray) {
        val latches = if (textures.isEmpty()) emptyList() else textures.values.mapNotNull { texture ->
            texture.latch(displayNs) { transform, timestamp ->
                withHandle { XrNative.nativeSetExternalTextureFrame(it, texture.id, transform, timestamp) }
            }
        }
        val frameListener = frameListener ?: return
        val frame = XrFrame(
            index = index,
            predictedDisplayNs = displayNs,
            displayPeriodNs = periodNs,
            shouldRender = (flags and 1) != 0,
            focused = (flags and 2) != 0,
            controllers = ControllerFrame.fromArray(input),
            latches = latches,
        )
        try {
            frameListener.onFrame(frame)
        } catch (error: RuntimeException) {
            XrLog.e(COMPONENT, "frame listener failed", throwable = error)
        }
    }

    @Suppress("unused")
    private fun onNativeTextureCreated(id: Int, glName: Int) {
        val pending = pendingTextures.remove(id) ?: return
        val texture = try {
            XrExternalTexture(id, glName, pending.width, pending.height)
        } catch (error: RuntimeException) {
            XrLog.e(COMPONENT, "SurfaceTexture creation failed", "id" to id, throwable = error)
            return
        }
        textures[id] = texture
        XrLog.i(COMPONENT, "external texture ready", "id" to id, "size" to "${pending.width}x${pending.height}")
        mainHandler.post { if (!texture.released) pending.onReady(texture) }
    }

    @Suppress("unused")
    private fun onNativeRefreshRateRequested(hz: Float, result: Int) {
        mainHandler.post { listener.onRefreshRateRequested(hz, result) }
    }

    @Suppress("unused")
    private fun onNativeRefreshRateChanged(fromHz: Float, toHz: Float) {
        XrLog.i(COMPONENT, "refresh rate changed", "from" to fromHz, "to" to toHz)
        mainHandler.post { listener.onRefreshRateChanged(fromHz, toHz) }
    }

    @Suppress("unused")
    private fun onNativePassthroughChanged(requested: Boolean, enabled: Boolean, result: Int) {
        XrLog.i(COMPONENT, "passthrough", "requested" to requested, "enabled" to enabled, "result" to result)
        mainHandler.post { listener.onPassthroughChanged(requested, enabled, result) }
    }

    @Suppress("unused")
    private fun onNativeInteractionProfileChanged(left: String, right: String) {
        XrLog.i(COMPONENT, "interaction profiles", "left" to left, "right" to right)
        mainHandler.post { listener.onInteractionProfileChanged(left, right) }
    }

    companion object {
        /** [features] bit: the runtime has XR_FB_composition_layer_settings (enabled). */
        const val FEATURE_LAYER_SETTINGS = 16

        /** [features] bit: the compositor-layer path is ready (else quads fall back to the projection layer). */
        const val FEATURE_COMPOSITOR_LAYERS = 32

        private const val COMPONENT = "session"
    }
}

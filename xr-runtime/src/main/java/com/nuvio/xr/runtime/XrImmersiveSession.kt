package com.nuvio.xr.runtime

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.nuvio.xr.runtime.color.ColorMath
import com.nuvio.xr.runtime.color.XrColorSpace
import com.nuvio.xr.runtime.color.XrToneMapping
import com.nuvio.xr.runtime.color.YuvConversionCheck
import com.nuvio.xr.runtime.diag.FrameSampleData
import com.nuvio.xr.runtime.diag.FrameStatsAggregator
import com.nuvio.xr.runtime.input.ControllerFrame
import com.nuvio.xr.runtime.input.InteractionProfiles
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * OpenXR session owned by an immersive activity: creates the instance, HMD system, GLES context, session and
 * swapchains on its own render thread and renders until the runtime or [requestExit] ends it. The scene is black (or
 * passthrough) with the [XrQuad]s on top: since P2.0 each content quad is its own OpenXR compositor quad layer
 * ([renderPath], [layerStats]); the P0.6 projection-layer drawing stays selectable for A/B comparison.
 *
 * Usage from the activity: [start] in onCreate, [close] in onDestroy. When the runtime ends the session
 * (user quits from the system menu, EXITING, unrecoverable LOSS_PENDING, errors) [Listener.onSessionEnded] fires on
 * the main thread; the activity should then finish().
 *
 * P0.6 added the scene API ([setQuad]), external textures ([createExternalTexture]: video/UI surfaces), per-frame
 * controller input and texture latches ([frameListener], render thread), refresh-rate control, passthrough and frame
 * timing samples. P2.1 made it the render core: the session lifecycle is decided by [XrSessionLifecycle] (sleep/wake
 * and background pause and resume the same session; LOSS_PENDING recreates it), [close] never blocks (teardown runs
 * on the render thread), multiview eye buffers ([setMultiview]), fixed foveation ([setFoveation]), black/passthrough
 * environment ([setEnvironment]), refresh-rate query/request, and diagnostics ([renderInfo], [lifecycle],
 * [resourceCounts]).
 *
 * Threading: every method is safe from any thread. Calls after [close] are ignored, and no [Listener] or
 * [FrameListener] callback is delivered after it.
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

        /** Main thread. [XrSessionLifecycle.Phase] changed (pause on sleep/background, resume, recovery...). */
        fun onPhaseChanged(phase: XrSessionLifecycle.Phase) {}

        /** Main thread. What surrounds the screen now; [effective] falls back to BLACK if passthrough failed. */
        fun onEnvironmentChanged(requested: XrEnvironment, effective: XrEnvironment, xrResultCode: Int) {}

        /** Main thread, P7.1. A scene set with [setScene] is shown, was freed, or failed (the surroundings are black then). */
        fun onSceneChanged(name: String, status: SceneStatus, gpuBytes: Long) {}

        /** Main thread. A reference space is about to change (recenter); quads follow the LOCAL space by themselves. */
        fun onReferenceSpaceChanged(referenceSpaceType: Int, poseValid: Boolean) {}

        /** Main thread. XR_EXT_user_presence: headset put on / taken off. */
        fun onUserPresenceChanged(present: Boolean) {}

        /** Main thread. After LOSS_PENDING the session was recreated ([xrResultCode] 0) or could not be. */
        fun onSessionRecreated(attempt: Int, xrResultCode: Int) {}

        /** Main thread. Foveation level applied to the eye buffers (or the error). */
        fun onFoveationApplied(level: FoveationLevel, xrResultCode: Int) {}
    }

    /** P7.1, [Listener.onSceneChanged]. */
    enum class SceneStatus { FAILED, OFF, READY }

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

    /** Eye-buffer configuration as built by the native loop (P2.1). */
    data class RenderInfo(
        /** One 2-layer swapchain rendered with GL_OVR_multiview2 (else one swapchain per eye). */
        val multiview: Boolean,
        val eyeWidth: Int,
        val eyeHeight: Int,
        val eyeSwapchains: Int,
        val foveationLevel: FoveationLevel,
        /** XrResult of the last foveation update (0 = none attempted or success). */
        val foveationResult: Int,
        /** Session recreations after LOSS_PENDING / XR_ERROR_SESSION_LOST. */
        val recoveries: Int,
        /** P2.2 XR_FB_color_space: the HMD's native colour space (null = unknown / no extension). */
        val colorSpaceNative: XrColorSpace? = null,
        /** Source colour space set with xrSetColorSpaceFB (null = runtime default, nothing set). */
        val colorSpaceSet: XrColorSpace? = null,
        /** XrResult of that call (0 = success or never called). */
        val colorSpaceResult: Int = 0,
    ) {
        fun toMap(): Map<String, Any?> = linkedMapOf(
            "multiview" to multiview,
            "eyeBuffer" to "${eyeWidth}x$eyeHeight",
            "eyeSwapchains" to eyeSwapchains,
            "foveationLevel" to foveationLevel.name,
            "foveationResult" to foveationResult,
            "recoveries" to recoveries,
            "colorSpaceNative" to colorSpaceNative?.name,
            "colorSpaceSet" to (colorSpaceSet?.name ?: "runtime default"),
            "colorSpaceResult" to colorSpaceResult,
        )

        companion object {
            /** Layout of nuvio_xr_jni.cpp nativeGetRenderInfo. */
            fun fromNative(values: IntArray): RenderInfo? {
                if (values.size < 7) return null
                return RenderInfo(
                    multiview = values[0] != 0,
                    eyeWidth = values[1],
                    eyeHeight = values[2],
                    eyeSwapchains = values[3],
                    foveationLevel = FoveationLevel.fromNative(values[4]),
                    foveationResult = values[5],
                    recoveries = values[6],
                    colorSpaceNative = values.getOrNull(7)?.takeIf { it >= 0 }?.let(XrColorSpace::fromNative),
                    colorSpaceSet = values.getOrNull(8)?.takeIf { it >= 0 }?.let(XrColorSpace::fromNative),
                    colorSpaceResult = values.getOrNull(9) ?: 0,
                )
            }
        }
    }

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
            withHandle {
                XrNative.nativeSetRenderPath(it, value.nativeValue)
                sendFoveation(it)  // the effective level depends on the path
            }
        }

    /**
     * P2.0a edge anti-aliasing of the compositor-layer path: each layer swapchain gets a few transparent texels around
     * its content (the quad layer grows by the same amount, so the content keeps its exact size) and blends by texture
     * alpha, so the compositor filters the quad edge. On by default; off is the A/B switch (`--ez edgeAa false`). Any
     * thread, takes effect on the next frame (the swapchains are recreated). No effect on the projection path.
     */
    @Volatile var edgeAa: Boolean = true
        set(value) {
            field = value
            withHandle { XrNative.nativeSetEdgeAa(it, value) }
        }

    /**
     * P2.2 HDR -> SDR settings for every external texture whose colour is PQ / HLG (SDR textures are unaffected).
     * Any thread; next render frame (paused frames are re-copied).
     */
    @Volatile var toneMapping: XrToneMapping = XrToneMapping.DEFAULT
        set(value) {
            field = value
            textures.values.forEach { it.colorDirty = true }
        }

    /**
     * P2.2 source colour space declared with XR_FB_color_space ([XrColorSpace.DEFAULT]: no call, the runtime's
     * default). Any thread; re-applied after session recreation. Going back to DEFAULT keeps the last explicit value
     * until the session ends. [renderInfo] reports the HMD's native space and the result.
     */
    @Volatile var colorSpace: XrColorSpace = XrColorSpace.DEFAULT
        set(value) {
            field = value
            withHandle { XrNative.nativeSetColorSpace(it, value.nativeValue) }
        }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var handle = 0L
    /** Set by [close]: no listener callbacks after it. */
    @Volatile private var closed = false
    private val released = AtomicBoolean(false)
    @Volatile var state: XrSessionState = XrSessionState.UNKNOWN
        private set

    private val lifecycleModel = XrSessionLifecycle()

    /** Current lifecycle phase (see [XrSessionLifecycle.Phase]). */
    val phase: XrSessionLifecycle.Phase get() = lifecycleModel.currentPhase

    @Volatile private var multiviewEnabled = true
    @Volatile private var cpuPerfLevel: XrPerfLevel? = null

    /** Requested eye-buffer mode ([setMultiview]); [renderInfo] says what is active. */
    val multiview: Boolean get() = multiviewEnabled
    @Volatile var foveation: FoveationConfig = FoveationConfig.OFF
        private set
    @Volatile var environment: XrEnvironment = XrEnvironment.BLACK
        private set

    @Volatile var frameListener: FrameListener? = null

    /** P7.1: the scene folder in assets/env shown now or being loaded; empty = none. */
    @Volatile var scene: String = ""
        private set
    private var sceneQuality: Triple<Int, Float, Int>? = null

    /** P7.1: called on the render thread every frame; visible = drawn for a viewer who is not in a system menu. */
    @Volatile var surroundingsClock: ((displayNs: Long, periodNs: Long, visible: Boolean) -> Unit)? = null

    private val textures = ConcurrentHashMap<Int, XrExternalTexture>()
    private val pendingTextures = ConcurrentHashMap<Int, PendingTexture>()
    /** Textures to free on the render thread at the next frame ([releaseExternalTexture]). */
    private val texturesToDelete = ConcurrentHashMap.newKeySet<Int>()
    /** Render thread: [onNativeIdle] drained since the last frame (log once per stretch). */
    private var idleDraining = false
    private val nextTextureId = AtomicInteger(1)

    private class PendingTexture(val width: Int, val height: Int, val onReady: (XrExternalTexture) -> Unit)

    val isStarted: Boolean get() = synchronized(lock) { handle != 0L }

    /**
     * Starts the session thread. Returns false if native code or the session could not be created, or if this object
     * was already closed (a closed session cannot be restarted: create a new [XrImmersiveSession]).
     */
    fun start(activity: Activity): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) { "start() must run on the main thread" }
        if (isStarted) return true
        if (closed) {
            XrLog.w(COMPONENT, "start() after close(); create a new session")
            return false
        }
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
        // Set before the thread starts so render-thread callbacks can already reach native code. Settings made before
        // start are applied by the render thread once the session objects exist.
        synchronized(lock) { handle = newHandle }
        XrNative.nativeSetRenderPath(newHandle, renderPath.nativeValue)
        XrNative.nativeSetEdgeAa(newHandle, edgeAa)
        if (colorSpace != XrColorSpace.DEFAULT) XrNative.nativeSetColorSpace(newHandle, colorSpace.nativeValue)
        XrNative.nativeSetMultiview(newHandle, multiviewEnabled)
        sendFoveation(newHandle)
        cpuPerfLevel?.let { XrNative.nativeSetCpuPerfLevel(newHandle, it.nativeValue) }
        if (environment == XrEnvironment.PASSTHROUGH) XrNative.nativeSetPassthrough(newHandle, true)
        sceneQuality?.let { (samples, scale, foveation) -> XrNative.nativeSetSceneQuality(newHandle, samples, scale, foveation) }
        if (scene.isNotEmpty()) XrNative.nativeSetScene(newHandle, scene)
        if (!XrNative.nativeStartSession(newHandle)) {
            synchronized(lock) { handle = 0L }
            closed = true
            // No thread: frees the native session right away and calls onNativeReleased (registration released).
            XrNative.nativeReleaseSession(newHandle)
            XrLog.e(COMPONENT, "render thread failed to start")
            return false
        }
        XrLog.i(COMPONENT, "started")
        return true
    }

    /** Asks the runtime to end the session (asynchronous; [Listener.onSessionEnded] follows). */
    fun requestExit() {
        lifecycleModel.onExitRequested()
        withHandle { XrNative.nativeRequestExit(it) }
    }

    /**
     * Ends the session. Never blocks (P2.1): requests exit and hands teardown (session end, swapchains, EGL,
     * XrInstance) to the render thread, which finishes within the native exit timeout (~3 s worst case). A new
     * session may be started right away; its render thread waits for this one's XrInstance to be gone. Producers must
     * have detached from external textures first. No listener callbacks after this. Main thread, idempotent.
     */
    fun close() {
        val current = synchronized(lock) { handle.also { handle = 0L } }
        if (current == 0L) return
        closed = true
        frameListener = null
        lifecycleModel.onExitRequested()
        XrNative.nativeReleaseSession(current)
        XrLog.i(COMPONENT, "closed (teardown continues on the render thread)")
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

    /** P2.12, [XrMovingQuad]: [setQuad] with [params] filled in by the caller, which may use them again. */
    internal fun setMovingQuad(quad: XrQuad, visible: Boolean, params: FloatArray) {
        withHandle {
            XrNative.nativeSetQuad(it, quad.id, quad.content.nativeValue, quad.textureId, quad.zOrder, visible, params,
                quad.contentWidthPx, quad.contentHeightPx, quad.layerFilter.nativeValue)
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

    /**
     * P3.5 2D to 3D: sets (or with null removes) the nearness map of [texture] used by quads with [XrQuad.synthStereo]
     * (`depth.DepthMap`: 0 far … 255 near, row 0 = top; flipped here to the GL bottom-up order). Any thread.
     */
    fun setTextureDepth(texture: XrExternalTexture, map: com.nuvio.xr.runtime.depth.DepthMap?) {
        withHandle {
            if (map == null) {
                XrNative.nativeSetExternalTextureDepth(it, texture.id, 0, 0, null)
            } else {
                XrNative.nativeSetExternalTextureDepth(it, texture.id, map.width, map.height, map.bottomUpBytes())
            }
        }
    }

    /**
     * P3.5b ZD-3a: asks for one [width] × [height] RGBA (sRGB-encoded) copy of the next new frame of [texture] that a
     * synthesising screen quad shows ([XrQuad.synthStereo]); fetched with [takeDepthCapture]. [restart] = the first
     * request of a depth worker or model: pictures captured before are forgotten, and the frame on the screen counts as
     * new (a paused film shows no other). Any thread.
     */
    fun requestDepthCapture(texture: XrExternalTexture, width: Int, height: Int, restart: Boolean = false) {
        withHandle { XrNative.nativeRequestDepthCapture(it, texture.id, width, height, restart) }
    }

    /**
     * P3.5b: copies the newest finished capture of [texture] (rows top-down, 4 bytes per pixel, [out] sized for the
     * requested size) when it is newer than [lastSeq]. Returns its sequence (> 0), or 0. Any thread.
     */
    fun takeDepthCapture(texture: XrExternalTexture, lastSeq: Long, out: ByteArray): Long {
        var seq = 0L
        withHandle { seq = XrNative.nativeTakeDepthCapture(it, texture.id, lastSeq, out) }
        return seq
    }

    /**
     * Frees an external texture before the session ends (P2.1): its SurfaceTexture and GL texture are released on the
     * render thread at the next frame callback (or at session end, whichever comes first). The producer must have
     * detached; quads still pointing at it show the "no frame" dark grey until they are changed or removed.
     */
    fun releaseExternalTexture(texture: XrExternalTexture) {
        if (textures.containsKey(texture.id)) texturesToDelete.add(texture.id)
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

    /** XR_FB_passthrough on/off; result in [Listener.onPassthroughChanged] and [Listener.onEnvironmentChanged]. */
    fun setPassthrough(enabled: Boolean) {
        setEnvironment(if (enabled) XrEnvironment.PASSTHROUGH else XrEnvironment.BLACK)
    }

    /**
     * Black (default) or passthrough (XR_FB_passthrough, bottom layer). Falls back to black if passthrough is
     * unavailable or fails; the outcome arrives in [Listener.onEnvironmentChanged]. Kept across sleep/wake and session
     * recreation.
     */
    fun setEnvironment(value: XrEnvironment) {
        environment = value
        withHandle { XrNative.nativeSetPassthrough(it, value == XrEnvironment.PASSTHROUGH) }
    }

    /**
     * P7.1 (D98): surroundings drawn below every quad layer; [name] = folder in assets/env, empty = none. Loads in the
     * background and fades; the outcome arrives in [Listener.onSceneChanged]. Kept across sleep/wake and recreation.
     */
    fun setScene(name: String) {
        if (scene == name) return
        scene = name
        withHandle { XrNative.nativeSetScene(it, name) }
    }

    /** Any thread; used from the next frame on. */
    fun setSceneState(state: SceneState) {
        val values = state.toFloats()
        withHandle { XrNative.nativeSetSceneState(it, values) }
    }

    /** Debug tuning of the scene's own buffer: MSAA [samples] (1, 2, 4), [scale] of the recommended size, foveation 0 … 3. */
    fun setSceneQuality(samples: Int, scale: Float, foveation: Int) {
        sceneQuality = Triple(samples, scale, foveation)
        withHandle { XrNative.nativeSetSceneQuality(it, samples, scale, foveation) }
    }

    /**
     * Multiview eye buffers (GL_OVR_multiview2: both eyes in one pass into a 2-layer swapchain). On by default where
     * supported; off (or unsupported) renders each eye separately. Switching recreates the eye swapchains. Kept
     * across [start].
     */
    fun setMultiview(enabled: Boolean) {
        multiviewEnabled = enabled
        withHandle { XrNative.nativeSetMultiview(it, enabled) }
    }

    /**
     * Fixed foveation of the eye buffers (XR_FB_foveation); off by default. Compositor quad layers (video, subtitles,
     * UI) are never foveated; on the PROJECTION path it stays off unless [FoveationConfig.allowOnEyeBufferVideo]
     * ([FoveationPolicy]). Result in [Listener.onFoveationApplied]. Kept across [start].
     */
    fun setFoveation(config: FoveationConfig) {
        foveation = config
        withHandle { sendFoveation(it) }
    }

    private fun sendFoveation(handle: Long) {
        val config = foveation
        val level = FoveationPolicy.effectiveLevel(config, renderPath)
        XrNative.nativeSetFoveation(handle, level.nativeValue, config.dynamic, config.verticalOffsetDeg)
    }

    /**
     * The CPU level the runtime is asked for (XR_EXT_performance_settings; nothing happens without
     * [FEATURE_PERFORMANCE_SETTINGS]). The runtime's own default stays until the first call, and there is no way back to
     * "not asked". Kept across [start].
     */
    fun setCpuPerformanceLevel(level: XrPerfLevel) {
        cpuPerfLevel = level
        withHandle { XrNative.nativeSetCpuPerfLevel(it, level.nativeValue) }
    }

    /**
     * P2.2 diagnostic: which Y'CbCr conversion the driver's implicit OES sampling applies to [texture]'s frames
     * (sampled at its 30th / 90th / 240th frame on the layer path), or null before the first sample.
     */
    fun yuvConversionCheck(texture: XrExternalTexture): YuvConversionCheck.Result? {
        val raw = synchronized(lock) { if (handle != 0L) XrNative.nativeGetYuvSamples(handle, texture.id) else null }
        if (raw == null || raw.isEmpty()) return null
        return YuvConversionCheck.classify(raw, texture.effectiveColor)
    }

    /** Eye-buffer configuration (multiview, size, foveation, recoveries); null before setup or after [close]. */
    fun renderInfo(): RenderInfo? {
        val raw = synchronized(lock) { if (handle != 0L) XrNative.nativeGetRenderInfo(handle) else null }
        return raw?.let(RenderInfo::fromNative)
    }

    /** Lifecycle counters and transition history (sleep/wake, focus, recoveries). */
    fun lifecycle(): XrSessionLifecycle.Snapshot = lifecycleModel.snapshot()

    /**
     * Native feature bits: 1 refresh rate ext, 2 passthrough ext, 4 timespec conversion, 8 controller input,
     * [FEATURE_LAYER_SETTINGS] XR_FB_composition_layer_settings, [FEATURE_COMPOSITOR_LAYERS] layer path ready, and
     * P2.1 [FEATURE_MULTIVIEW], [FEATURE_FOVEATION], [FEATURE_EYE_TRACKED_FOVEATION_OFFERED],
     * [FEATURE_RENDER_THREAD_REGISTERED], [FEATURE_USER_PRESENCE], P2.2 [FEATURE_YUV_TARGET], [FEATURE_COLOR_SPACE],
     * P2.3 [FEATURE_CYLINDER_LAYERS], P5.1 [FEATURE_EQUIRECT_LAYERS], [FEATURE_PERFORMANCE_SETTINGS].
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

    /** HF20: the same samples unparsed ([FrameStatsAggregator.LONGS_PER_SAMPLE] longs each), for the stats overlay. */
    fun drainFrameSamplesRaw(): LongArray? =
        synchronized(lock) { if (handle != 0L) XrNative.nativeDrainFrameSamples(handle) else null }

    /** HF20: the runtime's performance counters (off until enabled), or null when the session is closed. */
    fun openPerfMetrics(): XrPerfMetrics? {
        val perf = synchronized(lock) { if (handle != 0L) XrNative.nativePerfOpen(handle) else 0L }
        return if (perf != 0L) XrPerfMetrics(perf) else null
    }

    /** Runs [block] with the live handle under the lock (so [close] cannot free it meanwhile). False if closed. */
    private inline fun withHandle(block: (Long) -> Unit): Boolean = synchronized(lock) {
        if (handle == 0L) return false
        block(handle)
        true
    }

    // --- Called by native code on the render thread ---

    /** Posts [block] to the main thread unless [close] was called (then the activity is going away). */
    private inline fun post(crossinline block: () -> Unit) {
        if (closed) return
        mainHandler.post { if (!closed) block() }
    }

    /** Returns the [XrSessionLifecycle.Action] bits the native loop executes. */
    @Suppress("unused")
    private fun onNativeStateChanged(nativeState: Int, exitRequested: Boolean, canRecreate: Boolean): Int {
        val newState = XrSessionState.fromNative(nativeState)
        val before = lifecycleModel.currentPhase
        val actions = lifecycleModel.onState(newState, System.nanoTime(), exitRequested, canRecreate)
        val phase = lifecycleModel.currentPhase
        state = newState
        XrLog.i(
            COMPONENT, "state", "state" to newState, "phase" to phase,
            "actions" to XrSessionLifecycle.Action.describe(actions),
        )
        post { listener.onStateChanged(newState) }
        if (phase != before) post { listener.onPhaseChanged(phase) }
        return actions
    }

    // Once, before teardown (GL context still current): release SurfaceTextures here.
    @Suppress("unused")
    private fun onNativeSessionEnded(xrResultCode: Int, reason: String) {
        XrLog.i(COMPONENT, "ended", "result" to xrResultCode, "reason" to reason)
        lifecycleModel.onEnded()
        val drained = textures.values.sumOf { it.drainedBuffers }
        if (drained > 0) XrLog.i(COMPONENT, "textures drained while not running", "buffers" to drained)
        textures.values.forEach { it.release() }
        textures.clear()
        pendingTextures.clear()
        texturesToDelete.clear()
        post { listener.onPhaseChanged(XrSessionLifecycle.Phase.ENDED) }
        post { listener.onSessionEnded(xrResultCode, reason) }
    }

    // Last call from native code: the render thread finished teardown (XrInstance destroyed) and the handle is freed.
    @Suppress("unused")
    private fun onNativeReleased() {
        if (!released.compareAndSet(false, true)) return
        XrRuntime.immersiveSessionClosed()
        // Process-wide counts: all zero unless another session of this process is still alive (leak check per session).
        XrLog.i(COMPONENT, "released", "resources" to resourceCounts())
    }

    @Suppress("unused")
    private fun onNativeFrame(index: Long, displayNs: Long, periodNs: Long, flags: Int, input: FloatArray) {
        if (idleDraining) {
            idleDraining = false
            XrLog.i(COMPONENT, "frames again after draining", "drained" to textures.values.sumOf { it.drainedBuffers })
        }
        if (texturesToDelete.isNotEmpty()) deleteReleasedTextures()
        val latches = if (textures.isEmpty()) emptyList() else textures.values.mapNotNull { texture ->
            texture.latch(
                displayNs,
                periodNs,
                flushEye = { withHandle { XrNative.nativeFlushExternalTextureEye(it, texture.id) } },
            ) { transform, timestamp, eye ->
                withHandle { XrNative.nativeSetExternalTextureFrame(it, texture.id, transform, timestamp, eye) }
            }
        }
        // P2.2: colour uniforms of textures whose description or the tone-mapping settings changed (before drawing).
        for (texture in textures.values) {
            if (!texture.colorDirty) continue
            texture.colorDirty = false
            val color = texture.effectiveColor
            withHandle { XrNative.nativeSetExternalTextureColor(it, texture.id, ColorMath.uniforms(color, toneMapping, texture.isVideoSource)) }
            XrLog.i(COMPONENT, "texture colour", "id" to texture.id, "color" to color.describe(),
                "toneMapping" to toneMapping.describe())
        }
        surroundingsClock?.invoke(displayNs, periodNs, (flags and 3) == 3)  // P7.1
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

    /**
     * Render thread, about every 5–50 ms while the session is not running (no frame loop; P2.6c, M2): drains the
     * external textures so their producers (MediaCodec, mpv) do not stall on a full buffer queue. Returns true if any
     * buffer was drained (the native loop then polls faster). Only called while textures exist.
     */
    @Suppress("unused")
    private fun onNativeIdle(): Boolean {
        if (texturesToDelete.isNotEmpty()) deleteReleasedTextures()
        var drained = 0
        for (texture in textures.values) drained += texture.drain()
        if (drained > 0 && !idleDraining) {
            idleDraining = true
            XrLog.i(COMPONENT, "draining textures while not running", "state" to state, "buffers" to drained)
        }
        return drained > 0
    }

    /** Render thread. */
    private fun deleteReleasedTextures() {
        val ids = texturesToDelete.toList()
        texturesToDelete.removeAll(ids.toSet())
        for (id in ids) {
            val texture = textures.remove(id) ?: continue
            texture.release()
            withHandle { XrNative.nativeDeleteExternalTexture(it, id) }
            XrLog.i(COMPONENT, "external texture released", "id" to id, "drainedBuffers" to texture.drainedBuffers)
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
        post { if (!texture.released) pending.onReady(texture) }
    }

    @Suppress("unused")
    private fun onNativeRefreshRateRequested(hz: Float, result: Int) {
        post { listener.onRefreshRateRequested(hz, result) }
    }

    @Suppress("unused")
    private fun onNativeRefreshRateChanged(fromHz: Float, toHz: Float) {
        XrLog.i(COMPONENT, "refresh rate changed", "from" to fromHz, "to" to toHz)
        post { listener.onRefreshRateChanged(fromHz, toHz) }
    }

    @Suppress("unused")
    private fun onNativePassthroughChanged(requested: Boolean, enabled: Boolean, result: Int) {
        XrLog.i(COMPONENT, "passthrough", "requested" to requested, "enabled" to enabled, "result" to result)
        // A runtime-side passthrough failure (non-recoverable error) turns the environment black for good.
        if (!enabled && requested && result < 0) environment = XrEnvironment.BLACK
        val requestedEnv = if (requested) XrEnvironment.PASSTHROUGH else XrEnvironment.BLACK
        val effective = XrEnvironment.effective(requestedEnv, enabled)
        post {
            listener.onPassthroughChanged(requested, enabled, result)
            listener.onEnvironmentChanged(requestedEnv, effective, result)
        }
    }

    @Suppress("unused")
    private fun onNativeSceneChanged(name: String, status: Int, gpuBytes: Long) {
        val s = SceneStatus.entries.getOrElse(status + 1) { SceneStatus.FAILED }
        XrLog.i(COMPONENT, "scene", "name" to name, "status" to s, "gpuMB" to gpuBytes / 1_048_576)
        post { listener.onSceneChanged(name, s, gpuBytes) }
    }

    /** Before the instance is created (and for GL extensions, one by one): what of [offered] the session may use (OH4, D130). */
    @Suppress("unused")
    private fun onNativeExtensions(offered: Array<String>): Array<String> {
        val usable = InteractionProfiles.usable(offered.asList(), Build.MANUFACTURER)
        val left = XrMissing.offered(usable)
        if (left.size < usable.size) XrLog.w(COMPONENT, "[missing] hidden for a test", "extensions" to usable - left.toSet())
        return left.toTypedArray()
    }

    /** OH3: the bindings to suggest ([InteractionProfiles.suggestions]). */
    @Suppress("unused")
    private fun onNativeInteractionProfiles(enabled: Array<String>, api11: Boolean): Array<String> =
        InteractionProfiles.suggestions(enabled.asList(), api11).toTypedArray()

    @Suppress("unused")
    private fun onNativeInteractionProfileChanged(left: String, right: String) {
        XrLog.i(COMPONENT, "interaction profiles", "left" to left, "right" to right)
        post { listener.onInteractionProfileChanged(left, right) }
    }

    @Suppress("unused")
    private fun onNativeReferenceSpaceChange(type: Int, changeTimeNs: Long, poseValid: Boolean) {
        lifecycleModel.onReferenceSpaceChange()
        XrLog.i(COMPONENT, "reference space change", "type" to type, "poseValid" to poseValid)
        post { listener.onReferenceSpaceChanged(type, poseValid) }
    }

    @Suppress("unused")
    private fun onNativeUserPresenceChanged(present: Boolean) {
        lifecycleModel.onUserPresence(present)
        XrLog.i(COMPONENT, "user presence", "present" to present)
        post { listener.onUserPresenceChanged(present) }
    }

    @Suppress("unused")
    private fun onNativeSessionRecreated(attempt: Int, result: Int) {
        lifecycleModel.onSessionRecreated(result >= 0)
        if (result >= 0) state = XrSessionState.UNKNOWN
        XrLog.w(COMPONENT, "session recreated", "attempt" to attempt, "result" to result)
        val phase = lifecycleModel.currentPhase
        post {
            listener.onSessionRecreated(attempt, result)
            listener.onPhaseChanged(phase)
        }
    }

    @Suppress("unused")
    private fun onNativeFoveationApplied(level: Int, result: Int) {
        val applied = FoveationLevel.fromNative(level)
        XrLog.i(COMPONENT, "foveation", "level" to applied, "result" to result)
        post { listener.onFoveationApplied(applied, result) }
    }

    companion object {
        /** [features] bit: the runtime has XR_FB_composition_layer_settings (enabled). */
        const val FEATURE_LAYER_SETTINGS = 16

        /** [features] bit: the compositor-layer path is ready (else quads fall back to the projection layer). */
        const val FEATURE_COMPOSITOR_LAYERS = 32

        /** [features] bit: GL_OVR_multiview2 usable (eye buffers are multiview unless [setMultiview] false). */
        const val FEATURE_MULTIVIEW = 64

        /** [features] bit: XR_FB_foveation (+ configuration, swapchain update state) enabled. */
        const val FEATURE_FOVEATION = 128

        /** [features] bit: the runtime offers XR_META_foveation_eye_tracked (detected only, not used). */
        const val FEATURE_EYE_TRACKED_FOVEATION_OFFERED = 256

        /** [features] bit: the render thread is registered with XR_KHR_android_thread_settings. */
        const val FEATURE_RENDER_THREAD_REGISTERED = 512

        /** [features] bit: XR_EXT_user_presence reports headset on/off. */
        const val FEATURE_USER_PRESENCE = 1024

        /** P2.2: GL_EXT_YUV_target copy shader built (HDR frames converted with their own matrix and range). */
        const val FEATURE_YUV_TARGET = 2048

        /** P2.2: XR_FB_color_space ready ([colorSpace] can be set). */
        const val FEATURE_COLOR_SPACE = 4096

        /** [features] bit: XR_KHR_composition_layer_cylinder enabled (P2.3 curved screens as cylinder layers). */
        const val FEATURE_CYLINDER_LAYERS = 8192

        /** [features] bit: XR_KHR_composition_layer_equirect2 enabled (P5.1 VR video around the viewer; else shown flat). */
        const val FEATURE_EQUIRECT_LAYERS = 16384

        /** [features] bit: XR_EXT_performance_settings enabled ([setCpuPerformanceLevel]). */
        const val FEATURE_PERFORMANCE_SETTINGS = 32768

        /** Names of [resourceCounts], in native order (resource_counters.h). */
        val RESOURCE_NAMES = listOf(
            "glTextures", "glFramebuffers", "glPrograms", "glBuffers", "glVertexArrays",
            "xrSwapchains", "xrSpaces", "xrSessions", "xrInstances",
        )

        /**
         * Process-wide counts of GL and OpenXR objects the render core created and has not destroyed (leak checks);
         * empty if the native library is not loaded.
         */
        fun resourceCounts(): Map<String, Int> {
            if (!XrRuntime.isNativeLoaded) return emptyMap()
            val raw = XrNative.nativeGetResourceCounts() ?: return emptyMap()
            return RESOURCE_NAMES.zip(raw.toList()).toMap(LinkedHashMap())
        }

        private const val COMPONENT = "session"
    }
}

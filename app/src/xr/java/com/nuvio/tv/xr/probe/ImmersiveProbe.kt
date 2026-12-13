package com.nuvio.tv.xr.probe

import androidx.activity.ComponentActivity
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.XrSessionState
import com.nuvio.xr.runtime.diag.FrameSampleData
import com.nuvio.xr.runtime.diag.ProbeRecorder
import com.nuvio.xr.runtime.diag.ProbeReport
import com.nuvio.xr.runtime.diag.ProbeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.thread

/**
 * A probe that runs inside [com.nuvio.tv.xr.XrPlayerActivity] while its OpenXR session is visible
 * (PROBE-ONLY scaffolding). The activity forwards session callbacks; the probe ends by writing its report.
 */
interface ImmersiveProbe {
    val id: String

    /** Main thread, once the session shows frames (VISIBLE/FOCUSED). */
    fun start()
    fun onSessionState(state: XrSessionState) {}
    fun onRefreshRateRequested(hz: Float, xrResultCode: Int) {}
    fun onRefreshRateChanged(fromHz: Float, toHz: Float) {}
    fun onPassthroughChanged(requested: Boolean, enabled: Boolean, xrResultCode: Int) {}
    fun onInteractionProfileChanged(left: String, right: String) {}
    /**
     * P2.1: lifecycle news from the session and the activity (main thread): `phase` (XrSessionLifecycle.Phase),
     * `environment`, `referenceSpace` (recenter), `userPresence`, `sessionRecreated`, `foveation`, `activity`
     * (onPause/onResume). Recorded as report events by [BaseImmersiveProbe].
     */
    fun onLifecycleEvent(name: String, detail: String) {}
    /** The session ended (any reason). A probe that has not finished records an error and writes its report. */
    fun onSessionEnded(xrResultCode: Int, reason: String) {}
    /** The session never became visible within the activity's timeout. */
    fun onStartTimeout() {}
    fun onActivityDestroyed() {}
}

/** What a probe gets from the immersive activity. [exitImmersive] ends the session (activity finishes after). */
class ProbeHost(
    val activity: ComponentActivity,
    val session: XrImmersiveSession,
    val request: XrProbes.Request,
    /** System.nanoTime() of the activity's onCreate. */
    val createdNs: Long,
    val exitImmersive: () -> Unit,
) {
    val runId: String get() = request.runId
}

/**
 * Base for probes a–d: a coroutine script on the main thread ([run]), a [ProbeRecorder], awaitable session events,
 * and report writing ([finish]) followed by leaving immersive mode.
 */
abstract class BaseImmersiveProbe(
    protected val host: ProbeHost,
    final override val id: String,
    title: String,
) : ImmersiveProbe {

    protected val recorder = ProbeRecorder(id, title, host.runId)
    protected val session: XrImmersiveSession get() = host.session
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var finished = false
    @Volatile private var started = false
    /** Times the session dropped below VISIBLE after the probe started (tracking lost, system dialog, sleep). */
    @Volatile private var interruptions = 0

    protected val rateRequests = Channel<Pair<Float, Int>>(Channel.UNLIMITED)
    protected val rateChanges = Channel<Pair<Float, Float>>(Channel.UNLIMITED)
    protected val passthroughResults = Channel<Triple<Boolean, Boolean, Int>>(Channel.UNLIMITED)
    @Volatile protected var interactionProfiles: Pair<String, String> = "" to ""
    @Volatile protected var lastState: XrSessionState = XrSessionState.UNKNOWN

    /**
     * True (default): the session leaving VISIBLE during the probe invalidates its measurements (FAIL check "session
     * stayed visible"). The soak probe sets false: sleep/wake and focus loss are part of what it tests.
     */
    protected open val interruptionsInvalidate: Boolean = true

    /** Native object counts for the report's `resourcesAtEnd`, taken after they settled (see [settledResourceCounts]). */
    @Volatile private var endResources: Map<String, Int>? = null

    /** The probe's script. Return the one-line summary for the report. */
    protected abstract suspend fun run(): String

    override fun start() {
        started = true
        recorder.event("start", "url=${host.request.url ?: "-"} durationS=${host.request.durationS ?: "-"}")
        recorder.metric("startDelayMs", (System.nanoTime() - host.createdNs) / 1e6)
        val features = session.features
        recorder.metric("render", linkedMapOf(
            "path" to session.renderPath.name,
            "compositorLayersReady" to (features and XrImmersiveSession.FEATURE_COMPOSITOR_LAYERS != 0),
            "compositionLayerSettingsExt" to (features and XrImmersiveSession.FEATURE_LAYER_SETTINGS != 0),
            "layerFilter" to contentFilter.name,
            "edgeAa" to session.edgeAa,
            // P2.2 colour pipeline.
            "toneMapping" to session.toneMapping.describe(),
            "yuvTargetShader" to (features and XrImmersiveSession.FEATURE_YUV_TARGET != 0),
            "colorSpaceExt" to (features and XrImmersiveSession.FEATURE_COLOR_SPACE != 0),
            "colorSpaceRequested" to session.colorSpace.name,
            // P2.1 render core.
            "multiviewSupported" to (features and XrImmersiveSession.FEATURE_MULTIVIEW != 0),
            "foveationSupported" to (features and XrImmersiveSession.FEATURE_FOVEATION != 0),
            "renderThreadRegistered" to (features and XrImmersiveSession.FEATURE_RENDER_THREAD_REGISTERED != 0),
            "userPresenceSupported" to (features and XrImmersiveSession.FEATURE_USER_PRESENCE != 0),
            "foveationRequested" to session.foveation.level.name,
            "environment" to session.environment.name,
            "eyeBuffers" to session.renderInfo()?.toMap(),
        ))
        scope.launch {
            val summary = try {
                run()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                XrLog.e(TAG, "probe crashed", "probe" to id, throwable = error)
                recorder.error("${error.javaClass.simpleName}: ${error.message}")
                recorder.check("probe completed", ProbeStatus.ERROR, "${error.javaClass.simpleName}: ${error.message}")
                "crashed: ${error.javaClass.simpleName}: ${error.message}"
            }
            cleanup()
            endResources = settledResourceCounts()
            finish(summary)
            host.exitImmersive()
        }
    }

    /**
     * Native object counts once they stop changing. Scripts remove quads/textures right before returning, but the
     * render thread only frees the matching swapchains on its next frame(s); reading the counts immediately would
     * report them as leaked. Sampling after removal (rather than before) keeps the removal paths covered; the counts
     * must be unchanged for [SETTLE_STABLE_POLLS] polls (a few frames at any refresh rate), at most [SETTLE_TIMEOUT_MS].
     */
    private suspend fun settledResourceCounts(): Map<String, Int> {
        var last = XrImmersiveSession.resourceCounts()
        var stable = 0
        var waitedMs = 0L
        while (stable < SETTLE_STABLE_POLLS && waitedMs < SETTLE_TIMEOUT_MS) {
            delay(SETTLE_POLL_MS)
            waitedMs += SETTLE_POLL_MS
            val now = XrImmersiveSession.resourceCounts()
            if (now == last) stable++ else {
                stable = 0
                last = now
            }
        }
        if (stable < SETTLE_STABLE_POLLS) recorder.event("resourcesAtEnd", "counts still changing after ${waitedMs}ms")
        return last
    }

    /** Releases players/panels; called once before the report is written (also on early session end). */
    protected open fun cleanup() {}

    override fun onSessionState(state: XrSessionState) {
        if (started && lastState.isVisible && !state.isVisible) {
            interruptions++
            if (interruptionsInvalidate) {
                recorder.error("session left VISIBLE ($state) during the probe: tracking lost / system dialog / sleep?")
            }
        }
        lastState = state
        recorder.event("session", state.name)
    }

    override fun onLifecycleEvent(name: String, detail: String) {
        recorder.event(name, detail)
    }

    override fun onRefreshRateRequested(hz: Float, xrResultCode: Int) {
        rateRequests.trySend(hz to xrResultCode)
    }

    override fun onRefreshRateChanged(fromHz: Float, toHz: Float) {
        recorder.event("refreshRateChanged", "$fromHz -> $toHz")
        rateChanges.trySend(fromHz to toHz)
    }

    override fun onPassthroughChanged(requested: Boolean, enabled: Boolean, xrResultCode: Int) {
        passthroughResults.trySend(Triple(requested, enabled, xrResultCode))
    }

    override fun onInteractionProfileChanged(left: String, right: String) {
        interactionProfiles = left to right
        recorder.event("interactionProfile", "left=${left.ifEmpty { "-" }} right=${right.ifEmpty { "-" }}")
    }

    override fun onSessionEnded(xrResultCode: Int, reason: String) {
        if (!finished) {
            recorder.error("session ended before the probe finished: $reason (XrResult $xrResultCode)")
            recorder.check("probe completed", ProbeStatus.ERROR, "session ended early: $reason")
            scope.cancel()
            cleanup()
            finish("aborted: session ended ($reason)")
        }
        scope.cancel()
    }

    override fun onStartTimeout() {
        recorder.check("session visible", ProbeStatus.ERROR,
            "session never became VISIBLE/FOCUSED (headset off-head without prox_close, or a system dialog?)")
        finish("aborted: session not visible", ProbeStatus.ERROR)
        host.exitImmersive()
    }

    override fun onActivityDestroyed() {
        if (!finished) onSessionEnded(-1, "activity destroyed")
        scope.cancel()
    }

    /** Writes the report (background thread; survives the activity) and logs `[probe] done ...`. Once. */
    protected fun finish(summary: String, status: ProbeStatus? = null) {
        if (finished) return
        finished = true
        recorder.metric("sessionInterruptions", interruptions)
        // P2.1: lifecycle record, eye-buffer setup and native object counts at the end of every probe.
        recorder.metric("lifecycle", session.lifecycle().toMap())
        recorder.metric("eyeBuffers", session.renderInfo()?.toMap())
        recorder.metric("resourcesAtEnd", endResources ?: XrImmersiveSession.resourceCounts())
        if (interruptions > 0 && interruptionsInvalidate) {
            recorder.check("session stayed visible", ProbeStatus.FAIL,
                "$interruptions interruption(s); measurements after it are invalid (see events)")
        }
        val report = recorder.build(XrDiag.timestamp("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"), summary, status)
        writeReport(host.activity.applicationContext, report)
    }

    // --- helpers for scripts ---

    /** Creates an external texture and waits for it (null after [timeoutMs]). */
    protected suspend fun createTexture(width: Int = 0, height: Int = 0, timeoutMs: Long = 3_000): XrExternalTexture? {
        val ready = CompletableDeferred<XrExternalTexture>()
        session.createExternalTexture(width, height) { ready.complete(it) }
        return withTimeoutOrNull(timeoutMs) { ready.await() }
    }

    protected fun drainFrames(): List<FrameSampleData> = session.drainFrameSamples()

    /** Compositor filter for the probe's content quads (`layerFilter` extra, default super-sampling). */
    protected val contentFilter: XrQuad.LayerFilter get() = host.request.contentFilter

    /** Current compositor layers (swapchain, mips, copies, texel-to-pixel ratio) for a report metric. */
    protected fun layerMetrics(): List<Map<String, Any?>> = session.layerStats().map { it.toMap() }

    protected suspend fun <T> Channel<T>.receiveWithin(timeoutMs: Long): T? = withTimeoutOrNull(timeoutMs) { receive() }

    protected fun <T> Channel<T>.clear() {
        while (tryReceive().isSuccess) Unit
    }

    companion object {
        const val TAG = "probe"
        private const val SETTLE_POLL_MS = 100L
        private const val SETTLE_STABLE_POLLS = 3
        private const val SETTLE_TIMEOUT_MS = 2_000L

        /** Writes [report] off the main thread and logs the result line scripts wait for. */
        fun writeReport(context: android.content.Context, report: ProbeReport) {
            thread(name = "NuvioXR-probe-report") {
                val path = runCatching { XrDiag.writeProbeReport(context, report).absolutePath }
                    .onFailure { XrLog.e(TAG, "report write failed", "probe" to report.probe, throwable = it) }
                    .getOrNull()
                XrLog.i(TAG, "done", "probe" to report.probe, "runId" to report.runId, "status" to report.status,
                    "summary" to report.summary, "path" to path)
                XrDiag.flush()
            }
        }
    }
}

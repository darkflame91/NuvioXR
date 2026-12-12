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
            finish(summary)
            host.exitImmersive()
        }
    }

    /** Releases players/panels; called once before the report is written (also on early session end). */
    protected open fun cleanup() {}

    override fun onSessionState(state: XrSessionState) {
        if (started && lastState.isVisible && !state.isVisible) {
            interruptions++
            recorder.error("session left VISIBLE ($state) during the probe: tracking lost / system dialog / sleep?")
        }
        lastState = state
        recorder.event("session", state.name)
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
        if (interruptions > 0) {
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

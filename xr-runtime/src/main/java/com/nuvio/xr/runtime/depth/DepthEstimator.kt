package com.nuvio.xr.runtime.depth

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog

/**
 * P3.5b estimated depth for one video texture (notes:ARCHITECTURE-render-zipdepth ZD-3, ZD-7): a single background
 * worker thread loads ZipDepth (ONNX Runtime C API, [ZipDepthNative]) from the APK asset [modelAsset], then loops
 * capture (render thread, [XrImmersiveSession.requestDepthCapture]) → [SceneCutDetector] (P6.7c) → RGBA to planar RGB
 * → inference → [DepthPostProcess]
 * → [XrImmersiveSession.setTextureDepth], paced by [DepthPacer]. Never touches the render or main thread's time.
 *
 * - The caller sets [fallback] (the ground-plane prior) first; it stays whenever the model or the runtime is missing or
 *   fails (logged once), and comes back while the device is degraded (slow or hot).
 * - Paused video / hidden theater: no new frames, so no capture arrives; the worker just polls slowly (no inference).
 * - [setModel] (P3.5c, any thread) swaps the model live: the worker publishes the prior, frees the engine, loads the new
 *   model (still holding the engine lock, so never two sessions) and goes on; if that fails it reloads the previous
 *   one, and only if both fail it ends (prior depth).
 * - [stop] (toggle off, stereo content, theater closed) ends the worker; no depth map is published after it returns,
 *   and the worker frees the engine on its way out. A new instance waits for the previous one's engine to be destroyed
 *   (one ORT session at a time). Not restartable: make a new instance.
 */
class DepthEstimator(
    context: Context,
    private val session: XrImmersiveSession,
    private val texture: XrExternalTexture,
    private val fallback: DepthMap,
    modelAsset: String,
    private val threads: Int = DEFAULT_THREADS,
) {
    /** The model the worker should run; [setModel] changes it, the worker swaps at its next loop turn. */
    @Volatile private var requestedAsset: String = modelAsset
    private val assets = context.applicationContext.assets
    private val power = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val lock = Any()
    @Volatile private var stopped = false
    private val thread = Thread(::run, "nuvio-zipdepth")

    fun start() {
        thread.start()
    }

    /** Switches to the model at [asset] (an APK asset path); takes effect live, see the class doc. */
    fun setModel(asset: String) {
        requestedAsset = asset
    }

    fun stop() {
        synchronized(lock) { stopped = true }
        thread.interrupt()
    }

    /** Publishes [map] unless stopped (atomic with [stop], so nothing lands after the caller removed the depth). */
    private fun publish(map: DepthMap) = synchronized(lock) {
        if (!stopped) session.setTextureDepth(texture, map)
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        // One ORT session at a time: a worker started by a quick off/on toggle waits here (on its own thread, never
        // the UI or render thread) until the previous worker has destroyed its engine, or until it is stopped itself.
        try {
            ENGINE_LOCK.lockInterruptibly()
        } catch (e: InterruptedException) {
            return
        }
        try {
            runWithEngine()
        } finally {
            ENGINE_LOCK.unlock()
        }
    }

    private fun runWithEngine() {
        if (stopped) return
        var asset = requestedAsset
        var engine = createEngine(asset)
        if (engine == 0L) return
        try {
            while (!stopped) {
                if (!loop(engine, asset)) break
                // A model change was requested: prior depth while the engine is replaced (ENGINE_LOCK stays held).
                val next = requestedAsset
                XrLog.i(COMPONENT, "model swap", "from" to variantFor(asset), "to" to variantFor(next))
                publish(fallback)
                ZipDepthNative.nativeDestroy(engine)
                engine = 0L
                var loaded = createEngine(next)
                if (loaded != 0L) {
                    asset = next
                } else if (!stopped) {
                    XrLog.w(COMPONENT, "model swap failed, reloading", "model" to variantFor(asset))
                    requestedAsset = asset
                    loaded = createEngine(asset)
                }
                if (loaded == 0L) return
                engine = loaded
            }
        } catch (e: InterruptedException) {
            // stop()
        } catch (t: Throwable) {
            XrLog.e(COMPONENT, "inference stopped, prior depth", throwable = t)
            publish(fallback)
        } finally {
            if (engine != 0L) ZipDepthNative.nativeDestroy(engine)
            XrLog.i(COMPONENT, "stopped", "inferences" to inferences)
        }
    }

    /** The engine handle for [asset], or 0 when the model or the runtime is missing, or stopped meanwhile. */
    private fun createEngine(asset: String): Long {
        val started = SystemClock.elapsedRealtime()
        val handle = try {
            // Fails cleanly (UnsatisfiedLinkError) if a build ever drops the sherpa-onnx runtime.
            System.loadLibrary("onnxruntime")
            ZipDepthNative.nativeCreate(assets, asset, threads, xnnpack = true)
        } catch (t: Throwable) {
            XrLog.w(COMPONENT, "onnxruntime unavailable, prior depth", throwable = t)
            0L
        }
        if (handle == 0L) {
            logUnavailableOnce()
            return 0L
        }
        XrLog.i(COMPONENT, "model loaded", "variant" to variantFor(asset), "asset" to asset, "provider" to ZipDepthNative.nativeProvider(handle),
            "threads" to threads, "ms" to (SystemClock.elapsedRealtime() - started))
        if (stopped) {
            ZipDepthNative.nativeDestroy(handle)
            return 0L
        }
        return handle
    }

    private var inferences = 0L

    /** Runs until stopped, failing, or a different model was requested; true = swap to [requestedAsset]. */
    private fun loop(engine: Long, asset: String): Boolean {
        val size = ZipDepthNative.nativeInputSize(engine) ?: return false
        val height = size[0]
        val width = size[1]
        captureWidth = width
        captureHeight = height
        val rgba = ByteArray(width * height * 4)
        val input = FloatArray(3 * width * height)
        val output = FloatArray(width * height)
        val post = DepthPostProcess()
        val cuts = SceneCutDetector(width, height)
        var shown: DepthMap? = null  // the last estimated map, while it is the one on screen
        val pacer = DepthPacer()
        var lastSeq = 0L
        var failures = 0
        var degraded = false
        var windowStart = SystemClock.elapsedRealtime()
        var windowRuns = 0
        var windowCuts = 0
        var windowRunMs = 0f
        var windowTotalMs = 0f
        while (!stopped) {
            if (requestedAsset != asset) return true
            session.requestDepthCapture(texture, width, height)
            val seq = awaitCapture(lastSeq, rgba, asset)
            if (seq <= 0) return true  // model change while waiting (paused video)
            lastSeq = seq
            val t0 = SystemClock.elapsedRealtimeNanos()
            // P6.7c: on a new shot the old depth would warp the wrong picture: hold it weakened until the new map.
            val cut = cuts.isCut(rgba)
            if (cut) {
                windowCuts++
                shown?.let { publish(it.weakened(CUT_HOLD)) }
            }
            DepthTensor.rgbaToPlanarRgb(rgba, width, height, input)
            val runUs = ZipDepthNative.nativeRun(engine, input, output)
            if (runUs < 0) {
                if (++failures >= MAX_FAILURES) {
                    XrLog.w(COMPONENT, "inference failing, prior depth", "failures" to failures)
                    publish(fallback)
                    return false
                }
                continue
            }
            failures = 0
            // BL53 A/B, live: `adb shell setprop log.tag.NuvioDepthOld VERBOSE` = the old edges, `... INFO` = the new.
            val oldEdges = Log.isLoggable(OLD_EDGES_TAG, Log.VERBOSE)
            if (oldEdges != post.oldEdges) XrLog.i(COMPONENT, "[depth3d] edges", "old" to oldEdges)
            post.oldEdges = oldEdges
            val map = post.process(output, width, height, cut)
            val totalMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f
            val runMs = runUs / 1000f
            val thermal = thermalStatus()
            val mode = pacer.record(runMs, thermal)
            if (mode == DepthPacer.Mode.DEGRADED) {
                if (!degraded) {
                    XrLog.w(COMPONENT, "[depth3d] degraded, prior depth", "meanMs" to pacer.meanMs,
                        "thermal" to thermal)
                }
                degraded = true
                publish(fallback)
                shown = null
                post.reset()
                cuts.reset()
                pacer.reset()
                Thread.sleep(pacer.cooldownMs)
                continue
            }
            if (degraded) XrLog.i(COMPONENT, "[depth3d] recovered", "meanMs" to pacer.meanMs)
            degraded = false
            publish(map)
            shown = map
            inferences++
            windowRuns++
            windowRunMs += runMs
            windowTotalMs += totalMs
            val now = SystemClock.elapsedRealtime()
            if (now - windowStart >= STATS_INTERVAL_MS) {
                XrLog.i(COMPONENT, "[depth3d] rate",
                    "hz" to "%.1f".format(windowRuns * 1000f / (now - windowStart)),
                    "inferMs" to "%.0f".format(windowRunMs / windowRuns),
                    "totalMs" to "%.0f".format(windowTotalMs / windowRuns),
                    "cuts" to windowCuts, "mode" to mode, "thermal" to thermal, "size" to "${width}x$height")
                windowStart = now
                windowRuns = 0
                windowCuts = 0
                windowRunMs = 0f
                windowTotalMs = 0f
            }
            Thread.sleep(pacer.delayMs(runMs, mode))
        }
        return false
    }

    /**
     * Waits for a capture newer than [lastSeq]; polls fast at first, then slowly (paused video, hidden theater).
     * Returns 0 when the requested model is no longer [asset].
     */
    private fun awaitCapture(lastSeq: Long, out: ByteArray, asset: String): Long {
        val started = SystemClock.elapsedRealtime()
        while (true) {
            if (stopped) throw InterruptedException()
            if (requestedAsset != asset) return 0L
            val seq = session.takeDepthCapture(texture, lastSeq, out)
            if (seq > 0) return seq
            val waited = SystemClock.elapsedRealtime() - started
            Thread.sleep(if (waited < FAST_POLL_FOR_MS) FAST_POLL_MS else SLOW_POLL_MS)
            // The request is one-shot and survives a session pause; renew it now and then in case it was dropped.
            if (waited >= FAST_POLL_FOR_MS && (waited / SLOW_POLL_MS) % RENEW_EVERY == 0L) {
                session.requestDepthCapture(texture, captureWidth, captureHeight)
            }
        }
    }

    private var captureWidth = 0
    private var captureHeight = 0

    private fun thermalStatus(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power?.currentThermalStatus ?: 0 else 0

    companion object {
        private const val COMPONENT = "depth3d"
        /** The cores left free for the decoder, audio and the compositor (Quest 2: 3 big cores for apps, D84). */
        const val DEFAULT_THREADS = 2
        private const val MAX_FAILURES = 3
        /** BL53 debug switch: this log tag set to VERBOSE brings the old edge treatment back. */
        private const val OLD_EDGES_TAG = "NuvioDepthOld"
        /** P6.7c: share of the old shot's depth kept while the first map of a new shot is computed. */
        private const val CUT_HOLD = 0.25f
        private const val FAST_POLL_MS = 8L
        private const val FAST_POLL_FOR_MS = 2_000L
        private const val SLOW_POLL_MS = 100L
        private const val RENEW_EVERY = 20L
        private const val STATS_INTERVAL_MS = 10_000L

        /** Held by the worker for the whole life of its engine (see [run]). */
        private val ENGINE_LOCK = java.util.concurrent.locks.ReentrantLock()

        /** Log name of a model asset: `int8` when its file name says so, else `fp32` (P3.5c). */
        fun variantFor(asset: String): String = if (asset.contains("int8", ignoreCase = true)) "int8" else "fp32"

        @Volatile private var unavailableLogged = false

        private fun logUnavailableOnce() {
            if (unavailableLogged) return
            unavailableLogged = true
            XrLog.w(COMPONENT, "ZipDepth unavailable (model or runtime), prior depth kept")
        }
    }
}

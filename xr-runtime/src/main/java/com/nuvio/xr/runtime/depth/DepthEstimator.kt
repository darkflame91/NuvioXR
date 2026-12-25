package com.nuvio.xr.runtime.depth

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog

/**
 * P3.5b estimated depth for one video texture (notes:ARCHITECTURE-render-zipdepth ZD-3, ZD-7): a single background
 * worker thread loads a depth model (ONNX Runtime C API, [ZipDepthNative]) from the APK ([DepthModelSpec]), then loops
 * capture (render thread, [XrImmersiveSession.requestDepthCapture]) → [SceneCutDetector] (P6.7c) → RGBA to planar RGB
 * → inference → [DepthPostProcess]
 * → [XrImmersiveSession.setTextureDepth], paced by [DepthPacer]. Never touches the render or main thread's time.
 *
 * - The caller sets [fallback] (the ground-plane prior) first; it stays whenever the model or the runtime is missing or
 *   fails (logged once), and comes back while the device is degraded (slow or hot).
 * - Paused video / hidden theater: no new frames, so no capture arrives; the worker just polls slowly (no inference).
 * - [setModel] (P3.5c, any thread) swaps the model live: the worker publishes the prior, frees the engine, loads the new
 *   model (still holding the engine lock, so never two sessions) and goes on; if that fails it reloads the previous
 *   one, and only if both fail it ends (prior depth). The models may have different input sizes (BL52): everything that
 *   depends on the size belongs to one [loop].
 * - [stop] (toggle off, stereo content, theater closed) ends the worker; no depth map is published after it returns,
 *   and the worker frees the engine on its way out. A new instance waits for the previous one's engine to be destroyed
 *   (one ORT session at a time). Not restartable: make a new instance.
 * - [stats]: live numbers for the device stats overlay. [DepthTuning.current]: switches for measuring (debug builds).
 */
class DepthEstimator(
    context: Context,
    private val session: XrImmersiveSession,
    private val texture: XrExternalTexture,
    private val fallback: DepthMap,
    model: DepthModelSpec,
) {
    /** The model the worker should run; [setModel] changes it, the worker swaps at its next loop turn. */
    @Volatile private var requested: DepthModelSpec = model
    private val assets = context.applicationContext.assets
    private val power = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val lock = Any()
    @Volatile private var stopped = false
    private val thread = Thread(::run, "nuvio-zipdepth")
    private val live = DepthLiveStats().also { it.set(model.name, DepthLiveStats.State.LOADING, SystemClock.elapsedRealtime()) }

    /** What the worker does now; any thread. */
    fun stats(): DepthLiveStats.Snapshot = live.snapshot(SystemClock.elapsedRealtime())

    fun start() {
        thread.start()
    }

    /** Switches to [model]; takes effect live, see the class doc. */
    fun setModel(model: DepthModelSpec) {
        requested = model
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
        Process.setThreadPriority(DepthTuning.DEFAULT_NICE)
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

    /** A loaded model and the tuning it was loaded with. */
    private class Engine(val handle: Long, val model: DepthModelSpec, val tuning: DepthTuning)

    private fun runWithEngine() {
        if (stopped) return
        var engine: Engine? = createEngine(requested) ?: return failed()
        try {
            while (!stopped) {
                val old = engine ?: return failed()
                if (!loop(old)) break
                // Another model (or tuning) was requested: prior depth while the engine is replaced (ENGINE_LOCK stays held).
                val next = requested
                XrLog.i(COMPONENT, "model swap", "from" to old.model.name, "to" to next.name)
                live.set(next.name, DepthLiveStats.State.LOADING, SystemClock.elapsedRealtime())
                publish(fallback)
                engine = null
                ZipDepthNative.nativeDestroy(old.handle)
                engine = createEngine(next)
                if (engine == null && !stopped) {
                    XrLog.w(COMPONENT, "model swap failed, reloading", "model" to old.model.name)
                    requested = old.model
                    engine = createEngine(old.model)
                }
            }
        } catch (e: InterruptedException) {
            // stop()
        } catch (t: Throwable) {
            XrLog.e(COMPONENT, "inference stopped, prior depth", throwable = t)
            publish(fallback)
            failed()
        } finally {
            engine?.let { ZipDepthNative.nativeDestroy(it.handle) }
            XrLog.i(COMPONENT, "stopped", "inferences" to inferences)
        }
    }

    private fun failed() {
        live.set(requested.name, DepthLiveStats.State.FAILED, SystemClock.elapsedRealtime())
    }

    /** The engine for [model], or null when the model or the runtime is missing, or stopped meanwhile. */
    private fun createEngine(model: DepthModelSpec): Engine? {
        val started = SystemClock.elapsedRealtime()
        val tuning = DepthTuning.current
        val threads = tuning.threads ?: DepthTuning.DEFAULT_THREADS
        val handle = try {
            // Fails cleanly (UnsatisfiedLinkError) if a build ever drops the sherpa-onnx runtime.
            System.loadLibrary("onnxruntime")
            // The pool threads inherit priority and CPUs from this one, so both are set before the session is made.
            Process.setThreadPriority(tuning.nice ?: DepthTuning.DEFAULT_NICE)
            ZipDepthNative.nativeCreate(assets, model.asset, threads, xnnpack = true, tuning.cpuMask ?: 0L, tuning.spin ?: false)
        } catch (t: Throwable) {
            XrLog.w(COMPONENT, "onnxruntime unavailable, prior depth", throwable = t)
            0L
        }
        if (handle == 0L) {
            logUnavailableOnce()
            return null
        }
        XrLog.i(COMPONENT, "model loaded", "variant" to model.name, "asset" to model.asset,
            "provider" to ZipDepthNative.nativeProvider(handle), "threads" to threads,
            "nice" to Process.getThreadPriority(Process.myTid()), "tuning" to if (tuning == DepthTuning.DEFAULT) "default" else tuning,
            "ms" to (SystemClock.elapsedRealtime() - started))
        if (stopped) {
            ZipDepthNative.nativeDestroy(handle)
            return null
        }
        return Engine(handle, model, tuning)
    }

    private fun replaced(engine: Engine): Boolean =
        requested != engine.model || DepthTuning.current.session != engine.tuning.session

    private var inferences = 0L

    /** The last picture the model saw, for a model with another input size while the video is paused. */
    private class Picture(val rgba: ByteArray, val width: Int, val height: Int)

    private var lastPicture: Picture? = null

    /** Runs until stopped, failing, or [replaced] (then true). */
    private fun loop(engine: Engine): Boolean {
        val size = ZipDepthNative.nativeInputSize(engine.handle) ?: return false.also { failed() }
        val height = size[0]
        val width = size[1]
        val name = engine.model.name
        val rgba = ByteArray(width * height * 4)
        val input = FloatArray(3 * width * height)
        val output = FloatArray(width * height)
        val post = DepthPostProcess.forWidth(width)
        val cuts = SceneCutDetector(width, height)
        val otherSize = lastPicture?.takeIf { it.width != width || it.height != height }
        var shown: DepthMap? = null  // the last estimated map, while it is the one on screen
        var tuning = DepthTuning.current
        var pacer = pacer(engine.model, tuning, width * height)
        var captureMs = 0f  // mean time from a request to its picture
        var lastSeq = 0L
        var failures = 0
        var degraded = false
        val window = LogWindow()
        while (!stopped) {
            if (replaced(engine)) return true
            if (DepthTuning.current != tuning) {
                tuning = DepthTuning.current
                pacer = pacer(engine.model, tuning, width * height)
                XrLog.i(COMPONENT, "[depth3d] tuning", "now" to tuning)
            }
            val asked = SystemClock.elapsedRealtimeNanos()
            session.requestDepthCapture(texture, width, height)
            val seq = awaitCapture(lastSeq, rgba, width, height, engine, carried = otherSize.takeIf { lastSeq == 0L && inferences > 0 && shown == null })
            if (seq < 0) return true  // replaced while waiting (paused video)
            lastSeq = seq
            val t0 = SystemClock.elapsedRealtimeNanos()
            val waitedMs = (t0 - asked) / 1e6f
            if (waitedMs < LONG_WAIT_MS) captureMs = if (captureMs == 0f) waitedMs else captureMs + 0.2f * (waitedMs - captureMs)
            lastPicture = Picture(rgba, width, height)
            // P6.7c: on a new shot the old depth would warp the wrong picture: hold it weakened until the new map.
            val cut = cuts.isCut(rgba)
            if (cut) {
                window.cuts++
                shown?.let { publish(it.weakened(CUT_HOLD)) }
            }
            DepthTensor.rgbaToPlanarRgb(rgba, width, height, input)
            val prepMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f
            val runUs = ZipDepthNative.nativeRun(engine.handle, input, output)
            if (runUs < 0) {
                if (++failures >= MAX_FAILURES) {
                    XrLog.w(COMPONENT, "inference failing, prior depth", "failures" to failures)
                    publish(fallback)
                    failed()
                    return false
                }
                continue
            }
            failures = 0
            post.oldEdges = tuning.oldEdges  // BL53 A/B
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
                live.set(name, DepthLiveStats.State.RESTING, SystemClock.elapsedRealtime())
                shown = null
                post.reset()
                cuts.reset()
                pacer.reset()
                rest(engine, pacer.cooldownMs)
                continue
            }
            if (degraded) XrLog.i(COMPONENT, "[depth3d] recovered", "meanMs" to pacer.meanMs)
            degraded = false
            publish(map)
            shown = map
            inferences++
            live.add(runMs, totalMs, mode == DepthPacer.Mode.SLOW, SystemClock.elapsedRealtime())
            window.add(runMs, totalMs, prepMs, waitedMs)
            if (window.due()) {
                window.log(name, mode, thermal, "${width}x$height")
            }
            Thread.sleep(pacer.delayMs(runMs, mode, if (tuning.early != false) captureMs else 0f))
        }
        return false
    }

    private fun pacer(model: DepthModelSpec, tuning: DepthTuning, pixels: Int): DepthPacer =
        DepthPacer.forModel(pixels, tuning.duty ?: model.duty, tuning.maxHz ?: DepthPacer.DEFAULT_MAX_HZ)

    /** The pause of a hot or far too slow device; choosing another model ends it. */
    private fun rest(engine: Engine, ms: Long) {
        val until = SystemClock.elapsedRealtime() + ms
        while (!stopped && !replaced(engine) && SystemClock.elapsedRealtime() < until) Thread.sleep(REST_STEP_MS)
    }

    /**
     * Waits for a capture newer than [lastSeq]; polls fast at first, then slowly (paused video, hidden theater).
     * Returns its number, or -1 when the engine is [replaced]. [carried] = the last picture of the model before: a paused
     * video gives no new one, so that one is used after a moment (0 is returned).
     */
    private fun awaitCapture(lastSeq: Long, out: ByteArray, width: Int, height: Int, engine: Engine, carried: Picture?): Long {
        val started = SystemClock.elapsedRealtime()
        while (true) {
            if (stopped) throw InterruptedException()
            if (replaced(engine)) return -1L
            val seq = session.takeDepthCapture(texture, lastSeq, out)
            if (seq > 0) return seq
            val waited = SystemClock.elapsedRealtime() - started
            if (carried != null && waited >= CARRY_AFTER_MS) {
                DepthTensor.resizeRgba(carried.rgba, carried.width, carried.height, width, height, out)
                return 0L
            }
            Thread.sleep(if (waited < FAST_POLL_FOR_MS) FAST_POLL_MS else SLOW_POLL_MS)
            // The request is one-shot and survives a session pause; renew it now and then in case it was dropped.
            if (waited >= FAST_POLL_FOR_MS && (waited / SLOW_POLL_MS) % RENEW_EVERY == 0L) {
                session.requestDepthCapture(texture, width, height)
            }
        }
    }

    private fun thermalStatus(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power?.currentThermalStatus ?: 0 else 0

    /** Sums of the periodic `[depth3d] rate` line. */
    private class LogWindow {
        var cuts = 0
        private var start = SystemClock.elapsedRealtime()
        private var runs = 0
        private var runMs = 0f
        private var totalMs = 0f
        private var prepMs = 0f
        private var waitMs = 0f

        fun add(run: Float, total: Float, prep: Float, wait: Float) {
            runs++
            runMs += run
            totalMs += total
            prepMs += prep
            waitMs += wait
        }

        fun due(): Boolean = SystemClock.elapsedRealtime() - start >= STATS_INTERVAL_MS

        /** prepMs / postMs: our own work before and after the inference; waitMs: from the request to the picture. */
        fun log(model: String, mode: DepthPacer.Mode, thermal: Int, size: String) {
            val now = SystemClock.elapsedRealtime()
            fun mean(sum: Float) = "%.1f".format(sum / runs)
            XrLog.i(COMPONENT, "[depth3d] rate", "model" to model,
                "hz" to "%.1f".format(runs * 1000f / (now - start)),
                "inferMs" to mean(runMs), "totalMs" to mean(totalMs), "prepMs" to mean(prepMs),
                "postMs" to mean(totalMs - prepMs - runMs), "waitMs" to mean(waitMs),
                "cuts" to cuts, "mode" to mode, "thermal" to thermal, "size" to size)
            start = now
            runs = 0
            cuts = 0
            runMs = 0f
            totalMs = 0f
            prepMs = 0f
            waitMs = 0f
        }
    }

    companion object {
        private const val COMPONENT = "depth3d"
        private const val MAX_FAILURES = 3
        /** P6.7c: share of the old shot's depth kept while the first map of a new shot is computed. */
        private const val CUT_HOLD = 0.25f
        private const val FAST_POLL_MS = 8L
        private const val FAST_POLL_FOR_MS = 2_000L
        private const val SLOW_POLL_MS = 100L
        private const val RENEW_EVERY = 20L
        private const val STATS_INTERVAL_MS = 10_000L
        /** A longer wait for a picture is a pause of the video, not the time a capture takes. */
        private const val LONG_WAIT_MS = 150f
        private const val CARRY_AFTER_MS = 300L
        private const val REST_STEP_MS = 250L

        /** Held by the worker for the whole life of its engine (see [run]). */
        private val ENGINE_LOCK = java.util.concurrent.locks.ReentrantLock()

        @Volatile private var unavailableLogged = false

        private fun logUnavailableOnce() {
            if (unavailableLogged) return
            unavailableLogged = true
            XrLog.w(COMPONENT, "ZipDepth unavailable (model or runtime), prior depth kept")
        }
    }
}

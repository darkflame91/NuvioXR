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
 * - BL52 b: a model for the graphics chip that does not load or run hands over to the processor ([DepthGpu.failed]).
 *   Going over to the graphics chip, the processor goes on until the driver has prepared the model ([preparing]).
 * - BL52 b: while the depth gives way ([share] below 1) the pauses are long; the film is still looked at every [LOOK_MS]
 *   then, so that a cut weakens the old map as soon as at the processor's pace ([pause]).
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
    /**
     * The worker calls it when a model has been loaded. `failed` = the one that was asked for but does not load: the one
     * before (`running`) goes on.
     */
    private val onRunning: (running: DepthModelSpec, failed: DepthModelSpec?) -> Unit = { _, _ -> },
    /** The part of its normal pace that the model may use now ([DepthYield.share]). */
    share: () -> Float = { 1f },
) {
    private val share: () -> Float = { minOf(share(), DepthTuning.current.share ?: 1f) }
    /** The model the worker should run; [setModel] changes it, the worker swaps at its next loop turn. */
    @Volatile private var requested: DepthModelSpec = model
    private val context = context.applicationContext
    private val power = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val lock = Any()
    @Volatile private var stopped = false
    /** Nothing would load or run, so the worker is gone. Guarded by [lock]. */
    private var ended = false
    /** Where the loaded model runs. */
    @Volatile private var running: DepthRuntime = wanted().runtime
    private val thread = Thread(::run, "nuvio-zipdepth")
    private val live = DepthLiveStats().also { it.set(model.name, DepthLiveStats.State.LOADING, SystemClock.elapsedRealtime()) }

    /** What the worker does now; any thread. */
    fun stats(): DepthLiveStats.Snapshot =
        live.snapshot(SystemClock.elapsedRealtime()).copy(runtime = running, gpuFailed = requested != wanted())

    fun start() {
        thread.start()
    }

    /** Switches to [model] live, see the class doc. False = the worker has ended (a failure): make a new instance. */
    fun setModel(model: DepthModelSpec): Boolean = synchronized(lock) {
        requested = model
        !ended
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
    private class Engine(val depth: DepthEngine, val model: DepthModelSpec, val tuning: DepthTuning) {
        fun close() {
            depth.close()
            if (model.runtime == DepthRuntime.GPU) DepthGpu.end(worked = false)
        }
    }

    /** The model to run now: the requested one, or the processor's once the graphics chip failed (BL52 b). */
    private fun wanted(): DepthModelSpec = requested.orProcessor(DepthGpu.failed)

    private fun runWithEngine() {
        if (stopped) return
        val first = createEngine(wanted()) ?: return failed()
        onRunning(first.model, null)
        var engine: Engine? = first
        try {
            while (!stopped) {
                val old = engine ?: return failed()
                if (!loop(old)) break
                // Another model (or tuning) was requested: prior depth while the engine is replaced (ENGINE_LOCK stays held).
                val asked = requested
                val next = asked.orProcessor(DepthGpu.failed)
                XrLog.i(COMPONENT, "model swap", "from" to old.model.name, "to" to next.name)
                live.set(next.name, DepthLiveStats.State.LOADING, SystemClock.elapsedRealtime())
                publish(fallback)
                engine = null
                old.close()
                engine = createEngine(next)
                if (engine == null && !stopped) {
                    XrLog.w(COMPONENT, "model swap failed, reloading", "model" to old.model.name)
                    engine = createEngine(old.model)
                    val kept = synchronized(lock) { (requested == asked).also { if (it) requested = old.model } }  // else the user chose again
                    if (engine != null) onRunning(engine.model, asked.takeIf { kept })
                } else if (engine != null) {
                    onRunning(engine.model, null)
                }
            }
        } catch (e: InterruptedException) {
            // stop()
        } catch (t: Throwable) {
            XrLog.e(COMPONENT, "inference stopped, prior depth", throwable = t)
            publish(fallback)
            failed()
        } finally {
            engine?.close()
            XrLog.i(COMPONENT, "stopped", "inferences" to inferences)
        }
    }

    private fun failed() {
        synchronized(lock) { ended = true }
        live.set(requested.name, DepthLiveStats.State.FAILED, SystemClock.elapsedRealtime())
    }

    /**
     * The engine for [model], or null when the model or the runtime is missing, or stopped meanwhile. When the graphics
     * chip does not run it, the processor's model is loaded instead.
     */
    private fun createEngine(model: DepthModelSpec): Engine? {
        val started = SystemClock.elapsedRealtime()
        val tuning = DepthTuning.current
        val threads = tuning.threads ?: DepthTuning.DEFAULT_THREADS
        if (model.runtime == DepthRuntime.GPU && !awaitPreparation()) return null
        val engine = try {
            // The pool threads inherit priority and CPUs from this one, so both are set before the session is made.
            Process.setThreadPriority(tuning.nice ?: DepthTuning.DEFAULT_NICE)
            when (model.runtime) {
                DepthRuntime.CPU -> OrtDepthEngine.create(context.assets, model.asset, threads, tuning)
                DepthRuntime.GPU -> {
                    DepthGpu.begin()
                    LiteRtDepthEngine.create(context, model, tuning).also { gpuPrepared = true }
                }
            }
        } catch (t: Throwable) {
            XrLog.w(COMPONENT, "depth runtime unavailable", "runtime" to model.runtime, throwable = t)
            null
        }
        if (engine == null) {
            if (model.runtime == DepthRuntime.GPU) DepthGpu.end(worked = false)
            if (stopped) return null
            if (model.runtime == DepthRuntime.GPU && model.processor != null) {
                graphicsFailed("the model does not load")
                return createEngine(model.processor)
            }
            logUnavailableOnce()
            return null
        }
        XrLog.i(COMPONENT, "model loaded", "variant" to model.name, "asset" to model.asset,
            "provider" to engine.provider, "threads" to threads,
            "nice" to Process.getThreadPriority(Process.myTid()), "tuning" to if (tuning == DepthTuning.DEFAULT) "default" else tuning,
            "ms" to (SystemClock.elapsedRealtime() - started))
        val loaded = Engine(engine, model, tuning)
        if (stopped) {
            loaded.close()
            return null
        }
        running = model.runtime
        return loaded
    }

    /** BL52 b: the processor does the work until the app is started again. */
    private fun graphicsFailed(why: String) {
        DepthGpu.failed = true
        XrLog.w(COMPONENT, "[depth3d] graphics chip failed, processor instead", "why" to why)
    }

    private fun replaced(engine: Engine): Boolean =
        (wanted() != engine.model || DepthTuning.current.session != engine.tuning.session) && !preparing(engine)

    /**
     * BL52 b: the first time after an installation the driver needs 2 to 3 s to translate the model for the graphics chip;
     * it keeps the result. So it is loaded once beside [engine], on a thread and context of its own, and closed again;
     * then the change takes a fraction of a second. Worker thread, with the [ENGINE_LOCK].
     */
    private fun preparing(engine: Engine): Boolean {
        val next = wanted()
        if (gpuPrepared || next.runtime != DepthRuntime.GPU || engine.model.runtime == DepthRuntime.GPU) return false
        return (preparation ?: startPreparation(context, next)).isAlive
    }

    /** One worker's preparation outlives it; the next one must not translate beside it. False = stopped meanwhile. */
    private fun awaitPreparation(): Boolean = try {
        preparation?.join()
        true
    } catch (e: InterruptedException) {
        false
    }

    private var inferences = 0L

    /** Runs until stopped, failing, or [replaced] (then true). */
    private fun loop(engine: Engine): Boolean {
        val height = engine.depth.height
        val width = engine.depth.width
        val name = engine.model.name
        val rgba = ByteArray(width * height * 4)
        val output = FloatArray(width * height)
        val post = DepthPostProcess.forWidth(width)
        val cuts = SceneCutDetector(width, height)
        var shown: DepthMap? = null  // the last estimated map, while it is the one on screen
        var tuning = DepthTuning.current
        var pacer = pacer(engine.model, tuning, width * height)
        var captureMs = 0f  // mean time from a request to its picture
        var lastSeq = 0L
        var failures = 0
        var degraded = false
        val window = LogWindow()
        var newShot = false  // a cut was seen in the pause
        val onLook = { picture: ByteArray ->
            if (cuts.isCut(picture)) {
                window.cuts++
                newShot = true
                shown?.let { publish(it.weakened(CUT_HOLD)) }
                shown = null  // once
            }
        }
        while (!stopped) {
            if (replaced(engine)) return true
            if (DepthTuning.current != tuning) {
                tuning = DepthTuning.current
                pacer = pacer(engine.model, tuning, width * height)
                XrLog.i(COMPONENT, "[depth3d] tuning", "now" to tuning)
            }
            val asked = SystemClock.elapsedRealtimeNanos()
            // The first picture must not be one of an earlier worker or model (the film may have moved on since).
            session.requestDepthCapture(texture, width, height, restart = lastSeq == 0L)
            val seq = awaitCapture(lastSeq, rgba, width, height, engine)
            if (seq < 0) return true  // replaced while waiting (paused video)
            lastSeq = seq
            val t0 = SystemClock.elapsedRealtimeNanos()
            val waitedMs = (t0 - asked) / 1e6f
            if (waitedMs < LONG_WAIT_MS) captureMs = if (captureMs == 0f) waitedMs else captureMs + 0.2f * (waitedMs - captureMs)
            // P6.7c: on a new shot the old depth would warp the wrong picture: hold it weakened until the new map.
            onLook(rgba)
            val cut = newShot
            engine.depth.load(rgba)
            val prepMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f
            val runUs = engine.depth.run(output)
            if (runUs < 0) {
                if (++failures >= MAX_FAILURES) {
                    if (engine.model.runtime == DepthRuntime.GPU && engine.model.processor != null) {
                        graphicsFailed("$failures inferences in a row failed")
                        return true
                    }
                    XrLog.w(COMPONENT, "inference failing, prior depth", "failures" to failures)
                    publish(fallback)
                    failed()
                    return false
                }
                continue
            }
            failures = 0
            newShot = false
            if (engine.model.runtime == DepthRuntime.GPU) DepthGpu.end(worked = true)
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
            live.add(runMs, totalMs, mode == DepthPacer.Mode.SLOW || share() < 1f, SystemClock.elapsedRealtime())
            window.add(runMs, totalMs, prepMs, waitedMs)
            if (window.due()) {
                window.log(name, mode, thermal, "${width}x$height")
            }
            val early = if (tuning.early != false) captureMs else 0f
            lastSeq = pause(engine, lastSeq, rgba, onLook) { pacer.delayMs(runMs, mode, early, it) }
        }
        return false
    }

    /**
     * The pause of [delayMs] (of the [share]) after a map; another [share], model or [stop] counts at once. While the depth
     * gives way, new pictures come to [onLook] through [rgba] meanwhile. Returns the number of the last picture.
     */
    private fun pause(engine: Engine, lastSeq: Long, rgba: ByteArray, onLook: (ByteArray) -> Unit, delayMs: (Float) -> Long): Long {
        val started = SystemClock.elapsedRealtime()
        var seq = lastSeq
        var looked = started
        var waiting = false
        while (!stopped && !replaced(engine)) {
            val now = SystemClock.elapsedRealtime()
            val share = share()
            val left = delayMs(share) - (now - started)
            if (left <= 0) break
            if (waiting) {
                val next = session.takeDepthCapture(texture, seq, rgba)
                if (next > 0) {
                    seq = next
                    waiting = false
                    onLook(rgba)
                }
            } else if (share < 1f && now - looked >= LOOK_MS && left > PAUSE_STEP_MS) {
                looked = now
                waiting = true
                session.requestDepthCapture(texture, engine.depth.width, engine.depth.height)
            }
            Thread.sleep(minOf(left, if (waiting) FAST_POLL_MS else PAUSE_STEP_MS))
        }
        return seq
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
     * Returns its number, or -1 when the engine is [replaced].
     */
    private fun awaitCapture(lastSeq: Long, out: ByteArray, width: Int, height: Int, engine: Engine): Long {
        val started = SystemClock.elapsedRealtime()
        while (true) {
            if (stopped) throw InterruptedException()
            if (replaced(engine)) return -1L
            val seq = session.takeDepthCapture(texture, lastSeq, out)
            if (seq > 0) return seq
            val waited = SystemClock.elapsedRealtime() - started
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
        private const val REST_STEP_MS = 250L
        private const val PAUSE_STEP_MS = 50L
        /** As often as the slowest model for the processor sees a picture, and as the cut detection was tuned for. */
        private const val LOOK_MS = 280L

        /** Held by the worker for the whole life of its engine (see [run]). */
        private val ENGINE_LOCK = java.util.concurrent.locks.ReentrantLock()

        /** The driver has the graphics chip's model ready (or it does not load). */
        @Volatile private var gpuPrepared = false

        /** The one that runs or ran in this process; with the [ENGINE_LOCK]. */
        @Volatile private var preparation: Thread? = null

        private fun startPreparation(context: Context, model: DepthModelSpec): Thread = Thread({
            val started = SystemClock.elapsedRealtime()
            Process.setThreadPriority(DepthTuning.DEFAULT_NICE)
            DepthGpu.begin()
            // A failure comes again when the worker loads the model, and is handled there.
            runCatching { LiteRtDepthEngine.create(context, model, DepthTuning.current)?.close() }
            DepthGpu.end(worked = false)
            XrLog.i(COMPONENT, "[depth3d] graphics prepared", "ms" to (SystemClock.elapsedRealtime() - started))
            gpuPrepared = true
        }, "nuvio-depth-prepare").also {
            preparation = it
            it.start()
        }

        @Volatile private var unavailableLogged = false

        private fun logUnavailableOnce() {
            if (unavailableLogged) return
            unavailableLogged = true
            XrLog.w(COMPONENT, "ZipDepth unavailable (model or runtime), prior depth kept")
        }
    }
}

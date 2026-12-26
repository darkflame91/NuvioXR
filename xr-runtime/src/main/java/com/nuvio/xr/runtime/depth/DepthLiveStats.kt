package com.nuvio.xr.runtime.depth

/**
 * BL52: what the depth worker did in the last seconds, for the device stats overlay. Written by the worker, read by the
 * overlay's thread. Pure (the caller gives the time, any monotonic milliseconds); JVM-tested.
 */
class DepthLiveStats {
    enum class State {
        /** The model is being loaded (the estimated-depth picture is not there yet). */
        LOADING,
        RUNNING,
        /** Less often, because the device is warm or the model slow ([DepthPacer.Mode.SLOW]). */
        SLOWED,
        /** Hot or far too slow: a fixed depth for a while ([DepthPacer.Mode.DEGRADED]). */
        RESTING,
        /** No new pictures: paused. */
        WAITING,
        /** The model does not run here; a fixed depth stays. */
        FAILED,
    }

    /** Rate and means over the last [WINDOW_MS]; NaN while nothing was measured. */
    data class Snapshot(
        val model: String,
        val state: State,
        val mapsPerSecond: Float,
        val inferMs: Float,
        val totalMs: Float,
        /** BL52 b: where the model runs. */
        val runtime: DepthRuntime = DepthRuntime.CPU,
        /** The graphics chip was chosen but failed, so the processor does the work. */
        val gpuFailed: Boolean = false,
    )

    private val at = LongArray(SIZE)
    private val infer = FloatArray(SIZE)
    private val total = FloatArray(SIZE)
    private var count = 0  // since the last reset
    private var model = ""
    private var state = State.LOADING
    private var stateAt = 0L

    /** A change to [model] or [state] that is not one more map. Another model starts the measurement over. */
    @Synchronized
    fun set(model: String, state: State, nowMs: Long) {
        if (model != this.model || state == State.LOADING) count = 0
        this.model = model
        this.state = state
        stateAt = nowMs
    }

    /** One map was shown: [inferMs] in the model, [totalMs] from the picture's arrival to the map. */
    @Synchronized
    fun add(inferMs: Float, totalMs: Float, slowed: Boolean, nowMs: Long) {
        val i = count++ % SIZE
        at[i] = nowMs
        infer[i] = inferMs
        total[i] = totalMs
        state = if (slowed) State.SLOWED else State.RUNNING
        stateAt = nowMs
    }

    @Synchronized
    fun snapshot(nowMs: Long): Snapshot {
        var n = 0
        var first = nowMs
        var last = 0L
        var inferSum = 0f
        var totalSum = 0f
        for (i in 0 until minOf(count, SIZE)) {
            if (nowMs - at[i] > WINDOW_MS) continue
            n++
            first = minOf(first, at[i])
            last = maxOf(last, at[i])
            inferSum += infer[i]
            totalSum += total[i]
        }
        val moving = state == State.RUNNING || state == State.SLOWED
        val shown = if (moving && nowMs - stateAt > WAITING_AFTER_MS) State.WAITING else state
        val hz = if (shown == State.WAITING || shown == State.RESTING) 0f
        else if (n < 2 || last <= first) Float.NaN else (n - 1) * 1000f / (last - first)
        return Snapshot(model, shown, hz, if (n == 0) Float.NaN else inferSum / n, if (n == 0) Float.NaN else totalSum / n)
    }

    companion object {
        const val WINDOW_MS = 5_000L
        /** Longer than the slowest pace, so that a slow model does not look paused. */
        const val WAITING_AFTER_MS = 3_000L
        /** More than [WINDOW_MS] at 30 maps a second. */
        private const val SIZE = 160
    }
}

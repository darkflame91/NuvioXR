package com.nuvio.xr.runtime

/**
 * HF20: `XR_META_performance_metrics` counters of the running session ([XrImmersiveSession.openPerfMetrics]). The
 * runtime collects nothing until [setEnabled]. Use from one thread; [query] takes neither the session lock nor
 * anything the render loop holds. Stays valid (without values) after the session ended; [close] it once.
 */
class XrPerfMetrics internal constructor(private var perf: Long) {

    /** Index of each value in [values] (perf_metrics.h kCounterPaths). */
    enum class Counter {
        APP_GPU_MS, COMPOSITOR_GPU_MS, COMPOSITOR_DROPPED_FRAMES,
        DEVICE_CPU_AVERAGE, DEVICE_CPU_WORST, DEVICE_GPU,
    }

    /** Result of the last [query]; NaN = the runtime gave no valid value. Reused. */
    val values = FloatArray(Counter.entries.size) { Float.NaN }

    operator fun get(counter: Counter): Float = values[counter.ordinal]

    /** XrResult (0 = success). */
    fun setEnabled(enabled: Boolean): Int = if (perf != 0L) XrNative.nativePerfSetEnabled(perf, enabled) else -1

    /** Fills [values]; false (all NaN) while the runtime does not collect. */
    fun query(): Boolean = perf != 0L && XrNative.nativePerfQuery(perf, values)

    fun close() {
        if (perf == 0L) return
        XrNative.nativePerfSetEnabled(perf, false)
        XrNative.nativePerfClose(perf)
        perf = 0L
    }
}

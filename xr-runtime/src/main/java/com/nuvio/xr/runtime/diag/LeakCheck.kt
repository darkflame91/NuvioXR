package com.nuvio.xr.runtime.diag

/**
 * Leak verdicts for a long run (P2.1 soak probe `s`): one time series per metric (process memory, threads, file
 * descriptors, GL and OpenXR object counts from `XrImmersiveSession.resourceCounts()`), each judged with
 * [ResourceTrend.evaluate] against a [Limit]. Metrics without a limit are kept (for the report's series) but not
 * judged. Pure and JVM-tested; thread-safe.
 *
 * Default limits are for a static scene after warm-up: the native object counts must not change at all, threads and
 * fds may wobble by a few (binder/pool threads, log rotation), memory may move by a few MB of noise but must not
 * trend upwards (growth over the run and least-squares slope per hour, the latter only once the run is long enough).
 */
class LeakCheck(private val limits: Map<String, Limit> = DEFAULT_LIMITS) {

    data class Limit(val maxGrowth: Double, val maxSlopePerHour: Double? = null)

    private val series = LinkedHashMap<String, MutableList<ResourceTrend.Point>>()

    /** One sample taken [tMs] after the run started; null values (metric unavailable) are skipped. */
    @Synchronized
    fun add(tMs: Long, values: Map<String, Any?>) {
        for ((metric, raw) in values) {
            val value = (raw as? Number)?.toDouble() ?: continue
            if (value.isNaN()) continue
            series.getOrPut(metric) { ArrayList() } += ResourceTrend.Point(tMs, value)
        }
    }

    /** Samples of the longest series. */
    val samples: Int @Synchronized get() = series.values.maxOfOrNull { it.size } ?: 0

    /** Verdicts for every metric that has a limit and samples, in limit order. */
    @Synchronized
    fun verdicts(minSpanForSlopeMs: Long = ResourceTrend.DEFAULT_MIN_SPAN_FOR_SLOPE_MS): List<ResourceTrend.Verdict> =
        limits.mapNotNull { (metric, limit) ->
            val points = series[metric] ?: return@mapNotNull null
            ResourceTrend.evaluate(
                metric, points, maxGrowth = limit.maxGrowth, maxSlopePerHour = limit.maxSlopePerHour,
                minSpanForSlopeMs = minSpanForSlopeMs,
            )
        }

    /** Per metric: the values in sample order (for plotting from the report), and the sample times in seconds. */
    @Synchronized
    fun seriesMap(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        series.values.maxByOrNull { it.size }?.let { longest -> out["tS"] = longest.map { it.tMs / 1000 } }
        for ((metric, points) in series) out[metric] = points.map { round(it.value) }
        return out
    }

    companion object {
        /** Object counts (resource_counters.h): exact. */
        val OBJECT_COUNTS = listOf(
            "glTextures", "glFramebuffers", "glPrograms", "glBuffers", "glVertexArrays",
            "xrSwapchains", "xrSpaces", "xrSessions", "xrInstances",
        )

        val DEFAULT_LIMITS: Map<String, Limit> = LinkedHashMap<String, Limit>().apply {
            for (name in OBJECT_COUNTS) put(name, Limit(maxGrowth = 0.0))
            put("threads", Limit(maxGrowth = 3.0))
            put("fds", Limit(maxGrowth = 8.0))
            // MB. Growth over a 30-minute run; slope per hour = twice that (the same rate).
            put("javaHeapMb", Limit(maxGrowth = 8.0, maxSlopePerHour = 16.0))
            put("nativeHeapMb", Limit(maxGrowth = 8.0, maxSlopePerHour = 16.0))
            put("graphicsMb", Limit(maxGrowth = 8.0, maxSlopePerHour = 16.0))
            put("totalPssMb", Limit(maxGrowth = 24.0, maxSlopePerHour = 48.0))
        }

        /** Verdicts for [metrics] that exist (a metric the platform does not report has none). */
        fun select(verdicts: List<ResourceTrend.Verdict>, metrics: Collection<String>): List<ResourceTrend.Verdict> =
            verdicts.filter { it.metric in metrics }

        /** True if at least one of [metrics] was judged and every judged one passed. */
        fun allOk(verdicts: List<ResourceTrend.Verdict>, metrics: Collection<String>): Boolean =
            select(verdicts, metrics).let { it.isNotEmpty() && it.all(ResourceTrend.Verdict::ok) }

        private fun round(v: Double): Double = Math.round(v * 100.0) / 100.0
    }
}

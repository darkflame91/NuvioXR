package com.nuvio.xr.runtime.diag

import kotlin.math.roundToLong

/** One render-loop frame (native FrameSample). Times in ns. */
data class FrameSampleData(
    val displayTimeNs: Long,
    val periodNs: Long,
    /** xrWaitFrame return → xrEndFrame return. */
    val cpuNs: Long,
    /** Time blocked in xrWaitFrame. */
    val waitNs: Long,
    val layers: Int,
)

/** Summary statistics of a list of values (e.g. milliseconds). */
data class Distribution(
    val count: Int,
    val mean: Double,
    val min: Double,
    val p50: Double,
    val p95: Double,
    val p99: Double,
    val max: Double,
) {
    companion object {
        /** Null for an empty list. Percentiles use the nearest-rank method. */
        fun of(values: Collection<Double>): Distribution? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            fun rank(p: Double): Double = sorted[((p / 100.0) * sorted.size).toInt().coerceIn(0, sorted.size - 1)]
            return Distribution(
                count = sorted.size,
                mean = sorted.sum() / sorted.size,
                min = sorted.first(),
                p50 = rank(50.0),
                p95 = rank(95.0),
                p99 = rank(99.0),
                max = sorted.last(),
            )
        }
    }
}

data class FrameStatsSummary(
    val frames: Int,
    val durationMs: Double,
    /** Median predictedDisplayPeriod. */
    val displayPeriodMs: Double,
    val refreshHz: Double,
    /** Frames submitted per second of display time. */
    val measuredFps: Double,
    val cpuMs: Distribution,
    val waitMs: Distribution,
    /** Display slots skipped between consecutive submitted frames (gap / period − 1, summed). */
    val missedFrames: Long,
    val missedPercent: Double,
    /** Largest single gap in display periods (1 = no miss). */
    val maxGapPeriods: Long,
)

/** Aggregates render-loop samples (pure; JVM unit-tested). */
object FrameStatsAggregator {

    fun fromNative(raw: LongArray): List<FrameSampleData> =
        (0 until raw.size / 5).map { i ->
            val o = i * 5
            FrameSampleData(raw[o], raw[o + 1], raw[o + 2], raw[o + 3], raw[o + 4].toInt())
        }

    fun summarize(samples: List<FrameSampleData>): FrameStatsSummary? {
        if (samples.isEmpty()) return null
        val periods = samples.map { it.periodNs }.filter { it > 0 }.sorted()
        val medianPeriod = if (periods.isEmpty()) 0L else periods[periods.size / 2]
        var missed = 0L
        var maxGap = if (samples.size > 1) 1L else 0L
        for (i in 1 until samples.size) {
            val period = samples[i].periodNs.takeIf { it > 0 } ?: medianPeriod
            if (period <= 0) continue
            val gap = samples[i].displayTimeNs - samples[i - 1].displayTimeNs
            val slots = (gap.toDouble() / period).roundToLong()
            if (slots > 1) missed += slots - 1
            if (slots > maxGap) maxGap = slots
        }
        val spanNs = samples.last().displayTimeNs - samples.first().displayTimeNs
        val durationMs = spanNs / 1e6 + medianPeriod / 1e6
        val measuredFps = if (spanNs > 0) (samples.size - 1) / (spanNs / 1e9) else 0.0
        val expectedSlots = (samples.size - 1) + missed
        return FrameStatsSummary(
            frames = samples.size,
            durationMs = durationMs,
            displayPeriodMs = medianPeriod / 1e6,
            refreshHz = if (medianPeriod > 0) 1e9 / medianPeriod else 0.0,
            measuredFps = measuredFps,
            cpuMs = Distribution.of(samples.map { it.cpuNs / 1e6 })!!,
            waitMs = Distribution.of(samples.map { it.waitNs / 1e6 })!!,
            missedFrames = missed,
            missedPercent = if (expectedSlots > 0) 100.0 * missed / expectedSlots else 0.0,
            maxGapPeriods = maxGap,
        )
    }
}

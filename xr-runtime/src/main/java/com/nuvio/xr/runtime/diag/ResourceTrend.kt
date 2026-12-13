package com.nuvio.xr.runtime.diag

import java.util.Locale
import kotlin.math.abs

/**
 * Leak checks over a long run (P2.1 soak probe): growth of a metric (memory, threads, file descriptors, GL/OpenXR
 * object counts) between the start and the end of a run, and its least-squares slope per hour. Pure, JVM-tested.
 *
 * Growth compares the median of the first [edgeSamples] points with the median of the last ones, so one GC or one
 * transient allocation at either end does not decide the verdict. The slope is only judged once the run spans
 * [minSpanForSlopeMs] (a few MB of noise over two minutes would extrapolate to a large hourly rate).
 */
object ResourceTrend {

    /** One measurement: milliseconds since the run started, value (MB, count, ...). */
    data class Point(val tMs: Long, val value: Double)

    data class Verdict(
        val metric: String,
        val samples: Int,
        val first: Double,
        val last: Double,
        val min: Double,
        val max: Double,
        /** Median of the last points minus median of the first points. */
        val growth: Double,
        /** Least-squares slope per hour; null with fewer than 2 points or no time span. */
        val slopePerHour: Double?,
        val maxGrowth: Double,
        /** Null: the slope is not judged. */
        val maxSlopePerHour: Double?,
        /** False when the run was too short for the slope to count. */
        val slopeJudged: Boolean,
        val ok: Boolean,
    ) {
        fun toMap(): Map<String, Any?> = linkedMapOf(
            "samples" to samples,
            "first" to round(first),
            "last" to round(last),
            "min" to round(min),
            "max" to round(max),
            "growth" to round(growth),
            "slopePerHour" to slopePerHour?.let(::round),
            "maxGrowth" to maxGrowth,
            "maxSlopePerHour" to maxSlopePerHour,
            "slopeJudged" to slopeJudged,
            "ok" to ok,
        )

        fun describe(): String =
            String.format(
                Locale.ROOT, "%s: %s -> %s (growth %s, limit %s%s)", metric, fmt(first), fmt(last), fmt(growth), fmt(maxGrowth),
                when {
                    slopePerHour == null -> ""
                    slopeJudged && maxSlopePerHour != null ->
                        String.format(Locale.ROOT, ", slope %s/h, limit %s/h", fmt(slopePerHour), fmt(maxSlopePerHour))
                    else -> String.format(Locale.ROOT, ", slope %s/h not judged", fmt(slopePerHour))
                },
            )
    }

    const val DEFAULT_MIN_SPAN_FOR_SLOPE_MS = 10 * 60_000L

    /** Least-squares slope of value over time, per hour; null with fewer than 2 points or a zero time span. */
    fun slopePerHour(points: List<Point>): Double? {
        if (points.size < 2) return null
        val n = points.size.toDouble()
        val meanT = points.sumOf { it.tMs.toDouble() } / n
        val meanV = points.sumOf { it.value } / n
        var num = 0.0
        var den = 0.0
        for (p in points) {
            val dt = p.tMs - meanT
            num += dt * (p.value - meanV)
            den += dt * dt
        }
        if (den == 0.0) return null
        return num / den * 3_600_000.0
    }

    fun evaluate(
        metric: String,
        points: List<Point>,
        maxGrowth: Double,
        maxSlopePerHour: Double? = null,
        edgeSamples: Int = 3,
        minSpanForSlopeMs: Long = DEFAULT_MIN_SPAN_FOR_SLOPE_MS,
    ): Verdict? {
        if (points.isEmpty()) return null
        val sorted = points.sortedBy { it.tMs }
        val k = (sorted.size / 2).coerceIn(1, edgeSamples.coerceAtLeast(1))
        val growth = median(sorted.takeLast(k).map { it.value }) - median(sorted.take(k).map { it.value })
        val slope = slopePerHour(sorted)
        val span = sorted.last().tMs - sorted.first().tMs
        val slopeJudged = slope != null && maxSlopePerHour != null && span >= minSpanForSlopeMs
        val ok = growth <= maxGrowth + EPSILON && (!slopeJudged || slope!! <= maxSlopePerHour!! + EPSILON)
        return Verdict(
            metric = metric,
            samples = sorted.size,
            first = sorted.first().value,
            last = sorted.last().value,
            min = sorted.minOf { it.value },
            max = sorted.maxOf { it.value },
            growth = growth,
            slopePerHour = slope,
            maxGrowth = maxGrowth,
            maxSlopePerHour = maxSlopePerHour,
            slopeJudged = slopeJudged,
            ok = ok,
        )
    }

    private const val EPSILON = 1e-9

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
    }

    private fun round(v: Double): Double = Math.round(v * 100.0) / 100.0

    private fun fmt(v: Double): String =
        if (abs(v - Math.rint(v)) < 1e-9) v.toLong().toString() else String.format(Locale.ROOT, "%.2f", v)
}

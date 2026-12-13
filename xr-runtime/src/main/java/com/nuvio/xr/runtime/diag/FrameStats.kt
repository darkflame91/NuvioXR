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
    /** [FLAG_SHOULD_RENDER] | [FLAG_FOCUSED] | [FLAG_DISCARDED] | [FLAG_MULTIVIEW] (P2.1; 0 in older data). */
    val flags: Int = 0,
) {
    val shouldRender: Boolean get() = flags and FLAG_SHOULD_RENDER != 0
    val focused: Boolean get() = flags and FLAG_FOCUSED != 0
    val discarded: Boolean get() = flags and FLAG_DISCARDED != 0
    val multiview: Boolean get() = flags and FLAG_MULTIVIEW != 0

    companion object {
        /** Bits of [flags] (frame_stats.h FrameSample::kFlag*). */
        const val FLAG_SHOULD_RENDER = 1
        const val FLAG_FOCUSED = 2
        const val FLAG_DISCARDED = 4
        const val FLAG_MULTIVIEW = 8
    }
}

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
    /** Largest single gap in display periods (1 = no miss), pauses excluded. */
    val maxGapPeriods: Long,
    /** P2.1 frame-pacing discipline: frames the runtime asked not to render (XrFrameState.shouldRender false). */
    val notRenderedFrames: Int = 0,
    /** xrBeginFrame returned XR_FRAME_DISCARDED (the previous frame never reached xrEndFrame). */
    val discardedFrames: Int = 0,
    /** Predicted display time not after the previous frame's (should never happen with one frame in flight). */
    val displayTimeRegressions: Int = 0,
    /** Frames whose app CPU time (wait return → end return) exceeded the display period. */
    val cpuOverBudgetFrames: Int = 0,
    /** Gaps of at least the pause threshold (session stopped: sleep, background), not counted as missed frames. */
    val pauses: Int = 0,
    val pausedMs: Double = 0.0,
    /** Frame-to-frame intervals measured (pauses and regressions excluded); the basis of [measuredFps]. */
    val intervals: Int = 0,
)

/** Aggregates render-loop samples (pure; JVM unit-tested). */
object FrameStatsAggregator {

    /** Longs per sample in the native array (nuvio_xr_jni.cpp nativeDrainFrameSamples). */
    const val LONGS_PER_SAMPLE = 6

    /** Layout per sample: displayTimeNs, periodNs, cpuNs, waitNs, layers, flags. */
    fun fromNative(raw: LongArray): List<FrameSampleData> =
        (0 until raw.size / LONGS_PER_SAMPLE).map { i ->
            val o = i * LONGS_PER_SAMPLE
            FrameSampleData(raw[o], raw[o + 1], raw[o + 2], raw[o + 3], raw[o + 4].toInt(), raw[o + 5].toInt())
        }

    /**
     * Summary of [samples] in order. [pauseGapNs]: a gap between consecutive display times of at least this long is a
     * pause (the session was stopped, e.g. headset asleep) and is reported in [FrameStatsSummary.pauses] instead of
     * as missed frames, and left out of fps and duration; null (default) counts every gap as missed frames.
     * [previous]: the last sample of the previous batch (drained earlier), so the gap across the drain boundary is
     * measured too; it is not counted as a frame.
     */
    fun summarize(
        samples: List<FrameSampleData>,
        pauseGapNs: Long? = null,
        previous: FrameSampleData? = null,
    ): FrameStatsSummary? {
        if (samples.isEmpty()) return null
        val periods = samples.map { it.periodNs }.filter { it > 0 }.sorted()
        val medianPeriod = if (periods.isEmpty()) 0L else periods[periods.size / 2]
        var missed = 0L
        var maxGap = if (samples.size > 1 || previous != null) 1L else 0L
        var regressions = 0
        var pauses = 0
        var pausedNs = 0L
        for (i in samples.indices) {
            val before = if (i == 0) previous ?: continue else samples[i - 1]
            val gap = samples[i].displayTimeNs - before.displayTimeNs
            if (gap <= 0) {
                regressions++
                continue
            }
            if (pauseGapNs != null && gap >= pauseGapNs) {
                pauses++
                pausedNs += gap
                continue
            }
            val period = samples[i].periodNs.takeIf { it > 0 } ?: medianPeriod
            if (period <= 0) continue
            val slots = (gap.toDouble() / period).roundToLong()
            if (slots > 1) missed += slots - 1
            if (slots > maxGap) maxGap = slots
        }
        val origin = previous?.displayTimeNs?.takeIf { it < samples.first().displayTimeNs }
            ?: samples.first().displayTimeNs
        val spanNs = (samples.last().displayTimeNs - origin - pausedNs).coerceAtLeast(0L)
        val durationMs = spanNs / 1e6 + medianPeriod / 1e6
        val gaps = if (previous != null) samples.size else samples.size - 1
        val intervals = (gaps - pauses - regressions).coerceAtLeast(0)
        val measuredFps = if (spanNs > 0) intervals / (spanNs / 1e9) else 0.0
        val expectedSlots = intervals + missed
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
            notRenderedFrames = samples.count { !it.shouldRender },
            discardedFrames = samples.count { it.discarded },
            displayTimeRegressions = regressions,
            cpuOverBudgetFrames = samples.count { it.periodNs > 0 && it.cpuNs > it.periodNs },
            pauses = pauses,
            pausedMs = pausedNs / 1e6,
            intervals = intervals,
        )
    }
}

/**
 * Frame pacing over a long run, from batches drained one after the other (P2.1 soak probe): each [add] summarizes
 * its batch (with the previous batch's last sample, so no gap is lost at the drain boundary) and folds it into the
 * totals; nothing per frame is kept, so a 30-minute run does not grow the Java heap. Pure, JVM-tested.
 */
class FrameStatsTotals(private val pauseGapNs: Long? = DEFAULT_PAUSE_GAP_NS) {
    var batches = 0; private set
    var frames = 0L; private set
    var intervals = 0L; private set
    var missedFrames = 0L; private set
    var maxGapPeriods = 0L; private set
    var notRenderedFrames = 0L; private set
    var discardedFrames = 0L; private set
    var displayTimeRegressions = 0L; private set
    var cpuOverBudgetFrames = 0L; private set
    var pauses = 0; private set
    var pausedMs = 0.0; private set
    private var spanMs = 0.0
    private val cpuP95s = ArrayList<Double>()
    private var lastRefreshHz = 0.0
    private var last: FrameSampleData? = null

    /** Adds one drained batch; returns its summary (null for an empty batch). */
    fun add(batch: List<FrameSampleData>): FrameStatsSummary? {
        val s = FrameStatsAggregator.summarize(batch, pauseGapNs, last) ?: return null
        last = batch.last()
        batches++
        frames += s.frames
        intervals += s.intervals
        missedFrames += s.missedFrames
        if (s.maxGapPeriods > maxGapPeriods) maxGapPeriods = s.maxGapPeriods
        notRenderedFrames += s.notRenderedFrames
        discardedFrames += s.discardedFrames
        displayTimeRegressions += s.displayTimeRegressions
        cpuOverBudgetFrames += s.cpuOverBudgetFrames
        pauses += s.pauses
        pausedMs += s.pausedMs
        spanMs += s.durationMs - s.displayPeriodMs
        cpuP95s += s.cpuMs.p95
        if (s.refreshHz > 0) lastRefreshHz = s.refreshHz
        return s
    }

    val missedPercent: Double get() = if (intervals + missedFrames > 0) 100.0 * missedFrames / (intervals + missedFrames) else 0.0
    val measuredFps: Double get() = if (spanMs > 0) intervals / (spanMs / 1000.0) else 0.0
    /** Display rate of the last batch that had one. */
    val refreshHz: Double get() = lastRefreshHz

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "batches" to batches,
        "frames" to frames,
        "renderedMinutes" to Math.round(spanMs / 600.0) / 100.0,
        "refreshHz" to lastRefreshHz,
        "measuredFps" to measuredFps,
        "missedFrames" to missedFrames,
        "missedPercent" to missedPercent,
        "maxGapPeriods" to maxGapPeriods,
        "notRenderedFrames" to notRenderedFrames,
        "discardedFrames" to discardedFrames,
        "displayTimeRegressions" to displayTimeRegressions,
        "cpuOverBudgetFrames" to cpuOverBudgetFrames,
        "pauses" to pauses,
        "pausedMs" to pausedMs,
        "cpuP95MsWorstBatch" to cpuP95s.maxOrNull(),
        "cpuP95MsMedianBatch" to cpuP95s.sorted().let { if (it.isEmpty()) null else it[it.size / 2] },
    )

    companion object {
        /** A display-time gap of 1 s or more is a pause (session stopped), not missed frames. */
        const val DEFAULT_PAUSE_GAP_NS = 1_000_000_000L
    }
}

package com.nuvio.xr.runtime.diag

import java.util.concurrent.ConcurrentHashMap

/**
 * Statistics of a video stream shown through an external texture (P0.6b/e): time to first frame, latched frame
 * rate, buffers that were replaced before being shown, and the A/V offset estimate.
 *
 * A/V offset: a player schedules each video buffer for a release time T (ExoPlayer: `releaseOutputBuffer(i, T)`,
 * which becomes the SurfaceTexture timestamp) such that the frame would be on screen at T, in sync with audio.
 * In VR the frame is shown at the predicted display time D of the XR frame that latched it, so D − T estimates how
 * late (+) or early (−) video is relative to audio, on top of the player's own sync. Pure; times in ns on
 * CLOCK_MONOTONIC (System.nanoTime()).
 */
class VideoLatchStats(private val startNs: Long, private val warmupNs: Long = 2_000_000_000L) {

    private val releaseTimes = ConcurrentHashMap.newKeySet<Long>()
    @Volatile private var releases = 0L
    private val latchNs = ArrayList<Long>()
    private val offsetsMs = ArrayList<Double>()
    private val arrivalLeadMs = ArrayList<Double>()
    private var firstArrivalNs = 0L
    private var firstLatchNs = 0L
    private var firstDisplayNs = 0L
    private var consumed = 0L
    private var replaced = 0L
    private var matched = 0L

    /** Producer side (any thread): a buffer was released for display at [releaseTimeNs]. */
    fun onRelease(releaseTimeNs: Long) {
        releases++
        if (releaseTimes.size < MAX_TRACKED) releaseTimes += releaseTimeNs
    }

    /** Render thread: a latch of this stream's texture (see XrExternalTexture.Latch). */
    @Synchronized
    fun onLatch(timestampNs: Long, arrivalNs: Long, latchTimeNs: Long, displayNs: Long, framesConsumed: Int) {
        if (firstLatchNs == 0L) {
            firstArrivalNs = arrivalNs
            firstLatchNs = latchTimeNs
            firstDisplayNs = displayNs
        }
        latchNs += latchTimeNs
        consumed += framesConsumed
        replaced += (framesConsumed - 1).coerceAtLeast(0)
        if (timestampNs > 0) {
            offsetsMs += (displayNs - timestampNs) / 1e6
            arrivalLeadMs += (timestampNs - arrivalNs) / 1e6
            if (releaseTimes.remove(timestampNs)) matched++
        }
    }

    data class Summary(
        val firstFrameArrivalMs: Double?,
        val firstFrameLatchMs: Double?,
        val firstFrameDisplayMs: Double?,
        val buffersReleased: Long,
        val buffersConsumed: Long,
        /** Buffers replaced by a newer one before any XR frame showed them. */
        val buffersNeverShown: Long,
        val framesShown: Int,
        /** Distinct frames shown per second after the warm-up window. */
        val shownFps: Double?,
        /** Predicted display time − buffer timestamp (ms): + video late, − video early. */
        val avOffsetMs: Distribution?,
        /** Buffer timestamp − arrival (ms): how early the producer queued buffers ahead of their release time. */
        val arrivalLeadMs: Distribution?,
        /** Share of latched timestamps equal to a release time reported by the player (validates the offset). */
        val timestampMatchRatio: Double?,
    )

    @Synchronized
    fun summary(): Summary {
        val steady = if (firstLatchNs == 0L) emptyList() else latchNs.filter { it >= firstLatchNs + warmupNs }
        val shownFps = if (steady.size >= 2) (steady.size - 1) / ((steady.last() - steady.first()) / 1e9) else null
        fun sinceStart(ns: Long) = if (ns == 0L) null else (ns - startNs) / 1e6
        return Summary(
            firstFrameArrivalMs = sinceStart(firstArrivalNs),
            firstFrameLatchMs = sinceStart(firstLatchNs),
            firstFrameDisplayMs = sinceStart(firstDisplayNs),
            buffersReleased = releases,
            buffersConsumed = consumed,
            buffersNeverShown = replaced,
            framesShown = latchNs.size,
            shownFps = shownFps,
            avOffsetMs = Distribution.of(offsetsMs),
            arrivalLeadMs = Distribution.of(arrivalLeadMs),
            timestampMatchRatio = if (offsetsMs.isEmpty() || releases == 0L) null else matched.toDouble() / offsetsMs.size,
        )
    }

    fun summaryMap(): Map<String, Any?> = summary().let { s ->
        linkedMapOf(
            "firstFrameArrivalMs" to s.firstFrameArrivalMs,
            "firstFrameLatchMs" to s.firstFrameLatchMs,
            "firstFrameDisplayMs" to s.firstFrameDisplayMs,
            "buffersReleased" to s.buffersReleased,
            "buffersConsumed" to s.buffersConsumed,
            "buffersNeverShown" to s.buffersNeverShown,
            "framesShown" to s.framesShown,
            "shownFps" to s.shownFps,
            "avOffsetMs" to s.avOffsetMs,
            "arrivalLeadMs" to s.arrivalLeadMs,
            "timestampMatchRatio" to s.timestampMatchRatio,
        )
    }

    private companion object {
        const val MAX_TRACKED = 20_000
    }
}

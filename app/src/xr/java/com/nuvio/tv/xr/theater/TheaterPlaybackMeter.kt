package com.nuvio.tv.xr.theater

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.nuvio.tv.xr.mvstereo.DecoderOverload
import com.nuvio.tv.xr.mvstereo.LatePairs
import com.nuvio.tv.xr.mvstereo.LoaderStats
import com.nuvio.tv.xr.mvstereo.MvBaseOnly
import com.nuvio.tv.xr.stats.RecentDrops
import com.nuvio.tv.xr.stats.XrPlaybackStats
import com.nuvio.xr.runtime.XrLog

/** HF22: what became of the pictures that reached the theater; running totals. */
internal data class PictureTotals(val changes: Long, val uneven: Long, val lost: Long, val backwards: Long)

/**
 * HF17: how the player keeps up while the theater shows its video: once per second into [XrPlaybackStats] (the stats
 * overlay), once per [LOG_EVERY_MS] as one log line that tells the possible causes of a stutter apart:
 * - `film` against `wall`: does playback run at normal speed at all; `rebuffers` and `buffered`: is it waiting for data;
 * - `loader`: `au/s` read from the file against the film's, the share of time the loader was `busy` (near 100 % = it never
 *   caught up), `rewriteMs` of our own work per picture, new requests (`reopens`) and short ones (`ranges`);
 * - `net`: the throughput while data was coming in, against the video's own `Mbps`;
 * - `decoder`: pictures per second against what the film needs, and frames dropped;
 * - `shown` (HF22): what the viewer sees of them. All other values can be perfect while pictures are `lost` (never shown),
 *   `uneven` (on screen for too few or too many display frames) or `backwards` (put out before an earlier one).
 *
 * Main thread only.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class TheaterPlaybackMeter(
    private val player: ExoPlayer,
    private val visible: () -> Boolean,
    private val pictures: () -> PictureTotals,
    /** The decoder has been too slow for a while although the film was loaded. */
    private val onOverload: () -> Unit,
    /** Playback keeps stopping for data (once per film). */
    private val onStarving: () -> Unit,
) : AnalyticsListener {
    private val main = Handler(Looper.getMainLooper())
    private val tick = Runnable { onTick() }
    private var ticks = 0
    private var closed = false

    private var seeking = false
    private var wasReady = false
    private var rebuffers = 0
    private var stalledMs = 0L
    private var stallSince = 0L

    /** Decoder counters start again with a new decoder: what earlier ones dropped, and the last values seen. */
    private var droppedBefore = 0
    private var droppedNow = 0

    private class Sample(
        val atMs: Long, val positionMs: Long, val rendered: Int, val output: Int, val dropped: Int, val stalledMs: Long, val loader: LoaderStats?,
        val accessUnits: Long, val videoBytes: Long, val readNs: Long, val rewriteNs: Long, val reopens: Int,
        val ranges: Int, val rangeBytes: Long, val rangeNs: Long, val shown: PictureTotals,
        val rangeRead: Long, val rangeAgain: Long,  // HF23
    )

    private val recentChanges = RecentDrops()
    private val recentUneven = RecentDrops()
    private var shownAtStart: PictureTotals

    private var second: Sample
    private var tenth: Sample
    private var moved = false
    private val overload = DecoderOverload()
    private val stalls = StallWatch()

    init {
        second = sample()
        tenth = second
        shownAtStart = second.shown
        XrLog.i(COMPONENT, "at the start", "output" to second.output, "rendered" to second.rendered, "dropped" to second.dropped)
        XrPlaybackStats.reset()
        XrPlaybackStats.active = true
        player.addAnalyticsListener(this)
        main.postDelayed(tick, TICK_MS)
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(tick)
        runCatching { player.removeAnalyticsListener(this) }
        XrPlaybackStats.reset()
    }

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
        val now = SystemClock.elapsedRealtime()
        when (state) {
            Player.STATE_BUFFERING -> {
                if (wasReady && !seeking && player.playWhenReady) {
                    rebuffers++
                    if (outOfData()) stalls.onStall(now)
                    XrPlaybackStats.rebufferCount = rebuffers
                    if (stallSince == 0L) stallSince = now
                }
                wasReady = false
            }
            Player.STATE_READY -> {
                if (stallSince != 0L) stalledMs += now - stallSince
                stallSince = 0L
                seeking = false
                wasReady = true
            }
            else -> {
                stallSince = 0L
                wasReady = false
            }
        }
    }

    override fun onMediaItemTransition(eventTime: AnalyticsListener.EventTime, mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
        overload.reset()
        stalls.reset()
    }

    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime, oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int,
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) seeking = true
        moved = true
        // Who moved the playback matters for "it loops": a seek flushes the decoder and replays from a key frame.
        XrLog.i(COMPONENT, "position jumped", "reason" to reason, "fromMs" to oldPosition.positionMs, "toMs" to newPosition.positionMs,
            "bufferedMs" to player.totalBufferedDuration)
    }

    /** Many dropped frames at once: with `toKeyFrame` the player gave up on the late ones and went on at the next key frame. */
    override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        val c = player.videoDecoderCounters?.apply { ensureUpdated() }
        XrLog.i(COMPONENT, "frames dropped", "count" to droppedFrames, "withinMs" to elapsedMs, "positionMs" to player.currentPosition,
            "toKeyFrame" to c?.droppedToKeyframeCount, "undecoded" to c?.droppedInputBufferCount, "rendered" to c?.renderedOutputBufferCount,
            "skipped" to c?.skippedOutputBufferCount, "dropped" to c?.droppedBufferCount)
    }

    override fun onBandwidthEstimate(eventTime: AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) {
        if (bitrateEstimate > 0) XrPlaybackStats.bandwidthBps = bitrateEstimate
    }

    /** A stop with this little loaded waits for the network, not for the decoder. */
    private fun outOfData() = player.totalBufferedDuration < DecoderOverload.MIN_BUFFER_MS

    private fun onTick() {
        if (closed) return
        val now = sample()
        val dt = (now.atMs - second.atMs).coerceAtLeast(1)
        val format = player.videoFormat
        XrPlaybackStats.bufferedMs = player.totalBufferedDuration
        XrPlaybackStats.droppedFrames = now.dropped
        XrPlaybackStats.lostPictures = (now.shown.lost - shownAtStart.lost).toInt()
        val changes = recentChanges.add(now.shown.changes.toInt())
        val uneven = recentUneven.add(now.shown.uneven.toInt())
        XrPlaybackStats.unevenPct = if (changes > 0) uneven * 100f / changes else XrPlaybackStats.NONE.toFloat()
        val shown = if (MvBaseOnly.active) 0.5f else 1f  // of the stream's two eyes
        XrPlaybackStats.neededFps = (format?.frameRate ?: 0f).takeIf { it > 0f }?.times(player.playbackParameters.speed * shown) ?: 0f
        if (player.isPlaying) XrPlaybackStats.decodedFps = (now.output - second.output).coerceAtLeast(0) * 1000f / dt
        // Waiting although the film is loaded is the decoder's fault too, so a player that buffers counts as running.
        // A hidden theater (session not visible) takes no pictures, and the decoder waits for it.
        val steady = visible() && player.playWhenReady && !seeking && now.output >= second.output &&
            (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
        val fetching = player.playbackState == Player.STATE_BUFFERING && player.isLoading
        if (overload.add(steady, XrPlaybackStats.bufferedMs, (now.rendered - second.rendered) * 1000f / dt, XrPlaybackStats.neededFps,
                fetching)) {
            XrLog.w(COMPONENT, "decoder too slow", "shownFps" to (now.rendered - second.rendered) * 1000f / dt, "neededFps" to XrPlaybackStats.neededFps)
            onOverload()
        }
        if (stalls.starving(now.atMs, if (stallSince != 0L && outOfData()) now.atMs - stallSince else 0L)) {
            XrLog.w(COMPONENT, "stream too slow", "rebuffers" to rebuffers, "stalledMs" to now.stalledMs)
            onStarving()
        }
        if (now.loader === second.loader && now.accessUnits > second.accessUnits) {
            XrPlaybackStats.loaderMsPerAu = (now.rewriteNs - second.rewriteNs) / 1e6f / (now.accessUnits - second.accessUnits)
        }
        second = now
        if (++ticks % (LOG_EVERY_MS / TICK_MS).toInt() == 0) {
            if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) log(tenth, now)
            tenth = now
            moved = false
        }
        main.postDelayed(tick, TICK_MS)
    }

    private fun log(a: Sample, b: Sample) {
        val wall = (b.atMs - a.atMs).coerceAtLeast(1)
        val same = a.loader === b.loader && b.loader != null
        val aus = if (same) b.accessUnits - a.accessUnits else 0
        XrLog.i(COMPONENT, "keeping up",
            "filmMs" to (b.positionMs - a.positionMs), "wallMs" to wall, "jumped" to moved.takeIf { it },
            "bufferedMs" to player.totalBufferedDuration, "stalledMs" to (b.stalledMs - a.stalledMs), "rebuffers" to rebuffers,
            "net" to "${mbps(XrPlaybackStats.bandwidthBps.toDouble())} Mbps",
            "loader" to if (!same) "none" else "au/s=%.1f video=%s Mbps busy=%d%% rewriteMs=%.1f reopens=%d ranges=%d/%dKB/%dms read=%dKB again=%dKB".format(
                aus * 1000.0 / wall, mbps((b.videoBytes - a.videoBytes) * 8000.0 / wall), (b.readNs - a.readNs) / 10_000 / wall,
                if (aus > 0) (b.rewriteNs - a.rewriteNs) / 1e6 / aus else 0.0, b.reopens - a.reopens, b.ranges - a.ranges,
                (b.rangeBytes - a.rangeBytes) / 1024, (b.rangeNs - a.rangeNs) / 1_000_000,
                (b.rangeRead - a.rangeRead) / 1024, (b.rangeAgain - a.rangeAgain) / 1024),  // HF23: of the ranges, bytes used and fetched twice
            "decoder" to "%.1f/%.1f fps".format((b.output - a.output).coerceAtLeast(0) * 1000f / wall, XrPlaybackStats.neededFps),
            "dropped" to (b.dropped - a.dropped), "latePairs" to LatePairs.droppedPairs,
            "shown" to "changes=%d uneven=%d lost=%d backwards=%d".format(b.shown.changes - a.shown.changes, b.shown.uneven - a.shown.uneven,
                b.shown.lost - a.shown.lost, b.shown.backwards - a.shown.backwards))
    }

    private fun sample(): Sample {
        val counters = player.videoDecoderCounters?.apply { ensureUpdated() }
        val dropped = counters?.droppedBufferCount ?: 0
        if (dropped < droppedNow) droppedBefore += droppedNow
        droppedNow = dropped
        val output = counters?.run { renderedOutputBufferCount + skippedOutputBufferCount + droppedBufferCount } ?: 0
        val now = SystemClock.elapsedRealtime()
        val l = LoaderStats.current
        return Sample(now, player.currentPosition.takeIf { it != C.TIME_UNSET } ?: 0L, counters?.renderedOutputBufferCount ?: 0, output, droppedBefore + dropped,
            stalledMs + (if (stallSince != 0L) now - stallSince else 0L), l, l?.accessUnits ?: 0, l?.videoBytes ?: 0, l?.readNs ?: 0,
            l?.rewriteNs ?: 0, l?.reopens ?: 0, l?.rangeRequests ?: 0, l?.rangeBytes ?: 0, l?.rangeNs ?: 0, pictures(),
            l?.rangeBytesRead ?: 0, l?.rangeBytesAgain ?: 0)
    }

    private fun mbps(bps: Double): String = if (bps < 0) "?" else "%.1f".format(bps / 1e6)

    private companion object {
        const val COMPONENT = "playback"
        const val TICK_MS = 1_000L
        const val LOG_EVERY_MS = 10_000L
    }
}

/** HF17: when a stream stops for data so often that the viewer should know why. True once per film. Pure; times in ms. */
internal class StallWatch {
    private val at = ArrayDeque<Long>()
    private var told = false

    fun onStall(nowMs: Long) {
        at.addLast(nowMs)
    }

    /** [waitingMs]: how long the current stop has lasted; 0 while playing. */
    fun starving(nowMs: Long, waitingMs: Long): Boolean {
        while (at.isNotEmpty() && nowMs - at.first() > WINDOW_MS) at.removeFirst()
        if (told || at.size < STALLS && waitingMs < LONG_WAIT_MS) return false
        told = true
        return true
    }

    fun reset() {
        at.clear()
        told = false
    }

    companion object {
        const val WINDOW_MS = 120_000L
        const val STALLS = 4
        const val LONG_WAIT_MS = 25_000L
    }
}

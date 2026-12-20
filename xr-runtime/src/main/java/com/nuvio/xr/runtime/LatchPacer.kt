package com.nuvio.xr.runtime

import kotlin.math.abs

/**
 * Latch decisions of one [XrExternalTexture] (P2.2), pure so the rules are JVM-tested.
 *
 * A SurfaceTexture shows a buffer as soon as `updateTexImage` acquires it, whatever its timestamp. For video the
 * timestamp is the player's release time T (ExoPlayer: the time the frame should be on screen, in sync with audio), so:
 *
 * - [Pacing.IMMEDIATE] (panels, any producer without meaningful timestamps; the P0.6 behaviour): every display frame
 *   acquires all queued buffers and shows the newest.
 * - [Pacing.VIDEO] (default for video): at most one buffer per display frame, in queue order, shown on the display
 *   frame whose predicted display time D is nearest T: a buffer acquired with T > D + period/2 is **held** (the layer
 *   keeps showing the previous frame; no new buffer is acquired meanwhile, they stay queued) and released for display
 *   on the first frame with T <= D + period/2, or after [MAX_HOLD_NS]. Timestamps 0 or more than 1 s from D are not
 *   on the display clock: shown at once. If more than [MAX_BACKLOG] buffers are queued the oldest are skipped to catch
 *   up (counted).
 *
 * In both modes a buffer whose timestamp equals the previous one is a duplicate latch (the producer signalled a frame
 * that `updateTexImage` did not deliver, or the same buffer twice): not shown again, so no extra copy pass.
 *
 * Draining (P2.6c, M2): while the session runs no frames (not running: IDLE, STOPPING, READY before begin) the render
 * thread still acquires every queued buffer and drops it ([onDrained]), so a producer (MediaCodec, mpv) never blocks on
 * a full queue. The held frame is dropped with them; the next frame loop latches the next new buffer.
 */
class LatchPacer(@Volatile var pacing: Pacing = Pacing.IMMEDIATE) {

    enum class Pacing {
        IMMEDIATE, VIDEO;

        companion object {
            /** Debug extra `latch`: `immediate` / `video` (also `paced`). */
            fun parse(value: String?): Pacing? = when (value?.trim()?.lowercase()) {
                "immediate", "now", "off" -> IMMEDIATE
                "video", "paced", "on" -> VIDEO
                else -> null
            }
        }
    }

    /** A latched buffer waiting for its display time. */
    data class Held(val timestampNs: Long, val latchNs: Long, val framesConsumed: Int)

    enum class Decision { SHOW, HOLD, DUPLICATE }

    var held: Held? = null
        private set
    private var lastTimestampNs = Long.MIN_VALUE

    // Counters (render thread writes, any thread reads).
    @Volatile var duplicates = 0L
        private set
    @Volatile var skipped = 0L
        private set
    @Volatile var holds = 0L
        private set
    @Volatile var maxHoldNs = 0L
        private set
    /** Buffers acquired and dropped while the session ran no frames ([onDrained]). */
    @Volatile var drained = 0L
        private set

    /**
     * Buffers to acquire now given [pending] queued ones (0 while a frame is held). [paired] (P4.3 frame-sequential
     * eye pairs, two buffers per video frame): twice the backlog limit, and an even number of buffers is skipped so
     * the pairs stay aligned.
     */
    fun buffersToAcquire(pending: Int, paired: Boolean = false): Int {
        if (pending <= 0 || held != null) return 0
        if (pacing == Pacing.IMMEDIATE) return pending
        val limit = if (paired) 2 * MAX_BACKLOG else MAX_BACKLOG
        var n = if (pending > limit) pending - limit + 1 else 1
        if (paired && n > 1 && n % 2 == 0) n -= 1
        skipped += n - 1
        return n
    }

    /** P4.3: a buffer was acquired and shown (second eye of a pair) or dropped outside [onAcquired]; it counts as seen. */
    fun onSeen(timestampNs: Long) {
        lastTimestampNs = timestampNs
    }

    /** After acquiring [framesConsumed] buffers, the newest with [timestampNs]. */
    fun onAcquired(timestampNs: Long, framesConsumed: Int, displayNs: Long, periodNs: Long, nowNs: Long): Decision {
        if (timestampNs != 0L && timestampNs == lastTimestampNs) {
            duplicates++
            return Decision.DUPLICATE
        }
        lastTimestampNs = timestampNs
        if (pacing == Pacing.IMMEDIATE) {
            if (framesConsumed > 1) skipped += framesConsumed - 1
            return Decision.SHOW
        }
        if (isDue(timestampNs, displayNs, periodNs)) return Decision.SHOW
        held = Held(timestampNs, nowNs, framesConsumed)
        holds++
        return Decision.HOLD
    }

    /** At the start of a display frame: the held frame if it is due now (it is then no longer held), else null. */
    fun takeDueHeld(displayNs: Long, periodNs: Long, nowNs: Long): Held? {
        val h = held ?: return null
        if (!isDue(h.timestampNs, displayNs, periodNs) && nowNs - h.latchNs < MAX_HOLD_NS) return null
        held = null
        if (nowNs - h.latchNs > maxHoldNs) maxHoldNs = nowNs - h.latchNs
        return h
    }

    /**
     * [count] buffers were acquired without a display frame (session not running); [timestampNs] is the newest. They are
     * dropped: the held frame is forgotten and the newest timestamp counts as seen (no duplicate show later).
     */
    fun onDrained(timestampNs: Long, count: Int) {
        if (count <= 0) return
        held = null
        lastTimestampNs = timestampNs
        drained += count
    }

    /** Session paused / texture reset: forget the held frame (the next acquire shows at once if due). */
    fun reset() {
        held = null
    }

    private fun isDue(timestampNs: Long, displayNs: Long, periodNs: Long): Boolean =
        timestampNs == 0L || abs(timestampNs - displayNs) > OFF_CLOCK_NS || timestampNs <= displayNs + periodNs / 2

    companion object {
        /** A held frame is shown after this long even if its timestamp is still ahead (producer clock drift). */
        const val MAX_HOLD_NS = 100_000_000L
        /** Queued buffers beyond this are skipped (video mode) so the display catches up. */
        const val MAX_BACKLOG = 3
        /** Timestamps further than this from the display time are not on the display clock. */
        const val OFF_CLOCK_NS = 1_000_000_000L
    }
}

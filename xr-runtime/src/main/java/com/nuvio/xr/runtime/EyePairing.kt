package com.nuvio.xr.runtime

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * HF12: numbers the source pictures of frame-sequential stereo. The player glue asks for the pair of every frame it
 * releases, in order: a frame of the lead (base) eye starts a new pair, a frame of the other eye joins the lead before
 * it when its presentation time is less than 3/4 of a source frame period later. A frame whose partner was dropped
 * gets a pair of its own, so eyes of different source pictures are never matched. Playback thread only; pure.
 */
class EyePairTagger {
    private var pair = 0L
    private var leadTimeUs = NO_TIME

    /** [pairRate]: source pictures per second (0 = unknown: 30 ms tolerance). */
    fun pairOf(presentationTimeUs: Long, eye: Int, leadEye: Int, pairRate: Float): Long {
        if (eye == leadEye) {
            leadTimeUs = presentationTimeUs
            return ++pair
        }
        val maxGapUs = if (pairRate > 0f && pairRate.isFinite()) (750_000.0 / pairRate).toLong() else 30_000L
        val joins = leadTimeUs != NO_TIME && presentationTimeUs - leadTimeUs in 1..maxGapUs
        leadTimeUs = NO_TIME
        return if (joins) pair else ++pair
    }

    private companion object {
        const val NO_TIME = Long.MIN_VALUE
    }
}

/**
 * HF12: when to show the eyes of frame-sequential stereo ([XrExternalTexture.stereoFrames]). Once per display frame,
 * [step] shows either both eyes of one source picture or nothing, so the eyes always change together:
 *
 * - The lead eye's buffer is acquired and held (hidden) until its partner is queued **and** the pair is due. It is
 *   never shown early on its own (before HF12 it was, and the other eye followed 1-2 display frames later).
 * - Due = the partner's release time (the pair cannot be complete before that). For an even cadence a pair is shown a
 *   whole number of display frames after the previous one, as long as that stays within -[EARLY]..[LATE] periods of its
 *   due time on average: release times that fall between two display frames then do not flip the cadence (2-4-2-4).
 * - A frame whose partner is missing (dropped by the player) is discarded: both eyes keep the previous picture.
 *   So is a lead whose partner a seek took ([EyeTagRing.breakPair]), however long the new position takes to load.
 * - Never freezes: a frame that waited [SOLO_NS] with nothing after it (paused seek), or a stream that only delivers
 *   one eye, is shown to **both** eyes ([EyeTagRing.NONE]). If the partner comes later it completes that picture.
 *   While a picture with both eyes is on screen that wait is [PARTNER_NS] (BL18): it stays rather than a flat one.
 *
 * Pure (JVM-tested); render thread only, the counters may be read anywhere.
 */
class EyePairSequencer(private val port: Port) {
    interface Port {
        /** Buffers queued by the producer and not acquired yet. */
        fun queued(): Int
        /** Acquires the next buffer into the texture and returns its timestamp; null on failure. */
        fun acquire(): Long?
        fun tagOf(timestampNs: Long): EyeTagRing.Tag?
        fun tagAfter(timestampNs: Long): EyeTagRing.Tag?
        /** The texture now holds a frame that must not be copied anywhere yet. */
        fun hide()
        /** The frame in the texture is on screen from this display frame on, for [eye] (NONE = both eyes). */
        fun show(timestampNs: Long, eye: Int, pair: Long, acquiredNs: Long)
        /** Copies the shown eye out of the texture before the next buffer replaces it. */
        fun flush()
    }

    private class Held(val timestampNs: Long, val eye: Int, val pair: Long, val sinceNs: Long)

    private var held: Held? = null
    private var lastTimestampNs = Long.MIN_VALUE
    private var lastLeadNs = NO_TIME
    private var lastDisplayNs = NO_TIME
    private var lastShownNs = NO_TIME
    private var soloPair = EyeTagRing.NO_PAIR
    /** The picture on screen has both eyes. */
    private var stereoShown = false
    private var stepAvgNs = 0.0
    private var offAvg = 0.0
    private var evenForNs = NO_TIME
    private var evenNs = NO_TIME

    /** Both eyes shown in one display frame. */
    @Volatile var pairs = 0L
        private set
    /** Frames discarded because their other eye never came. */
    @Volatile var orphans = 0L
        private set
    /** The last [step] only added the late eye to a picture already shown to both eyes: no new picture. Render thread. */
    var completedOnly = false
        private set
    /** Frames shown to both eyes (no partner in time). */
    @Volatile var solos = 0L
        private set
    /** Pairs skipped to catch up. */
    @Volatile var skipped = 0L
        private set
    @Volatile private var orphanLeads = 0L

    /**
     * HF22: source pictures that were never shown. A picture whose eyes could not be matched leaves two [orphans], a skipped
     * one its second eye, a picture the player dropped one eye of a single one: the larger count per eye is the number.
     */
    val lost: Long get() = maxOf(orphanLeads + skipped, orphans - orphanLeads)

    /** Shows at most one picture; true if something was shown. */
    fun step(displayNs: Long, periodNs: Long, nowNs: Long, leadEye: Int): Boolean {
        completedOnly = false
        var acquires = 0
        while (true) {
            val h = held
            if (h == null) {
                if (port.queued() <= 0 || acquires++ >= MAX_ACQUIRES) return false
                val ts = port.acquire() ?: return false
                if (ts == lastTimestampNs && ts != 0L) continue  // the same buffer again
                lastTimestampNs = ts
                val tag = port.tagOf(ts)
                held = Held(ts, tag?.eye ?: EyeTagRing.NONE, tag?.pair ?: EyeTagRing.NO_PAIR, nowNs)
                port.hide()
                continue
            }
            if (h.eye == EyeTagRing.NONE) return showAlone(h, nowNs, count = false)  // untagged: plain 2D frame
            val aged = nowNs - h.sinceNs >= SOLO_NS
            val alone = nowNs - h.sinceNs >= if (stereoShown) PARTNER_NS else SOLO_NS
            if (h.eye != leadEye) {
                if (h.pair != EyeTagRing.NO_PAIR && h.pair == soloPair) {  // its lead is on both eyes: complete it
                    port.show(h.timestampNs, h.eye, h.pair, h.sinceNs)
                    held = null
                    soloPair = EyeTagRing.NO_PAIR
                    lastShownNs = nowNs
                    pairs++
                    stereoShown = true
                    completedOnly = true
                    return true
                }
                if (alone || port.queued() > 0 && starved(nowNs)) return showAlone(h, nowNs)
                if (port.queued() <= 0) return false
                orphans++
                held = null
                continue
            }
            val next = port.tagAfter(h.timestampNs)
            if (next?.pair == EyeTagRing.BROKEN) {  // a seek took its partner: the picture before it stays
                held = null
                continue
            }
            if (port.queued() <= 0) return if (alone) showAlone(h, nowNs) else false
            if (next != null && (next.eye == h.eye || next.pair != h.pair)) {  // its partner was dropped
                if (starved(nowNs)) return showAlone(h, nowNs)
                orphans++
                orphanLeads++
                held = null
                continue
            }
            if (port.queued() > MAX_BACKLOG) {  // far behind: skip this pair (its partner is then discarded as an orphan)
                skipped++
                held = null
                continue
            }
            if (!aged && !isDue(h.timestampNs, next?.timestampNs ?: h.timestampNs, displayNs, periodNs)) return false
            port.show(h.timestampNs, h.eye, h.pair, h.sinceNs)
            port.flush()
            held = null
            soloPair = EyeTagRing.NO_PAIR
            lastShownNs = nowNs
            lastLeadNs = h.timestampNs
            lastDisplayNs = displayNs
            val ts = port.acquire() ?: return true
            lastTimestampNs = ts
            val tag = port.tagOf(ts)
            if (tag != null && tag.eye != h.eye && tag.pair == h.pair) {
                port.show(ts, tag.eye, tag.pair, nowNs)
                pairs++
                stereoShown = true
            } else {  // the queue lost the partner although it was released
                stereoShown = false
                orphans++
                held = Held(ts, tag?.eye ?: EyeTagRing.NONE, tag?.pair ?: EyeTagRing.NO_PAIR, nowNs)
                port.hide()
            }
            return true
        }
    }

    /** Forgets the held frame (drained queue, or the screen is no longer frame-sequential). */
    fun reset() {
        held = null
        lastLeadNs = NO_TIME
        soloPair = EyeTagRing.NO_PAIR
        stereoShown = false
    }

    private fun showAlone(h: Held, nowNs: Long, count: Boolean = true): Boolean {
        port.show(h.timestampNs, EyeTagRing.NONE, h.pair, h.sinceNs)
        held = null
        soloPair = h.pair
        stereoShown = false
        lastShownNs = nowNs
        lastLeadNs = NO_TIME
        if (count) solos++
        return true
    }

    private fun starved(nowNs: Long) = lastShownNs != NO_TIME && nowNs - lastShownNs >= STARVED_NS

    private fun isDue(leadNs: Long, partnerNs: Long, displayNs: Long, periodNs: Long): Boolean {
        if (leadNs == 0L || abs(leadNs - displayNs) > LatchPacer.OFF_CLOCK_NS || periodNs <= 0L) return true
        if (lastLeadNs != NO_TIME) {
            if (evenForNs != leadNs) plan(leadNs, partnerNs, periodNs)
            if (evenNs != NO_TIME) return displayNs >= evenNs - periodNs / 2
        }
        return partnerNs <= displayNs + periodNs / 2
    }

    /**
     * The even-cadence display time of the pair led by [leadNs], once per pair; none ([evenNs] unset) when it strays
     * from the pair's due time. The player snaps release times to its own vsyncs, so a single step (and offset) can be
     * a whole display frame off: both are averaged.
     */
    private fun plan(leadNs: Long, partnerNs: Long, periodNs: Long) {
        evenForNs = leadNs
        evenNs = NO_TIME
        val step = leadNs - lastLeadNs
        if (step !in 1..MAX_STEP_NS) {
            stepAvgNs = 0.0
            offAvg = 0.0
            return
        }
        val steady = stepAvgNs > 0.0 && step < stepAvgNs * 1.6
        if (stepAvgNs <= 0.0) stepAvgNs = step.toDouble() else if (steady) stepAvgNs += (step - stepAvgNs) / 8
        val even = lastDisplayNs + ((if (steady) stepAvgNs else step.toDouble()) / periodNs).roundToLong() * periodNs
        val off = (even - partnerNs).toDouble() / periodNs
        offAvg += (off - offAvg) / 4
        if (offAvg in -EARLY..LATE && abs(off) < MAX_OFF) evenNs = even else offAvg = 0.0
    }

    companion object {
        /** A frame whose other eye does not come is shown to both eyes after this long. */
        const val SOLO_NS = 100_000_000L
        /** The same while the picture on screen has both eyes. */
        const val PARTNER_NS = 500_000_000L
        /** Unpaired frames are discarded only while a picture was shown within this time. */
        const val STARVED_NS = 250_000_000L
        /** Queued buffers beyond this are skipped, a pair at a time. */
        const val MAX_BACKLOG = 5
        const val EARLY = 0.9
        const val LATE = 1.25
        private const val MAX_OFF = 2.5
        private const val MAX_ACQUIRES = 8
        private const val MAX_STEP_NS = 250_000_000L
        private const val NO_TIME = Long.MIN_VALUE
    }
}

/**
 * HF12 evidence: which source picture each eye showed on every display frame. [splitFrames] counts display frames on
 * which the eyes showed different pictures (0 is the goal), [summary] adds the cadence (display frames between
 * changes, per eye) and the last changes as `+gap:leftPair/rightPair`. Render thread writes, any thread reads.
 */
class EyePairTrace {
    private val shown = longArrayOf(EyeTagRing.NO_PAIR, EyeTagRing.NO_PAIR)
    private val lastChange = LongArray(2)
    private val gaps = Array(2) { IntArray(MAX_GAP + 1) }
    private val recent = ArrayDeque<String>()
    private var changed = false
    private var frame = 0L
    private var lastEvent = 0L

    @get:Synchronized var splitFrames = 0L
        private set
    @get:Synchronized var frames = 0L
        private set

    @Synchronized
    fun onShown(eye: Int, pair: Long) {
        for (e in 0..1) {
            if (eye != EyeTagRing.NONE && eye != e) continue
            shown[e] = pair
            changed = true
            if (lastChange[e] > 0) gaps[e][(frame - lastChange[e]).coerceIn(0L, MAX_GAP.toLong()).toInt()]++
            lastChange[e] = frame
        }
    }

    /** End of a display frame's latch. */
    @Synchronized
    fun endFrame() {
        if (shown[0] != EyeTagRing.NO_PAIR && shown[1] != EyeTagRing.NO_PAIR) {
            frames++
            if (shown[0] != shown[1]) splitFrames++
        }
        if (changed) {
            recent.addLast("+${frame - lastEvent}:${shown[0]}/${shown[1]}")
            if (recent.size > RECENT) recent.removeFirst()
            lastEvent = frame
            changed = false
        }
        frame++
    }

    @Synchronized
    fun summary(): String = "split=$splitFrames/$frames gapsL=${histogram(0)} gapsR=${histogram(1)} last=${recent.joinToString(" ")}"

    private fun histogram(eye: Int) =
        gaps[eye].withIndex().filter { it.value > 0 }.joinToString(",", "{", "}") { "${it.index}:${it.value}" }

    private companion object {
        const val MAX_GAP = 12
        const val RECENT = 24
    }
}

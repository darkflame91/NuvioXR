package com.nuvio.tv.xr.theater

import com.nuvio.xr.bitstream.h264.OffsetTimeline
import kotlin.math.abs
import kotlin.math.max

/**
 * How far the subtitles float in front of the screen (BL21, P4.5h; ARCHITECTURE-render-subtitles.md SU-9), as the way
 * that each eye's image moves along the screen, in metres: + = the left eye's to the right and the right eye's to the
 * left, which is towards the viewer. Eyes here are the viewer's own, so swapping the film's eyes changes nothing.
 */
internal object SubtitleDepth {
    /** Average distance between the eyes. */
    const val EYE_DISTANCE_M = 0.063f

    /** For the user's setting: [depthM] in front of a screen [distanceM] away. At most half the distance. */
    fun shiftForDepth(depthM: Float, distanceM: Float): Float {
        if (!depthM.isFinite() || !distanceM.isFinite() || depthM <= 0f || distanceM <= 0f) return 0f
        val depth = depthM.coerceAtMost(distanceM / 2f)
        return EYE_DISTANCE_M / 2f * depth / (distanceM - depth)
    }

    /**
     * For the disc's value: [offsetPx] pixels of a [videoWidthPx] wide picture that is shown [pictureWidthM] wide. Not
     * limited: the picture behind has the same parallax. Discs draw subtitles on a plane of the picture's size.
     */
    fun shiftForOffset(offsetPx: Int, videoWidthPx: Int, pictureWidthM: Float): Float =
        if (pictureWidthM.isFinite()) offsetPx * pictureWidthM / (if (videoWidthPx == 1280) 1280 else 1920) else 0f

    /** The time of the picture on the display, from the last one released for [releaseNs], a little in the future. */
    fun shownTimeUs(timeUs: Long, releaseNs: Long, nowNs: Long): Long = timeUs - max(0L, releaseNs - nowNs) / 1_000

    /** The PID of a disc's subtitle track from its id ("1/4608", behind the period's prefix if any); null for other files. */
    fun pidOf(trackId: String?): Int? = trackId?.substringAfterLast('/', "")?.toIntOrNull()?.takeIf { it in 0x1200..0x12FF }
}

/**
 * Follows the disc's own subtitle depth for the selected PGS track (P4.5h). [inUse] is decided per track, not per
 * picture: once the track's sequence has had a value it stays, over gaps and from one clip of a title to the next.
 */
internal class DiscSubtitleDepth {
    /** Why the disc's depth is not used, for the log. */
    enum class State { NOT_3D, NO_PGS_TRACK, NO_METADATA, NO_SEQUENCE, NO_VALUES, IN_USE }

    var state = State.NOT_3D
        private set
    val inUse: Boolean get() = state == State.IN_USE
    var sequence: Int? = null
        private set

    private var track: String? = null
    private var timeline: OffsetTimeline? = null
    private var timelineFromUs = 0L
    private var value: Int? = null
    private var valueUs = 0L

    /**
     * Pixels for the picture at [timeUs], or null when the disc says nothing about this track. [track]: the selected
     * embedded PGS track's id, null for any other kind of subtitle. [is3d]: both views are on the screen.
     */
    fun update(timeline: OffsetTimeline?, timeUs: Long, track: String?, is3d: Boolean): Int? {
        val now = when {
            !is3d -> State.NOT_3D
            track == null -> State.NO_PGS_TRACK
            timeline == null -> State.NO_METADATA
            else -> State.IN_USE
        }
        if (now != State.IN_USE || track != this.track) reset()
        if (now != State.IN_USE || timeline == null) {
            state = now
            return null
        }
        this.track = track
        val newClip = timeline !== this.timeline
        if (newClip) {
            this.timeline = timeline
            timelineFromUs = timeUs
            // The value stays: the clip's first picture is taken a little before its zero, where nothing is known yet.
            // Its hold starts again here, as the times of the two clips cannot be compared.
            valueUs = timeUs
        }
        val found = timeline.sequenceFor(SubtitleDepth.pidOf(track))
        // Within a clip another sequence means other values; at a clip change the number may differ for the same track.
        if (!newClip && found != sequence) value = null
        sequence = found
        state = when {
            found == null -> if (timeline.groupCount == 0) State.NO_METADATA else State.NO_SEQUENCE
            timeline.hasValues(found) -> State.IN_USE
            // The next clip of the title: its values may only start with its first subtitle.
            inUse && abs(timeUs - timelineFromUs) < CARRY_US -> State.IN_USE
            else -> State.NO_VALUES
        }
        if (found == null || state != State.IN_USE) return null
        val fresh = timeline.offsetAt(found, timeUs)
        if (fresh != null) {
            value = fresh
            valueUs = timeUs
        } else if (abs(timeUs - valueUs) > HOLD_US) {
            value = null
        }
        return value ?: 0
    }

    private fun reset() {
        track = null
        timeline = null
        sequence = null
        value = null
        state = State.NOT_3D
    }

    private companion object {
        /** A value stands this long over pictures without one. */
        const val HOLD_US = 2_000_000L
        const val CARRY_US = 10_000_000L
    }
}

package com.nuvio.xr.runtime.math

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * P5.4: where the head points at a moment a little ahead, for sound: what is written now is heard about 0.1 s later,
 * further ahead than the pose of the newest frame. The head goes on turning as it did, for [MAX_AHEAD_NS] at most:
 * beyond that a guess overshoots more than it helps.
 *
 * One thread adds (render), others read without locks or garbage. Times are `System.nanoTime()`.
 */
class HeadTrack {
    /** [turn]: radians per second around the axes of the space the poses are in. */
    private class Sample(val timeNs: Long, val orientation: Quat, val turn: Vec3)

    @Volatile private var latest: Sample? = null

    /** The samples before [latest]; writer only. */
    private val past = arrayOfNulls<Sample>(SPAN)
    private var count = 0

    /** [timeNs]: the display time [orientation] was located for. */
    fun add(timeNs: Long, orientation: Quat) {
        val last = latest
        if (last != null && timeNs <= last.timeNs) return
        val from = (if (count >= SPAN) past[count % SPAN] else past[0]) ?: last
        val seconds = if (from == null) 0f else (timeNs - from.timeNs) / 1e9f
        val turn = if (from == null || seconds > MAX_SPAN_S) Vec3.ZERO else turnBetween(from.orientation, orientation, seconds)
        val sample = Sample(timeNs, orientation, turn)
        past[count++ % SPAN] = sample
        latest = sample
    }

    /** No head is known any more. Same thread as [add], or when it no longer runs. */
    fun clear() {
        latest = null
        past.fill(null)
        count = 0
    }

    /** Writes the orientation (x, y, z, w) at [timeNs] into [out]; false when no head is known. */
    fun orientationAt(timeNs: Long, nowNs: Long, out: FloatArray): Boolean {
        val s = latest ?: return false
        val q = s.orientation
        // No new frames (headset off, menu): the last direction, not the last movement.
        val ahead = if (nowNs - s.timeNs > STALE_NS) 0f else (timeNs - s.timeNs).coerceIn(-MAX_BEHIND_NS, MAX_AHEAD_NS) / 1e9f
        val speed = s.turn.length()
        val half = speed * ahead / 2f
        val k = if (speed < 1e-6f) 0f else sin(half) / speed
        val x = s.turn.x * k
        val y = s.turn.y * k
        val z = s.turn.z * k
        val w = cos(half)
        out[0] = w * q.x + x * q.w + y * q.z - z * q.y
        out[1] = w * q.y - x * q.z + y * q.w + z * q.x
        out[2] = w * q.z + x * q.y - y * q.x + z * q.w
        out[3] = w * q.w - x * q.x - y * q.y - z * q.z
        return true
    }

    private fun turnBetween(from: Quat, to: Quat, seconds: Float): Vec3 {
        var d = to * from.conjugate()
        if (d.w < 0f) d = Quat(-d.x, -d.y, -d.z, -d.w)
        val s = sqrt(d.x * d.x + d.y * d.y + d.z * d.z)
        if (s < 1e-6f || seconds <= 0f) return Vec3.ZERO
        val perSecond = 2f * atan2(s, d.w) / seconds / s
        return Vec3(d.x * perSecond, d.y * perSecond, d.z * perSecond)
    }

    private companion object {
        /** Frames over which the turn is measured (about 40 ms at 72 Hz), so tracking noise is not blown up. */
        const val SPAN = 3
        const val MAX_SPAN_S = 0.15f
        const val MAX_AHEAD_NS = 50_000_000L
        const val MAX_BEHIND_NS = 30_000_000L
        const val STALE_NS = 250_000_000L
    }
}

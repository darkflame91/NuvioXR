package com.nuvio.xr.runtime.math

import kotlin.math.PI
import kotlin.math.atan2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HeadTrackTest {
    private val up = Vec3(0f, 1f, 0f)
    private val out = FloatArray(4)
    private val frame = 13_888_889L

    private fun yawDeg() = 2 * atan2(out[1], out[3]) * 180 / PI

    private fun turning(degPerSecond: Double, frames: Int, t0: Long = 1_000_000_000L): Pair<HeadTrack, Long> {
        val track = HeadTrack()
        for (i in 0 until frames) track.add(t0 + i * frame, Quat.fromAxisAngle(up, (degPerSecond * i * frame / 1e9 * PI / 180).toFloat()))
        return track to t0 + (frames - 1) * frame
    }

    @Test
    fun noHeadIsKnownAtTheStartAndAfterClear() {
        val (track, now) = turning(90.0, 5)
        assertFalse(HeadTrack().orientationAt(now, now, out))
        track.clear()
        assertFalse(track.orientationAt(now, now, out))
    }

    @Test
    fun aSteadyTurnGoesOnForAShortWhileOnly() {
        val (track, last) = turning(100.0, 20)
        val at = 100.0 * 19 * frame / 1e9
        track.orientationAt(last + 40_000_000, last, out)
        assertEquals(at + 4.0, yawDeg(), 0.05)
        track.orientationAt(last + 500_000_000, last, out)  // no further than 50 ms
        assertEquals(at + 5.0, yawDeg(), 0.05)
        track.orientationAt(last - 20_000_000, last, out)
        assertEquals(at - 2.0, yawDeg(), 0.05)
    }

    @Test
    fun theTurnIsKnownFromTheSecondFrameOn() {
        val (track, last) = turning(100.0, 2)
        track.orientationAt(last + 40_000_000, last, out)
        assertEquals(100.0 * frame / 1e9 + 4.0, yawDeg(), 0.05)
    }

    @Test
    fun withoutNewFramesTheLastDirectionStays() {
        val (track, last) = turning(100.0, 20)
        track.orientationAt(last + 340_000_000, last + 300_000_000, out)
        assertEquals(100.0 * 19 * frame / 1e9, yawDeg(), 0.05)
    }

    @Test
    fun aGapOrTheOtherSignOfAQuaternionIsNoTurn() {
        val (track, last) = turning(0.0, 5)
        track.add(last + 5 * frame, Quat(0f, 0f, 0f, -1f))
        track.orientationAt(last + 7 * frame, last, out)
        assertEquals(1f, kotlin.math.abs(out[3]), 1e-5f)
        track.add(last + 2_000_000_000, Quat.fromAxisAngle(up, 1f))  // two seconds later, elsewhere
        track.orientationAt(last + 2_040_000_000, last + 2_000_000_000, out)
        assertEquals(180 / PI, yawDeg(), 0.05)
    }
}

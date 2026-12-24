package com.nuvio.tv.xr.theater

import com.nuvio.tv.xr.theater.DiscSubtitleDepth.State
import com.nuvio.xr.bitstream.h264.OffsetTimeline
import com.nuvio.xr.bitstream.h264.OffsetTimeline.PgOffset
import com.nuvio.xr.bitstream.h264.TestOffsets
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.UvRect
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** BL21, P4.5h: where the subtitles float. */
class SubtitleDepthTest {
    private val eye = SubtitleDepth.EYE_DISTANCE_M / 2

    /** Where the lines of sight of both eyes to the middle of the shifted layer meet, as a distance from the viewer. */
    private fun seenAt(settings: ScreenRigSettings, shiftM: Float): Float {
        val quad = XrQuad(1, Pose.IDENTITY, 1f, 1f, eyeShiftM = shiftM).onSurface(ScreenRig(settings).surface(UvRect.FULL))
        val left = quad.eyePose(0).position
        val right = quad.eyePose(1).position
        // x of both lines at depth z: -eye + (left.x + eye) z / left.z' = eye + (right.x - eye) z / right.z'
        return 2 * eye / ((left.x + eye) / -left.z - (right.x - eye) / -right.z)
    }

    @Test
    fun `the user's depth is where the eyes meet, flat and curved`() {
        for (curvature in listOf(0f, 0.2f, 1f)) {
            val screen = ScreenRigSettings(distanceM = 5.25f, widthM = 6.641405f, curvature = curvature)
            for (depth in listOf(0.05f, 0.5f, 1f)) {
                assertEquals(5.25f - depth, seenAt(screen, SubtitleDepth.shiftForDepth(depth, 5.25f)), 0.01f, "curvature $curvature")
            }
        }
    }

    @Test
    fun `zero is exactly the screen, and the depth ends half way`() {
        assertEquals(0f, SubtitleDepth.shiftForDepth(0f, 5f))
        for (bad in listOf(-1f, Float.NaN)) assertEquals(0f, SubtitleDepth.shiftForDepth(bad, 5f))
        assertEquals(0f, SubtitleDepth.shiftForDepth(1f, 0f))
        assertEquals(SubtitleDepth.shiftForDepth(1f, 2f), SubtitleDepth.shiftForDepth(5f, 2f))
        assertEquals(eye, SubtitleDepth.shiftForDepth(1f, 2f), 1e-6f)
    }

    @Test
    fun `the disc's pixels grow with the picture, positive is in front`() {
        assertEquals(0.02f, SubtitleDepth.shiftForOffset(10, 1920, 3.84f), 1e-6f)
        assertEquals(0.03f, SubtitleDepth.shiftForOffset(10, 1280, 3.84f), 1e-6f)
        val screen = ScreenRigSettings(distanceM = 5f, widthM = 3.84f)
        assertTrue(seenAt(screen, SubtitleDepth.shiftForOffset(5, 1920, 3.84f)) < 4.5f)
        assertTrue(seenAt(screen, SubtitleDepth.shiftForOffset(-5, 1920, 3.84f)) > 5.5f)
    }

    @Test
    fun `the picture on the display is a little older than the last one released`() {
        assertEquals(960_000L, SubtitleDepth.shownTimeUs(1_000_000, releaseNs = 90_000_000, nowNs = 50_000_000))
        assertEquals(1_000_000L, SubtitleDepth.shownTimeUs(1_000_000, releaseNs = 90_000_000, nowNs = 5_000_000_000), "paused")
    }

    @Test
    fun `track ids`() {
        assertEquals(listOf(0x1200, 0x12A0, null, null, null, null),
            listOf("1/4608", "0:1/4768", "1/4352", "3", "pgs", null).map(SubtitleDepth::pidOf))
    }

    // --- the disc's own depth ---

    private val frameUs = 1_001_000 / 24.0
    private val pgs = "1/4608"
    private val none = List(24) { TestOffsets.NONE }

    private fun OffsetTimeline.second(at: Int, vararg values: List<Int>) = apply {
        repeat(24) { onAccessUnit(if (it == 0) listOf(TestOffsets.nal(values.toList())) else emptyList(), time(at) + (it * frameUs).toLong()) }
    }

    private fun time(second: Int) = (second * 24 * frameUs).toLong()
    private fun disc(vararg table: Pair<Int, Int>) = OffsetTimeline(table.associate { (pid, sequence) -> pid to PgOffset(sequence) })

    @Test
    fun `follows the track's sequence`() {
        val t = disc(0x1200 to 0, 0x1201 to 1).second(0, List(24) { 5 }, List(24) { 0x83 }).second(1, List(24) { 9 }, List(24) { 0x84 })
        val d = DiscSubtitleDepth()
        assertEquals(listOf<Int?>(5, 9), listOf(0, 1).map { d.update(t, time(it), pgs, true) })
        assertEquals(State.IN_USE, d.state)
        assertEquals(listOf<Int?>(-3, -4), listOf(0, 1).map { d.update(t, time(it), "1/4609", true) })
    }

    @Test
    fun `falls back to the user's depth`() {
        val t = disc(0x1200 to 0, 0x1201 to 0xFF, 0x1202 to 7, 0x1203 to 1).second(0, List(24) { 5 }, none)
        val d = DiscSubtitleDepth()
        fun check(state: State, timeline: OffsetTimeline?, track: String?, is3d: Boolean = true) {
            assertEquals(5, d.update(t, 0, pgs, true))
            assertNull(d.update(timeline, 0, track, is3d), "$state")
            assertEquals(state, d.state)
        }
        check(State.NOT_3D, t, pgs, is3d = false)
        check(State.NO_PGS_TRACK, t, null)
        check(State.NO_METADATA, null, pgs)
        check(State.NO_METADATA, OffsetTimeline(), pgs)
        check(State.NO_SEQUENCE, t, "1/4609")
        check(State.NO_SEQUENCE, t, "1/4700")
        check(State.NO_SEQUENCE, OffsetTimeline().second(0, List(24) { 5 }, List(24) { 6 }), pgs)
        check(State.NO_VALUES, t, "1/4610")
        check(State.NO_VALUES, t, "1/4611")
    }

    @Test
    fun `a gap holds the value briefly and never gives the setting back`() {
        val t = disc(0x1200 to 0).second(0, List(24) { 6 })
        for (s in 1..9) t.second(s, none)
        t.second(10, List(24) { 8 })
        val d = DiscSubtitleDepth()
        assertEquals(listOf<Int?>(6, 6, 0, 0, 8), listOf(0, 1, 5, 9, 10).map { s -> d.update(t, time(s), pgs, true).also { assertTrue(d.inUse) } })
    }

    @Test
    fun `a seek or another clip leaves no old value behind`() {
        val t = disc(0x1200 to 0).second(0, List(24) { 6 })
        val d = DiscSubtitleDepth()
        assertEquals(6, d.update(t, time(0), pgs, true))
        assertEquals(0, d.update(t, time(500), pgs, true))
        t.second(500, List(24) { 7 })
        assertEquals(7, d.update(t, time(500), pgs, true))
        // The next clip of the title starts at its own zero and has no value yet: the last one stays briefly.
        val next = disc(0x1200 to 0).second(0, none)
        assertEquals(7, d.update(next, time(0), pgs, true))
        assertEquals(0, d.update(next, time(5), pgs, true))
        assertTrue(d.inUse)
        assertNull(d.update(next, time(11), pgs, true), "but not for ever")
        assertEquals(State.NO_VALUES, d.state)
    }

    @Test
    fun `a clip change does not drop to the screen before the new clip's zero`() {
        val first = disc(0x1200 to 0).second(100, List(24) { 6 })
        // The next clip names another sequence for the same track.
        val next = disc(0x1200 to 1).second(0, none, List(24) { 8 })
        val d = DiscSubtitleDepth()
        assertEquals(6, d.update(first, time(100), pgs, true))
        assertEquals(listOf<Int?>(6, 6, 8), listOf(-80_000L, -40_000L, 0L).map { d.update(next, it, pgs, true) })
    }

    @Test
    fun `an MKV without a playlist uses the only sequence`() {
        val d = DiscSubtitleDepth()
        assertEquals(4, d.update(OffsetTimeline().second(0, none, List(24) { 4 }), time(0), "3", true))
        assertEquals(1, d.sequence)
    }
}

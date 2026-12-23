package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.Vec3
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** P5.2 (D90): where the panel goes in front of VR video, and when it moves. */
class VrPanelPlaceTest {
    private fun axis(x: Float, y: Float, z: Float, deg: Float) =
        Quat.fromAxisAngle(Vec3(x, y, z), Math.toRadians(deg.toDouble()).toFloat())

    private fun head(yaw: Float, pitch: Float = 0f, roll: Float = 0f, at: Vec3 = Vec3.ZERO) =
        Pose(at, axis(0f, 1f, 0f, yaw) * axis(1f, 0f, 0f, pitch) * axis(0f, 0f, 1f, roll))

    private fun assertHeading(expected: Float, head: Pose, tolerance: Float = 0.1f) {
        val h = assertNotNull(VrPanelPlace.headingDeg(head))
        assertTrue(VrPanelPlace.angleBetween(expected, h) <= tolerance, "expected $expected, got $h")
    }

    @Test
    fun `heading is the yaw whatever the pitch, also straight up, straight down and past the vertical`() {
        for (yaw in listOf(0f, 40f, -90f, 179f, -179f)) {
            for (pitch in listOf(0f, -30f, 60f, 89.9f, 90f, 100f, -90f, -100f)) assertHeading(yaw, head(yaw, pitch))
        }
    }

    @Test
    fun `a tilted head hardly turns the heading`() {
        assertHeading(30f, head(30f, 0f, roll = 45f))
        assertHeading(30f, head(30f, -30f, roll = 20f), tolerance = 3f)
    }

    @Test
    fun `a broken pose has no heading`() {
        assertNull(VrPanelPlace.headingDeg(Pose(Vec3.ZERO, Quat(Float.NaN, 0f, 0f, 1f))))
    }

    @Test
    fun `the panel is level, faces the viewer and sits low in the heading`() {
        val eye = Vec3(1f, 0.4f, -2f)
        val s = VrPanelPlace(90f, eye).surface
        val d = s.pose.position - eye
        assertEquals(VrPanelPlace.DISTANCE_M, d.length(), 1e-3f)
        assertEquals(90f, Math.toDegrees(atan2(-d.x, -d.z).toDouble()).toFloat(), 0.1f)
        assertEquals(-15f, Math.toDegrees(asin(d.y / d.length()).toDouble()).toFloat(), 0.1f)
        assertEquals(0f, s.pose.transformDirection(Vec3(1f, 0f, 0f)).y, 1e-4f, "no roll")
        assertEquals(1f, s.normalAt(0.5f, 0.5f).dot((eye - s.pose.position).normalized()), 1e-3f)
        // The whole panel stays at or below eye level, the bar (its lower part) well below it.
        fun pitch(v: Float) = (s.pointAt(0.5f, v) - eye).let { Math.toDegrees(asin(it.y / it.length()).toDouble()) }
        assertEquals(0.0, pitch(0f), 1.0)
        assertTrue(pitch(0.6f) < -17.0 && pitch(1f) > -31.0, "bar ${pitch(0.6f)} .. ${pitch(1f)}")
    }

    @Test
    fun `it is placed at each show and keeps the last direction without a head pose`() {
        val p = VrPanelPlacer()
        p.placeAt(null, fallbackYawDeg = 20f)
        assertEquals(20f, p.place.yawDeg, 1e-3f)
        assertTrue(p.onShown(head(25f), alreadyVisible = false))
        assertEquals(25f, p.place.yawDeg, 0.1f)
        assertTrue(p.onShown(null, alreadyVisible = false))
        assertEquals(25f, p.place.yawDeg, 0.1f)
    }

    @Test
    fun `the bar takes the place of a closed menu unless that was off the view`() {
        val p = VrPanelPlacer()
        p.placeAt(head(0f))
        assertFalse(p.onShown(head(15f), alreadyVisible = true))
        assertEquals(0f, p.place.yawDeg, 0.1f)
        assertTrue(p.onShown(head(30f), alreadyVisible = true))
        assertEquals(30f, p.place.yawDeg, 0.1f)
    }

    @Test
    fun `it moves only after the viewer has looked away for a while`() {
        val p = VrPanelPlacer()
        p.placeAt(head(0f))
        assertFalse(p.update(head(54f), false, 0), "below the threshold")
        assertFalse(p.update(head(54f), false, 5_000))
        assertFalse(p.update(head(60f), false, 6_000), "starts counting")
        assertFalse(p.update(head(50f), false, 6_300), "between the thresholds the count goes on")
        assertTrue(p.update(head(60f), false, 6_600))
        assertEquals(60f, p.place.yawDeg, 0.1f)
        assertFalse(p.update(head(60f), false, 9_000), "in front again")
    }

    @Test
    fun `a glance and a held trigger do not move it`() {
        val p = VrPanelPlacer()
        p.placeAt(head(0f))
        assertFalse(p.update(head(80f), false, 0))
        assertFalse(p.update(head(40f), false, 300), "back within the inner threshold")
        assertFalse(p.update(head(80f), false, 700), "a new count")
        assertFalse(p.update(head(80f), false, 1_200))
        assertFalse(p.update(head(80f), held = true, nowMs = 5_000))
        assertTrue(p.update(head(80f), held = false, nowMs = 5_100))
    }

    @Test
    fun `directions wrap at the back`() {
        assertEquals(20f, VrPanelPlace.angleBetween(170f, -170f), 1e-3f)
        assertEquals(180f, VrPanelPlace.angleBetween(90f, -90f), 1e-3f)
        val p = VrPanelPlacer()
        p.placeAt(head(170f))
        assertFalse(p.update(head(-170f), false, 0))
        assertFalse(p.update(head(-170f), false, 10_000), "20 degrees apart, not 340")
        assertFalse(p.update(head(-130f), false, 11_000))
        assertTrue(p.update(head(-130f), false, 11_700))
        assertEquals(-130f, p.place.yawDeg, 0.1f)
    }
}

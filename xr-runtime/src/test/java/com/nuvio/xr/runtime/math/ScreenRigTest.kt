package com.nuvio.xr.runtime.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenRigTest {

    private fun near(expected: Float, actual: Float, eps: Float = 1e-4f, what: String = "") =
        assertTrue(abs(expected - actual) <= eps, "$what expected $expected, got $actual")

    private fun near(expected: Vec3, actual: Vec3, eps: Float = 1e-4f, what: String = "") {
        near(expected.x, actual.x, eps, "$what.x")
        near(expected.y, actual.y, eps, "$what.y")
        near(expected.z, actual.z, eps, "$what.z")
    }

    private fun rig(
        distance: Float = 2.5f, width: Float = 2.4f, height: Float = 0f, tilt: Float = 0f, yaw: Float = 0f,
        curve: Float = 0f,
    ) = ScreenRig(ScreenRigSettings(distance, width, height, tilt, yaw, curve))

    // --- pose composition ---

    @Test
    fun `default screen is straight ahead, facing the viewer`() {
        val s = rig().screen
        near(Vec3(0f, 0f, -2.5f), s.pose.position)
        near(Vec3(0f, 0f, 1f), s.normalAt(0.5f, 0.5f))
        assertEquals(0f, s.radius)
        near(2.4f / (16f / 9f), s.height)
    }

    @Test
    fun `yaw orbits to the left, tilt up, height raises the pivot, screen keeps facing the pivot`() {
        near(Vec3(-2.5f, 0f, 0f), rig(yaw = 90f).screenPose.position, what = "yaw")
        val t = Math.toRadians(30.0).toFloat()
        near(Vec3(0f, 2.5f * sin(t), -2.5f * cos(t)), rig(tilt = 30f).screenPose.position, what = "tilt")
        near(Vec3(0f, 0.4f, -2.5f), rig(height = 0.4f).screenPose.position, what = "height")
        for ((tilt, yaw) in listOf(30f to 45f, -60f to -120f, 90f to 10f)) {
            val r = rig(height = 0.3f, tilt = tilt, yaw = yaw)
            val pivot = Vec3(0f, 0.3f, 0f)
            val toPivot = (pivot - r.screenPose.position).normalized()
            near(toPivot, r.screen.normalAt(0.5f, 0.5f), what = "normal t=$tilt y=$yaw")
            near(2.5f, (r.screenPose.position - pivot).length(), what = "distance")
        }
    }

    // --- curvature ---

    @Test
    fun `curvature is distance over radius, 1 centres the cylinder on the pivot`() {
        assertEquals(0f, rig(curve = 0f).radius)
        near(2.5f / 0.5f, rig(curve = 0.5f).radius)
        val centred = rig(curve = 1f, height = 0.2f, tilt = 20f, yaw = -30f)
        near(2.5f, centred.radius)
        near(Vec3(0f, 0.2f, 0f), centred.screen.cylinderCenter, what = "axis through the pivot")
        near(2.4f / 2.5f, centred.screen.centralAngle)
    }

    @Test
    fun `very wide curved screens are capped at a 180 degree arc`() {
        val r = rig(distance = 2f, width = 30f, curve = 1f)
        near(30f / PI.toFloat(), r.radius)
        near(PI.toFloat(), r.screen.centralAngle)
    }

    @Test
    fun `curved surface keeps arc length, edges come towards the viewer`() {
        val s = rig(curve = 1f).screen
        val left = s.pointAt(0f, 0.5f)
        val right = s.pointAt(1f, 0.5f)
        assertTrue(left.z > s.pose.position.z && right.z > s.pose.position.z)
        near(-right.x, left.x)
        // Every surface point is at the radius from the axis.
        for (u in listOf(0f, 0.25f, 0.5f, 1f)) {
            val p = s.pointAt(u, 0.3f)
            val c = s.cylinderCenter
            near(s.radius, sqrt((p.x - c.x) * (p.x - c.x) + (p.z - c.z) * (p.z - c.z)), what = "radius at u=$u")
        }
    }

    @Test
    fun `cylinder layer accounts for the edge border like the quad size`() {
        val border = LayerMath.fitBorderedLayer(1920, 1080, 16f / 9f, 4096, 4096, LayerMath.EDGE_BORDER_PX)
        val s = rig(curve = 1f).screen
        val c = s.cylinderLayer(border.scaleX, border.scaleY)
        near(s.radius, c.radius)
        near(s.centralAngle * border.scaleX, c.centralAngle, 1e-6f)
        near(s.width * border.scaleX / (s.height * border.scaleY), c.aspectRatio, 1e-5f)
        // OpenXR height = radius * centralAngle / aspectRatio = scene height * border scale (as for quads).
        near(s.height * border.scaleY, c.radius * c.centralAngle / c.aspectRatio, 1e-5f)
        // Arc length covered = width * scaleX.
        near(s.width * border.scaleX, c.radius * c.centralAngle, 1e-5f)
        assertEquals(RigSurface.Companion.CylinderLayer(0f, 0f, 0f), RigSurface.cylinderLayerFor(1f, 1f, 0f, 1f, 1f))
    }

    @Test
    fun `native cylinder centre formula matches the quaternion rotation`() {
        // Transcription of layer_math.h CylinderCenter (keep identical).
        fun native(p: Vec3, q: Quat, r: Float) = Vec3(
            p.x + r * 2f * (q.x * q.z + q.w * q.y),
            p.y + r * 2f * (q.y * q.z - q.w * q.x),
            p.z + r * (1f - 2f * (q.x * q.x + q.y * q.y)),
        )
        for ((tilt, yaw) in listOf(0f to 0f, 30f to 45f, -80f to 170f, 10f to -90f)) {
            val r = rig(curve = 0.7f, tilt = tilt, yaw = yaw, height = -0.5f)
            for (rect in listOf(UvRect.FULL, UvRect(0.1f, 0.8f, 0.6f, 0.95f))) {
                val s = r.surface(rect, 0.03f)
                near(s.cylinderCenter, native(s.pose.position, s.pose.orientation, s.radius), 1e-4f, "t=$tilt y=$yaw")
            }
        }
    }

    @Test
    fun `poseAt lies on the surface, offset along the normal, facing it`() {
        val s = rig(curve = 1f, yaw = 25f).screen
        val p = s.poseAt(0.9f, 0.3f, 0.004f)
        near(s.pointAt(0.9f, 0.3f) + s.normalAt(0.9f, 0.3f) * 0.004f, p.position)
        near(s.normalAt(0.9f, 0.3f), p.transformDirection(Vec3(0f, 0f, 1f)))
    }

    // --- layers: rect + raise ---

    @Test
    fun `sub rect of the unraised screen lies on the screen`() {
        val rect = UvRect(0.1f, 0.7f, 0.5f, 0.9f)
        for (curve in listOf(0f, 0.6f, 1f)) {
            val r = rig(curve = curve, tilt = 15f, yaw = 20f)
            val sub = r.surface(rect, 0f)
            for ((u, v) in listOf(0f to 0f, 1f to 1f, 0.5f to 0.5f, 0.3f to 0.8f)) {
                val (pu, pv) = rect.toParent(u, v)
                near(r.screen.pointAt(pu, pv), sub.pointAt(u, v), 1e-4f, "curve=$curve ($u,$v)")
            }
        }
    }

    @Test
    fun `raised flat layer moves along the normal with the same size`() {
        val r = rig(tilt = 10f, yaw = 5f)
        val raised = r.surface(UvRect.FULL, ScreenRig.CONTROLS_RAISE_M)
        near(r.screen.pose.position + r.screen.normalAt(0.5f, 0.5f) * ScreenRig.CONTROLS_RAISE_M, raised.pose.position)
        near(r.screen.width, raised.width)
        assertEquals(0f, raised.radius)
    }

    @Test
    fun `raised curved layer is concentric and covers the same angles`() {
        val r = rig(curve = 0.8f, yaw = -15f)
        val rect = UvRect(0.6f, 0.1f, 0.95f, 0.3f)
        val sub = r.surface(rect, ScreenRig.SUBTITLE_RAISE_M)
        near(r.radius - ScreenRig.SUBTITLE_RAISE_M, sub.radius)
        // Same axis: the centres differ only along the axis (local Y of the rig).
        val offset = r.screenPose.inverseTransformDirection(sub.cylinderCenter - r.screen.cylinderCenter)
        near(0f, offset.x, what = "axis x")
        near(0f, offset.z, what = "axis z")
        val frame = Pose(r.screen.cylinderCenter, r.screenPose.orientation)
        fun angle(p: Vec3) = frame.inverseTransformPoint(p).let { atan2(it.x, -it.z) }
        for (u in listOf(0f, 0.5f, 1f)) {
            val (pu, pv) = rect.toParent(u, 0.5f)
            near(angle(r.screen.pointAt(pu, pv)), angle(sub.pointAt(u, 0.5f)), 1e-4f, "angle at u=$u")
        }
    }

    // --- ray hits ---

    @Test
    fun `rays from the eye hit the aimed uv on flat and curved screens (round trip)`() {
        val eye = Vec3(0.03f, 0.05f, 0.02f)
        for (curve in listOf(0f, 0.5f, 1f)) {
            for ((tilt, yaw) in listOf(0f to 0f, 35f to -40f)) {
                val r = rig(curve = curve, tilt = tilt, yaw = yaw)
                for (s in listOf(r.screen, r.surface(UvRect(0.2f, 0.75f, 0.8f, 1f), ScreenRig.CONTROLS_RAISE_M))) {
                    for ((u, v) in listOf(0.5f to 0.5f, 0f to 0f, 1f to 1f, 0.999f to 0.001f, 0.25f to 0.6f)) {
                        val hit = assertNotNull(s.intersect(Ray.through(eye, s.pointAt(u, v))), "c=$curve ($u,$v)")
                        near(u, hit.u, 1e-3f, "u c=$curve t=$tilt")
                        near(v, hit.v, 1e-3f, "v c=$curve t=$tilt")
                        assertTrue(hit.inside || u == 0f || u == 1f || v == 0f || v == 1f)
                        near(s.pointAt(u, v), hit.point, 1e-3f)
                    }
                }
            }
        }
    }

    @Test
    fun `flat surface hit equals QuadHitTest`() {
        val s = rig(tilt = 12f).screen
        val ray = Ray.through(Vec3(0.2f, -0.3f, -0.1f), s.pointAt(0.7f, 0.2f))
        assertEquals(QuadHitTest.intersect(ray, s.pose, s.width, s.height), s.intersect(ray))
    }

    @Test
    fun `misses - off the section, above, parallel, away`() {
        val curved = rig(curve = 1f).screen
        // Aimed beyond the right edge: hit on the cylinder, outside the section, u > 1 (drags keep going).
        val off = assertNotNull(curved.intersect(Ray(Vec3.ZERO, Vec3(sin(1.2f), 0f, -cos(1.2f)))))
        assertFalse(off.inside)
        assertTrue(off.u > 1f)
        // Above the top edge.
        val above = assertNotNull(curved.intersect(Ray(Vec3.ZERO, Vec3(0f, 1f, -1f))))
        assertFalse(above.inside)
        assertTrue(above.v < 0f)
        // Parallel to the axis.
        assertNull(curved.intersect(Ray(Vec3.ZERO, Vec3(0f, 1f, 0f))))
        // Flat screen, ray pointing away.
        assertNull(rig().screen.intersect(Ray(Vec3.ZERO, Vec3(0f, 0f, 1f))))
        // Curved, looking backwards from inside: meets the back of the cylinder, never the section.
        val back = assertNotNull(curved.intersect(Ray(Vec3.ZERO, Vec3(0f, 0f, 1f))))
        assertFalse(back.inside)
    }

    @Test
    fun `back faces - only with twoSided`() {
        val flat = rig().screen
        val behind = Ray(Vec3(0f, 0f, -4f), Vec3(0f, 0f, 1f))
        assertNull(flat.intersect(behind))
        assertTrue(assertNotNull(flat.intersect(behind, twoSided = true)).inside)

        val curved = rig(curve = 1f).screen
        // From outside, behind the screen, looking at its back (convex side).
        val outside = Ray(Vec3(0.1f, 0f, -4f), Vec3(0f, 0f, 1f))
        val oneSided = assertNotNull(curved.intersect(outside))
        assertFalse(oneSided.inside, "one-sided ignores the back face (hit is the far side of the cylinder)")
        val twoSided = assertNotNull(curved.intersect(outside, twoSided = true))
        assertTrue(twoSided.inside)
        near(-2.5f, twoSided.point.z, 0.01f)
    }

    // --- content fit and settings model ---

    @Test
    fun `content rect letterboxes and pillarboxes`() {
        val scope = ScreenRig.fitContent(2.39f, 16f / 9f)
        near(0f, scope.u0); near(1f, scope.u1)
        near((1f - (16f / 9f) / 2.39f) / 2f, scope.v0)
        val fourThree = ScreenRig.fitContent(4f / 3f, 16f / 9f)
        near(0.125f, fourThree.u0); near(0.875f, fourThree.u1); near(0f, fourThree.v0)
        assertEquals(UvRect.FULL, ScreenRig.fitContent(0f, 16f / 9f))
    }

    @Test
    fun `settings clamp, wrap and survive persistence`() {
        val wild = ScreenRigSettings(
            distanceM = 0.1f, widthM = 100f, heightM = Float.NaN, tiltDeg = 120f, yawDeg = 270f, curvature = 3f,
        ).clamped()
        assertEquals(ScreenRigSettings.MIN_DISTANCE_M, wild.distanceM)
        assertEquals(ScreenRigSettings.MAX_WIDTH_M, wild.widthM)
        assertEquals(0f, wild.heightM)
        assertEquals(90f, wild.tiltDeg)
        assertEquals(-90f, wild.yawDeg)
        assertEquals(1f, wild.curvature)
        assertEquals(180f, ScreenRigSettings.wrapDegrees(-180f))

        val s = ScreenRigSettings(3f, 2f, 0.2f, -10f, 30f, 0.4f, 2f)
        assertEquals(s, ScreenRigSettings.fromPersisted(s.toPersisted()))
        assertEquals(ScreenRigSettings.DEFAULT, ScreenRigSettings.fromPersisted(emptyMap()))

        val diag = ScreenRigSettings().withDiagonal(2.54f)
        near(2.54f, diag.diagonalM, 1e-4f)
    }
}

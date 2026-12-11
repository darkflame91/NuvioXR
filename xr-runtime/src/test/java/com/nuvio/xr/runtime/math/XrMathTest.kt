package com.nuvio.xr.runtime.math

import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrMathTest {

    private fun assertVec(expected: Vec3, actual: Vec3, eps: Float = 1e-4f) {
        assertEquals(expected.x, actual.x, eps, "x of $actual")
        assertEquals(expected.y, actual.y, eps, "y of $actual")
        assertEquals(expected.z, actual.z, eps, "z of $actual")
    }

    @Test
    fun `quaternion rotates about the axis by the right-hand rule`() {
        val yaw90 = Quat.fromAxisAngle(Vec3(0f, 1f, 0f), (PI / 2).toFloat())
        // Forward (-Z) turned 90 degrees left (counter-clockwise seen from above) points to -X.
        assertVec(Vec3(-1f, 0f, 0f), yaw90.rotate(Vec3.FORWARD))
        assertVec(Vec3.FORWARD, (yaw90 * yaw90.conjugate()).rotate(Vec3.FORWARD))
    }

    @Test
    fun `pose transforms round-trip`() {
        val pose = Pose(Vec3(1f, 2f, -3f), Quat.fromAxisAngle(Vec3(1f, 1f, 0f), 0.7f))
        val p = Vec3(0.3f, -0.2f, 0.5f)
        assertVec(p, pose.inverseTransformPoint(pose.transformPoint(p)))
    }

    @Test
    fun `ray from the origin hits the centre of a quad straight ahead`() {
        val quad = Pose(Vec3(0f, 0f, -2f))
        val hit = assertNotNull(QuadHitTest.intersect(Ray(Vec3.ZERO, Vec3.FORWARD), quad, 1.6f, 0.9f))
        assertEquals(0.5f, hit.u, 1e-5f)
        assertEquals(0.5f, hit.v, 1e-5f)
        assertEquals(2f, hit.distance, 1e-5f)
        assertTrue(hit.inside)
        assertEquals(640f, hit.pixelX(1280), 1e-3f)
        assertEquals(360f, hit.pixelY(720), 1e-3f)
    }

    @Test
    fun `u grows to the right and v grows downwards`() {
        val quad = Pose(Vec3(0f, 0f, -2f))
        val topLeft = assertNotNull(QuadHitTest.intersect(Ray.through(Vec3.ZERO, Vec3(-0.7f, 0.4f, -2f)), quad, 1.6f, 0.9f))
        assertTrue(topLeft.u < 0.1f && topLeft.v < 0.1f, "$topLeft")
        val bottomRight = assertNotNull(QuadHitTest.intersect(Ray.through(Vec3.ZERO, Vec3(0.7f, -0.4f, -2f)), quad, 1.6f, 0.9f))
        assertTrue(bottomRight.u > 0.9f && bottomRight.v > 0.9f, "$bottomRight")
    }

    @Test
    fun `pointOnQuad inverts the hit test on a rotated off-centre quad from any origin`() {
        val quad = Pose(Vec3(0.4f, 1.2f, -1.7f), Quat.fromAxisAngle(Vec3(0.2f, 1f, 0.1f), 0.5f))
        val origin = Vec3(0.18f, -0.3f, -0.15f)
        for ((u, v) in listOf(0.1f to 0.2f, 0.5f to 0.5f, 0.93f to 0.71f)) {
            val target = QuadHitTest.pointOnQuad(quad, 1.6f, 0.9f, u, v)
            val hit = assertNotNull(QuadHitTest.intersect(Ray.through(origin, target), quad, 1.6f, 0.9f))
            assertEquals(u, hit.u, 1e-4f)
            assertEquals(v, hit.v, 1e-4f)
            assertVec(target, hit.point)
        }
    }

    @Test
    fun `hits beside the quad are reported as outside, not dropped`() {
        val quad = Pose(Vec3(0f, 0f, -2f))
        val hit = assertNotNull(QuadHitTest.intersect(Ray.through(Vec3.ZERO, Vec3(1.2f, 0f, -2f)), quad, 1.6f, 0.9f))
        assertFalse(hit.inside)
        assertTrue(hit.u > 1f)
    }

    @Test
    fun `no hit when pointing away, parallel, or from behind a one-sided quad`() {
        val quad = Pose(Vec3(0f, 0f, -2f))
        assertNull(QuadHitTest.intersect(Ray(Vec3.ZERO, Vec3(0f, 0f, 1f)), quad, 1.6f, 0.9f))
        assertNull(QuadHitTest.intersect(Ray(Vec3.ZERO, Vec3(1f, 0f, 0f)), quad, 1.6f, 0.9f))
        val behind = Ray(Vec3(0f, 0f, -3f), Vec3(0f, 0f, 1f))
        assertNull(QuadHitTest.intersect(behind, quad, 1.6f, 0.9f))
        assertNotNull(QuadHitTest.intersect(behind, quad, 1.6f, 0.9f, twoSided = true))
    }

    @Test
    fun `aim pose forward ray points along local -Z`() {
        val aim = Pose(Vec3(0.2f, -0.3f, 0f), Quat.fromAxisAngle(Vec3(1f, 0f, 0f), (PI / 2).toFloat()))
        // Pitched up 90 degrees: forward becomes +Y.
        assertVec(Vec3(0f, 1f, 0f), aim.forwardRay().direction)
        assertVec(Vec3(0.2f, -0.3f, 0f), aim.forwardRay().origin)
    }
}

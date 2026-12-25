package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.Vec3
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LaserGeometryTest {

    private val out = FloatArray(7)

    private fun pose() = Pose(Vec3(out[0], out[1], out[2]), Quat(out[3], out[4], out[5], out[6]))

    private fun assertVec(expected: Vec3, actual: Vec3, eps: Float = 1e-4f) {
        assertEquals(expected.x, actual.x, eps, "x of $actual")
        assertEquals(expected.y, actual.y, eps, "y of $actual")
        assertEquals(expected.z, actual.z, eps, "z of $actual")
    }

    @Test
    fun `beam lies on the way from origin to end and faces the head`() {
        val origin = Vec3(0.2f, -0.3f, -0.3f)
        val end = Vec3(0.1f, 0.2f, -2.5f)
        val head = Vec3(0f, 0f, 0f)
        assertTrue(LaserGeometry.beam(origin, end, 0.1f, 0.9f, head, out))
        val direction = (end - origin).normalized()
        val pose = pose()
        assertVec(origin + direction * 0.5f, pose.position)
        val y = pose.transformDirection(Vec3(0f, 1f, 0f))
        assertVec(direction, y)
        val face = pose.transformDirection(Vec3(0f, 0f, 1f))
        assertEquals(0f, face.dot(y), 1e-4f)
        // The face points towards the head (positive component along the perpendicular to the beam).
        assertTrue(face.dot(head - pose.position) > 0f)
        assertEquals(1f, face.length(), 1e-4f)
    }

    @Test
    fun `degenerate head position still gives a perpendicular face`() {
        for ((origin, end) in listOf(Vec3(0f, 0f, -1f) to Vec3(0f, 0f, -2f), Vec3(0f, 0f, 0f) to Vec3(0f, 1f, 0f),
            Vec3(0f, 0f, 0f) to Vec3(1f, 0f, 0f))) {
            assertTrue(LaserGeometry.beam(origin, end, 0f, 1f, null, out))
            val y = pose().transformDirection(Vec3(0f, 1f, 0f))
            val face = pose().transformDirection(Vec3(0f, 0f, 1f))
            assertVec((end - origin).normalized(), y)
            assertEquals(0f, face.dot(y), 1e-4f)
            assertEquals(1f, face.length(), 1e-4f)
        }
    }

    @Test
    fun `a beam without length leaves the last pose`() {
        val before = out.copyOf()
        assertFalse(LaserGeometry.beam(Vec3(1f, 1f, 1f), Vec3(1f, 1f, 1f), 0f, 1f, null, out))
        assertContentEquals(before, out)
    }

    @Test
    fun `rotation reproduces every branch`() {
        val bases = listOf(
            Triple(Vec3(1f, 0f, 0f), Vec3(0f, 1f, 0f), Vec3(0f, 0f, 1f)),
            Triple(Vec3(1f, 0f, 0f), Vec3(0f, -1f, 0f), Vec3(0f, 0f, -1f)),
            Triple(Vec3(-1f, 0f, 0f), Vec3(0f, 1f, 0f), Vec3(0f, 0f, -1f)),
            Triple(Vec3(-1f, 0f, 0f), Vec3(0f, -1f, 0f), Vec3(0f, 0f, 1f)),
        )
        for ((x, y, z) in bases) {
            LaserGeometry.rotation(x.x, x.y, x.z, y.x, y.y, y.z, z.x, z.y, z.z, out)
            val q = pose().orientation
            assertVec(x, q.rotate(Vec3(1f, 0f, 0f)))
            assertVec(y, q.rotate(Vec3(0f, 1f, 0f)))
            assertVec(z, q.rotate(Vec3(0f, 0f, 1f)))
        }
    }
}

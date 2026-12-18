package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LaserGeometryTest {

    private fun assertVec(expected: Vec3, actual: Vec3, eps: Float = 1e-4f) {
        assertEquals(expected.x, actual.x, eps, "x of $actual")
        assertEquals(expected.y, actual.y, eps, "y of $actual")
        assertEquals(expected.z, actual.z, eps, "z of $actual")
    }

    @Test
    fun `beam runs from origin to end and faces the head`() {
        val origin = Vec3(0.2f, -0.3f, -0.3f)
        val end = Vec3(0.1f, 0.2f, -2.5f)
        val head = Vec3(0f, 0f, 0f)
        val beam = assertNotNull(LaserGeometry.beam(origin, end, head))
        assertEquals((end - origin).length(), beam.length, 1e-4f)
        assertVec((origin + end) * 0.5f, beam.pose.position)
        val y = beam.pose.transformDirection(Vec3(0f, 1f, 0f))
        assertVec((end - origin).normalized(), y)
        val face = beam.pose.transformDirection(Vec3(0f, 0f, 1f))
        assertEquals(0f, face.dot(y), 1e-4f)
        // The face points towards the head (positive component along the perpendicular to the beam).
        assertTrue(face.dot(head - beam.pose.position) > 0f)
        assertEquals(1f, face.length(), 1e-4f)
    }

    @Test
    fun `degenerate head position still gives a perpendicular face`() {
        val beam = assertNotNull(LaserGeometry.beam(Vec3(0f, 0f, -1f), Vec3(0f, 0f, -2f), Vec3(0f, 0f, 0f)))
        val y = beam.pose.transformDirection(Vec3(0f, 1f, 0f))
        val face = beam.pose.transformDirection(Vec3(0f, 0f, 1f))
        assertVec(Vec3(0f, 0f, -1f), y)
        assertEquals(0f, face.dot(y), 1e-4f)
        assertNotNull(LaserGeometry.beam(Vec3(0f, 0f, 0f), Vec3(0f, 1f, 0f), null))
    }

    @Test
    fun `zero-length beam is null`() {
        assertNull(LaserGeometry.beam(Vec3(1f, 1f, 1f), Vec3(1f, 1f, 1f), null))
    }

    @Test
    fun `fromBasis reproduces every branch`() {
        val bases = listOf(
            Triple(Vec3(1f, 0f, 0f), Vec3(0f, 1f, 0f), Vec3(0f, 0f, 1f)),
            Triple(Vec3(1f, 0f, 0f), Vec3(0f, -1f, 0f), Vec3(0f, 0f, -1f)),
            Triple(Vec3(-1f, 0f, 0f), Vec3(0f, 1f, 0f), Vec3(0f, 0f, -1f)),
            Triple(Vec3(-1f, 0f, 0f), Vec3(0f, -1f, 0f), Vec3(0f, 0f, 1f)),
        )
        for ((x, y, z) in bases) {
            val q = LaserGeometry.fromBasis(x, y, z)
            assertVec(x, q.rotate(Vec3(1f, 0f, 0f)))
            assertVec(y, q.rotate(Vec3(0f, 1f, 0f)))
            assertVec(z, q.rotate(Vec3(0f, 0f, 1f)))
        }
    }
}

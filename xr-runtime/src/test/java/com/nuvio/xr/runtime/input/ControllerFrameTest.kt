package com.nuvio.xr.runtime.input

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ControllerFrameTest {

    private val h = ControllerFrame.HAND_FLOATS

    @Test
    fun `parses both hands from the native layout`() {
        val values = FloatArray(2 * h + ControllerFrame.HEAD_FLOATS)
        // left: active, no pose, Y held, stick left
        values[0] = 1f; values[9] = 0.25f; values[11] = 1f; values[12] = -0.7f; values[13] = 0.1f
        // right: active, pose at (0.1, -0.2, -0.3), identity orientation, trigger 0.8, A held
        values[h] = 1f; values[h + 1] = 1f; values[h + 2] = 0.1f; values[h + 3] = -0.2f; values[h + 4] = -0.3f
        values[h + 8] = 1f; values[h + 9] = 0.8f; values[h + 10] = 1f
        val frame = ControllerFrame.fromArray(values)
        assertTrue(frame.left.active)
        assertFalse(frame.left.poseValid)
        assertFalse(frame.left.tracked)
        assertNull(frame.left.ray())
        assertEquals(0.25f, frame.left.trigger)
        assertFalse(frame.left.primary)
        assertTrue(frame.left.secondary)
        assertEquals(-0.7f, frame.left.stickX)
        assertEquals(0.1f, frame.left.stickY)
        val ray = assertNotNull(frame.right.ray())
        assertEquals(-0.3f, ray.origin.z)
        assertEquals(-1f, ray.direction.z, 1e-6f)
        assertEquals(0.8f, frame.right.trigger)
        assertTrue(frame.right.primary)
        assertFalse(frame.right.secondary)
        assertTrue(frame.right.tracked)
        assertTrue(frame.anyActive)
        assertNull(frame.head) // head block present but not valid
    }

    @Test
    fun `parses the head pose after the hands`() {
        val values = FloatArray(2 * h + ControllerFrame.HEAD_FLOATS)
        val o = 2 * h
        values[o] = 1f; values[o + 1] = 0.05f; values[o + 2] = 1.6f; values[o + 3] = -0.1f; values[o + 7] = 1f; values[o + 8] = 0.064f
        val frame = ControllerFrame.fromArray(values)
        assertEquals(0.064f, frame.eyeDistanceM)
        val head = assertNotNull(frame.head)
        assertEquals(1.6f, head.position.y)
        assertEquals(1f, head.orientation.w)
    }

    @Test
    fun `hands without a head block parse without a head`() {
        val frame = ControllerFrame.fromArray(FloatArray(2 * h).also { it[0] = 1f })
        assertTrue(frame.left.active)
        assertNull(frame.head)
    }

    @Test
    fun `short arrays mean no controllers`() {
        assertEquals(ControllerFrame.NONE, ControllerFrame.fromArray(FloatArray(3)))
        assertEquals(ControllerFrame.NONE, ControllerFrame.fromArray(FloatArray(20)))
    }
}

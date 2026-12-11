package com.nuvio.xr.runtime.input

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ControllerFrameTest {

    @Test
    fun `parses both hands from the native layout`() {
        val values = FloatArray(20)
        // left: active, no pose
        values[0] = 1f; values[9] = 0.25f
        // right: active, pose at (0.1, -0.2, -0.3), identity orientation, trigger 0.8
        values[10] = 1f; values[11] = 1f; values[12] = 0.1f; values[13] = -0.2f; values[14] = -0.3f
        values[18] = 1f; values[19] = 0.8f
        val frame = ControllerFrame.fromArray(values)
        assertTrue(frame.left.active)
        assertFalse(frame.left.poseValid)
        assertNull(frame.left.ray())
        assertEquals(0.25f, frame.left.trigger)
        val ray = assertNotNull(frame.right.ray())
        assertEquals(-0.3f, ray.origin.z)
        assertEquals(-1f, ray.direction.z, 1e-6f)
        assertEquals(0.8f, frame.right.trigger)
        assertTrue(frame.anyActive)
    }

    @Test
    fun `short arrays mean no controllers`() {
        assertEquals(ControllerFrame.NONE, ControllerFrame.fromArray(FloatArray(3)))
    }
}

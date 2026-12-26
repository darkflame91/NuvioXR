package com.nuvio.xr.runtime

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.Vec3
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class XrMovingQuadTest {

    @Test
    fun `places in the native parameters`() {
        val p = XrQuad(1, Pose(Vec3(1f, 2f, 3f), Quat(4f, 5f, 6f, 7f)), 8f, 9f, XrQuad.Content.SOLID,
            color = XrQuad.Rgba(10f, 11f, 12f, 13f), solidShape = XrQuad.SolidShape.CURSOR).nativeParams()
        assertContentEquals(floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f, 7f), p.copyOf(7))
        assertEquals(8f, p[XrMovingQuad.WIDTH])
        assertEquals(9f, p[XrMovingQuad.HEIGHT])
        assertEquals(13f, p[XrMovingQuad.ALPHA])
        assertEquals(2f, p[XrMovingQuad.SHAPE])
        assertEquals(0f, p[XrMovingQuad.ACTIVE])
        assertEquals(XrMovingQuad.PRESSED + 2, p.size)  // the last one is XrQuad.sharpen
        assertEquals(-1f, p.last())
    }
}

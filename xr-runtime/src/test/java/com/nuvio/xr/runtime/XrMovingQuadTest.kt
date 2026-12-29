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

    @Test
    fun `the places are the ones the native side reads`() {
        val body = nativeFunction("nuvio_xr_jni.cpp", "Java_com_nuvio_xr_runtime_XrNative_nativeSetQuad")
        fun index(field: String, buffer: String = "p") =
            Regex("""quad\.${Regex.escape(field)} = [^;]*?\b$buffer\[(\d+)]""").find(body)!!.groupValues[1].toInt()
        assertEquals(XrMovingQuad.WIDTH, index("width"))
        assertEquals(XrMovingQuad.HEIGHT, index("height"))
        assertEquals(XrMovingQuad.RED, index("color[0]"))
        assertEquals(XrMovingQuad.GREEN, index("color[1]"))
        assertEquals(XrMovingQuad.BLUE, index("color[2]"))
        assertEquals(XrMovingQuad.ALPHA, index("color[3]"))
        val solid = Regex("""GetFloatArrayRegion\(params, (\d+), \d+, s\)""").find(body)!!.groupValues[1].toInt()
        assertEquals(XrMovingQuad.SHAPE, solid + index("solidShape", "s"))
        assertEquals(XrMovingQuad.ACTIVE, solid + index("solidState[0]", "s"))
        assertEquals(XrMovingQuad.PRESSED, solid + index("solidState[1]", "s"))
    }
}

package com.nuvio.xr.runtime.math

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** P5.1: where each projection's picture shows a direction, and the size of the equirectangular layer picture. */
class VrProjectionTest {
    private val front = Vec3(0f, 0f, 1f)
    private val back = Vec3(0f, 0f, -1f)
    private val left = Vec3(-1f, 0f, 0f)
    private val right = Vec3(1f, 0f, 0f)
    private val up = Vec3(0f, 1f, 0f)
    private val down = Vec3(0f, -1f, 0f)

    private fun assertUv(u: Float, v: Float, p: VrProjection, d: Vec3) {
        val uv = assertNotNull(VrProjectionMath.sourceUv(p, d.normalized()), "$p $d")
        assertEquals(u, uv.first, 2e-3f, "$p u of $d")
        assertEquals(v, uv.second, 2e-3f, "$p v of $d")
    }

    private fun dir(lonDeg: Float, latDeg: Float): Vec3 {
        val lon = Math.toRadians(lonDeg.toDouble()).toFloat()
        val lat = Math.toRadians(latDeg.toDouble()).toFloat()
        return Vec3(sin(lon) * cos(lat), sin(lat), cos(lon) * cos(lat))
    }

    @Test
    fun `equirect pictures are upright, not mirrored, and centred ahead`() {
        for (p in listOf(VrProjection.ERP_360, VrProjection.ERP_180)) assertUv(0.5f, 0.5f, p, front)
        assertUv(0.25f, 0.5f, VrProjection.ERP_360, left)
        assertUv(0.75f, 0.5f, VrProjection.ERP_360, right)
        assertUv(0.0f, 0.5f, VrProjection.ERP_180, left)
        assertUv(1.0f, 0.5f, VrProjection.ERP_180, right)
        assertUv(0.5f, 0.75f, VrProjection.ERP_360, dir(0f, 45f))
        assertNull(VrProjectionMath.sourceUv(VrProjection.ERP_180, back))
        assertNotNull(VrProjectionMath.sourceUv(VrProjection.ERP_360, back))
    }

    @Test
    fun `the layer picture and the equirect source agree everywhere`() {
        // The copy of 360 / 180 pictures is 1:1: a point of the layer shows the same point of the source.
        for (p in listOf(VrProjection.ERP_360, VrProjection.ERP_180)) {
            for (u in listOf(0.01f, 0.3f, 0.5f, 0.9f)) for (v in listOf(0.05f, 0.5f, 0.8f)) {
                assertUv(u, v, p, VrProjectionMath.direction(p, u, v))
            }
        }
    }

    @Test
    fun `fisheye spreads its field of view evenly along the radius`() {
        assertUv(0.5f, 0.5f, VrProjection.FISHEYE_180, front)
        assertUv(0f, 0.5f, VrProjection.FISHEYE_180, left)
        assertUv(0.5f, 1f, VrProjection.FISHEYE_180, up)
        assertUv(0.75f, 0.5f, VrProjection.FISHEYE_180, dir(45f, 0f))
        assertUv(0.5f + 45f / 200f, 0.5f, VrProjection.FISHEYE_200, dir(45f, 0f))
        assertUv(0.5f, 0.5f - 90f / 190f, VrProjection.FISHEYE_190, down)
        assertNotNull(VrProjectionMath.sourceUv(VrProjection.FISHEYE_200, dir(99f, 0f)))
        assertNull(VrProjectionMath.sourceUv(VrProjection.FISHEYE_200, dir(101f, 0f)))
        assertNull(VrProjectionMath.sourceUv(VrProjection.FISHEYE_180, dir(91f, 0f)))
    }

    @Test
    fun `cube faces are where the layouts put them`() {
        // u from the left, v from the bottom. 3x2: right left up / down front back.
        val c = VrProjection.CUBEMAP_3X2
        assertUv(1 / 6f, 0.75f, c, right)
        assertUv(3 / 6f, 0.75f, c, left)
        assertUv(5 / 6f, 0.75f, c, up)
        assertUv(1 / 6f, 0.25f, c, down)
        assertUv(3 / 6f, 0.25f, c, front)
        assertUv(5 / 6f, 0.25f, c, back)
        val row = listOf(right, left, up, down, front, back)
        row.forEachIndexed { i, d -> assertUv((i + 0.5f) / 6f, 0.5f, VrProjection.CUBEMAP_6X1, d) }
        // EAC: left front right / down back up.
        val e = VrProjection.EAC
        assertUv(1 / 6f, 0.75f, e, left)
        assertUv(3 / 6f, 0.75f, e, front)
        assertUv(5 / 6f, 0.75f, e, right)
        assertUv(1 / 6f, 0.25f, e, down)
        assertUv(3 / 6f, 0.25f, e, back)
        assertUv(5 / 6f, 0.25f, e, up)
        // Tangent against equal angles: 22.5 degrees right of the front face's centre.
        assertUv(0.5f + tan(PI.toFloat() / 8f) / 6f, 0.25f, c, dir(22.5f, 0f))
        assertUv(0.5f + 0.5f / 6f, 0.75f, e, dir(22.5f, 0f))
    }

    /** The published inverse (frame position to direction) of each cube layout: ffmpeg vf_v360 cube_to_xyz / eac_to_xyz. */
    private fun reference(p: VrProjection, u: Float, vTop: Float): Vec3 {
        val cols = if (p == VrProjection.CUBEMAP_6X1) 6 else 3
        val rows = 6 / cols
        val col = (u * cols).toInt()
        val row = (vTop * rows).toInt()
        var s = (u * cols - col) * 2f - 1f
        var t = (vTop * rows - row) * 2f - 1f
        val cell = row * cols + col
        if (p == VrProjection.EAC) {
            s = tan(s * PI.toFloat() / 4f)
            t = tan(t * PI.toFloat() / 4f)
        }
        val (x, y, z) = if (p == VrProjection.EAC) when (cell) {
            0 -> Triple(-1f, t, s)
            1 -> Triple(s, t, 1f)
            2 -> Triple(1f, t, -s)
            3 -> Triple(-t, 1f, -s)
            4 -> Triple(-t, -s, -1f)
            else -> Triple(-t, -1f, s)
        } else when (cell) {
            0 -> Triple(1f, t, -s)
            1 -> Triple(-1f, t, s)
            2 -> Triple(s, -1f, t)
            3 -> Triple(s, 1f, -t)
            4 -> Triple(s, t, 1f)
            else -> Triple(-s, t, -1f)
        }
        val n = sqrt(x * x + y * y + z * z)
        return Vec3(x / n, -y / n, z / n)  // y down there
    }

    @Test
    fun `cube layouts invert the published mapping`() {
        for (p in listOf(VrProjection.CUBEMAP_3X2, VrProjection.CUBEMAP_6X1, VrProjection.EAC)) {
            for (i in 0 until 48) for (j in 0 until 32) {
                val u = (i + 0.5f) / 48f
                val v = (j + 0.5f) / 32f
                assertUv(u, 1f - v, p, reference(p, u, v))
            }
        }
    }

    @Test
    fun `layer picture sizes keep the source's texels up to the cap`() {
        fun size(p: VrProjection, w: Int, h: Int) = VrProjectionMath.layerSize(p, w, h).let { it.width to it.height }
        assertEquals(3840 to 1920, size(VrProjection.ERP_360, 3840, 1920))
        assertEquals(1920 to 1920, size(VrProjection.ERP_180, 1920, 1920))
        assertEquals(6144 to 3072, size(VrProjection.ERP_360, 8192, 4096))
        assertEquals(3072 to 3072, size(VrProjection.ERP_180, 4096, 4096))
        assertEquals(1920 to 1728, size(VrProjection.FISHEYE_200, 1920, 1920))
        assertEquals(4096 to 2048, size(VrProjection.EAC, 3072, 2048))
        assertEquals(4096 to 2048, size(VrProjection.CUBEMAP_6X1, 6144, 1024))
        assertEquals(0 to 0, size(VrProjection.ERP_360, 0, 0))
    }

    @Test
    fun `stereo pictures are capped at 4096x2048 texels per eye, smaller ones unchanged`() {
        fun size(p: VrProjection, w: Int, h: Int, stereo: Boolean = true) =
            VrProjectionMath.layerSize(p, w, h, stereo).let { it.width to it.height }
        assertEquals(4096 to 2048, size(VrProjection.ERP_360, 5760, 2880))  // 5760x5760 top-bottom
        assertEquals(5760 to 2880, size(VrProjection.ERP_360, 5760, 2880, stereo = false))
        assertEquals(3840 to 1920, size(VrProjection.ERP_360, 3840, 1920))  // 3840x3840 top-bottom
        assertEquals(2880 to 2880, size(VrProjection.ERP_180, 2880, 2880))  // 5760x2880 VR180
        assertEquals(2896 to 2896, size(VrProjection.ERP_180, 4096, 4096))  // aspect kept
        assertEquals(1920 to 1728, size(VrProjection.FISHEYE_200, 1920, 1920))
    }

    @Test
    fun `only pictures above about 5760x2880 count as very large`() {
        for ((w, h) in listOf(1920 to 1080, 3840 to 2160, 3840 to 3840, 4096 to 4096, 5760 to 2880)) {
            assertFalse(VrProjectionMath.veryLarge(w, h), "${w}x$h")
        }
        for ((w, h) in listOf(6144 to 3072, 7680 to 3840, 8192 to 4096, 5760 to 5760)) {
            assertTrue(VrProjectionMath.veryLarge(w, h), "${w}x$h")
        }
    }

    @Test
    fun `names parse`() {
        assertEquals(VrProjection.ERP_180, VrProjection.parse("180"))
        assertEquals(VrProjection.ERP_360, VrProjection.parse(" VR360 "))
        assertEquals(VrProjection.FISHEYE_190, VrProjection.parse("fisheye190"))
        assertEquals(VrProjection.CUBEMAP_6X1, VrProjection.parse("cubemap_6x1"))
        assertNull(VrProjection.parse("flat"))
    }

    @Test
    fun `native constants match`() {
        val h = File("src/main/cpp/layer_math.h").readText()
        for ((name, p) in listOf("kErp360" to VrProjection.ERP_360, "kErp180" to VrProjection.ERP_180, "kFisheye" to VrProjection.FISHEYE_200,
            "kCube3x2" to VrProjection.CUBEMAP_3X2, "kCube6x1" to VrProjection.CUBEMAP_6X1, "kEac" to VrProjection.EAC)) {
            assertTrue("$name = ${p.nativeValue}," in h, name)
        }
        assertTrue("kMaxStereoSpherePixels = 4096 * 2048;" in h && VrProjectionMath.MAX_STEREO_PIXELS == 4096L * 2048L)
        assertTrue("kSpherePxPerDeg = 6144.0f / 360.0f" in h && abs(VrProjectionMath.MAX_PX_PER_DEG - 6144f / 360f) < 1e-6f)
    }
}

package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.input.PanelHitMapper.Target
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.QuadHit
import com.nuvio.xr.runtime.math.Ray
import com.nuvio.xr.runtime.math.RigSurface
import com.nuvio.xr.runtime.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PanelHitMapperTest {

    private fun hit(u: Float, v: Float) = QuadHit(u, v, 1f, Vec3.ZERO, u in 0f..1f && v in 0f..1f)

    @Test
    fun `inside hit maps linearly to pixels`() {
        val t = assertIs<Target.Inside>(PanelHitMapper.map(hit(0.25f, 0.5f), 1920, 1080))
        assertEquals(480f, t.x)
        assertEquals(540f, t.y)
    }

    @Test
    fun `edges clamp to the last pixel`() {
        val t = assertIs<Target.Inside>(PanelHitMapper.map(hit(1f, 1f), 1920, 1080))
        assertEquals(1919f, t.x)
        assertEquals(1079f, t.y)
    }

    @Test
    fun `outside hit is clamped with its overshoot`() {
        val t = assertIs<Target.Outside>(PanelHitMapper.map(hit(0.5f, 1.1f), 1000, 500))
        assertEquals(500f, t.x)
        assertEquals(499f, t.y)
        assertEquals(0.1f, t.overshoot, 1e-5f)
        val left = assertIs<Target.Outside>(PanelHitMapper.map(hit(-0.3f, 0.5f), 1000, 500))
        assertEquals(0f, left.x)
        assertEquals(0.3f, left.overshoot, 1e-5f)
    }

    @Test
    fun `null, non-finite and empty panels are a miss`() {
        assertEquals(Target.Miss, PanelHitMapper.map(null, 100, 100))
        assertEquals(Target.Miss, PanelHitMapper.map(hit(Float.NaN, 0.5f), 100, 100))
        assertEquals(Target.Miss, PanelHitMapper.map(hit(0.5f, Float.POSITIVE_INFINITY), 100, 100))
        assertEquals(Target.Miss, PanelHitMapper.map(hit(0.5f, 0.5f), 0, 100))
    }

    @Test
    fun `curved surface hit round-trips through pointAt`() {
        val surface = RigSurface(Pose(Vec3(0f, 0f, -2.5f)), 2.4f, 1.35f, 2.5f)
        val head = Vec3(0f, 0f, 0f)
        for ((u, v) in listOf(0.5f to 0.5f, 0.1f to 0.8f, 0.9f to 0.2f)) {
            val h = surface.intersect(Ray.through(head, surface.pointAt(u, v)))
            val t = assertIs<Target.Inside>(PanelHitMapper.map(h, 1920, 1080))
            assertEquals(u * 1920, t.x, 0.5f)
            assertEquals(v * 1080, t.y, 0.5f)
        }
    }

    @Test
    fun `slop for one degree at the default rig is about 35 px`() {
        val px = PanelHitMapper.slopPxForAngle(1f, 2.5f, 2.4f, 1920)
        assertTrue(px in 34f..36f, "got $px")
        assertEquals(0f, PanelHitMapper.slopPxForAngle(1f, 2.5f, 0f, 1920))
    }
}

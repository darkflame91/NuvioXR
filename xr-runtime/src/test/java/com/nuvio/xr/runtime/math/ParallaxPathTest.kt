package com.nuvio.xr.runtime.math

import com.nuvio.xr.runtime.XrQuad
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/**
 * P3.6: nothing between the file and the eye scales, swaps or shifts the parallax of a film. A point with a known place in each
 * eye's picture goes the whole way: packed frame -> source region -> the eye's layer (copied 1:1) -> screen surface with the
 * eye's own pose -> rays from both eyes, whose crossing must lie where plain geometry puts it.
 */
class ParallaxPathTest {
    private val eyes = 0.063f

    /** Where the packing puts the point [x] (share of an eye's picture, from its left) of [eye]: u in the whole frame. */
    private fun packedU(packing: StereoPacking, eye: Int, x: Float) = if (packing.sideBySide) (x + eye) / 2f else x

    /** The eye's region covers this part of the frame vertically (v = 0 at the bottom): top half = left eye. */
    private fun ownRows(packing: StereoPacking, eye: Int) = when {
        !packing.topBottom -> 0f..1f
        eye == 0 -> 0.5f..1f
        else -> 0f..0.5f
    }

    /** Horizontal place on the retina plane (tangent of the angle) of the point for [eye] through the film's own layer. */
    private fun rayTo(quad: XrQuad, surface: RigSurface, rect: UvRect, eye: Int, frameU: Float): Pair<Vec3, Vec3> {
        val local = (frameU - rect.u0) / rect.width  // the copy pass: the region fills the layer from edge to edge
        val shown = surface.copy(pose = quad.eyePose(eye))
        val from = Vec3((eye - 0.5f) * eyes, 0f, 0f)
        return from to shown.pointAt(local, 0.5f)
    }

    /** Depth (metres in front of the viewer) at which the two rays are closest in the horizontal plane. */
    private fun depth(left: Pair<Vec3, Vec3>, right: Pair<Vec3, Vec3>): Float {
        val a = (left.second.x - left.first.x) / -left.second.z
        val b = (right.second.x - right.first.x) / -right.second.z
        return eyes / (a - b)
    }

    @Test
    fun `every packing gives each eye its own whole picture and the film's full parallax`() {
        val screens = listOf(
            ScreenRigSettings(distanceM = 5.25f, widthM = 6.641405f, curvature = 0f),
            ScreenRigSettings(distanceM = 5.25f, widthM = 6.641405f, curvature = 0.2f),
            ScreenRigSettings(),
        )
        for (screen in screens) {
            val surface = ScreenRig(screen).surface(UvRect.FULL)
            for (packing in StereoPacking.entries.filter { it != StereoPacking.MONO }) for (swapped in listOf(false, true)) {
                val layout = StereoLayout(packing, swapped)
                val rects = StereoMath.eyeRects(layout)
                val quad = XrQuad(1, Pose.IDENTITY, 1f, 1f, stereo = layout).onSurface(surface)
                for (parallax in listOf(-0.03f, -0.01f, 0f, 0.004f, 0.009f)) {
                    // swapEyes = the file has the eyes the wrong way round: the left eye's picture lies in the second half.
                    val rays = (0..1).map { eye ->
                        val rect = if (eye == 0) rects.first else rects.second
                        val half = if (swapped && packing != StereoPacking.FRAME_SEQUENTIAL) 1 - eye else eye
                        assertEquals(ownRows(packing, half), rect.v0..rect.v1)
                        rayTo(quad, surface, rect, eye, packedU(packing, half, 0.5f + (eye - 0.5f) * parallax))
                    }
                    val onScreen = parallax * surface.width  // metres
                    val z = -surface.pointAt(0.5f, 0.5f).z
                    val expected = z * eyes / (eyes - onScreen)
                    val got = depth(rays[0], rays[1])
                    assertTrue(abs(got - expected) < expected * 0.01f, "$packing swapped=$swapped $parallax: $got m, expected $expected m")
                }
            }
        }
    }
}

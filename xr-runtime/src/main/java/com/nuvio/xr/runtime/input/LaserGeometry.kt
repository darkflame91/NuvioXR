package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * P2.5b laser beam (ARCHITECTURE-input.md §5.9.1): a thin flat quad from the aim origin to the hit point, turned about
 * its own axis so its face points at the head (a flat strip seen edge-on would vanish). Pure (JVM-tested).
 */
object LaserGeometry {

    /** Pose and length of the beam quad: local +Y along the beam, local +Z (the face) towards [head]. */
    data class Beam(val pose: Pose, val length: Float)

    /** Null when [origin] and [end] coincide. [head] may be null (unknown): the face then points along local +Z of the world-up fallback. */
    fun beam(origin: Vec3, end: Vec3, head: Vec3?): Beam? {
        val along = end - origin
        val length = along.length()
        if (!length.isFinite() || length < 1e-4f) return null
        val y = along * (1f / length)
        val mid = origin + along * 0.5f
        val toHead = (head ?: Vec3.ZERO) - mid
        var z = toHead - y * toHead.dot(y)
        if (z.length() < 1e-4f) {
            // Head on the beam's line (or unknown and degenerate): any face perpendicular to the beam.
            val helper = if (abs(y.y) < 0.9f) Vec3(0f, 1f, 0f) else Vec3(1f, 0f, 0f)
            z = helper - y * helper.dot(y)
        }
        z = z.normalized()
        val x = y.cross(z)
        return Beam(Pose(mid, fromBasis(x, y, z)), length)
    }

    /** Rotation whose columns are the orthonormal right-handed basis [x], [y], [z]. */
    fun fromBasis(x: Vec3, y: Vec3, z: Vec3): Quat {
        val m00 = x.x; val m01 = y.x; val m02 = z.x
        val m10 = x.y; val m11 = y.y; val m12 = z.y
        val m20 = x.z; val m21 = y.z; val m22 = z.z
        val trace = m00 + m11 + m22
        return when {
            trace > 0f -> {
                val s = sqrt(trace + 1f) * 2f
                Quat((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
            }
            m00 > m11 && m00 > m22 -> {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                Quat(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
            }
            m11 > m22 -> {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                Quat((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
            }
            else -> {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                Quat((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
            }
        }
    }
}

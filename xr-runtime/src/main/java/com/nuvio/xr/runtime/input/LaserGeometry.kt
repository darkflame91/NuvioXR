package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * P2.5b laser beam (ARCHITECTURE-input.md §5.9.1): a thin flat quad along the ray, turned about its own axis so its face
 * points at the head (a flat strip seen edge-on would vanish). Pure (JVM-tested); P2.12: runs every frame, so it writes
 * into the caller's array instead of making objects.
 */
object LaserGeometry {

    /**
     * Pose (px, py, pz, qx, qy, qz, qw) of the beam quad from [origin] towards [end], covering [from] to [to] metres of that
     * way: local +Y along the beam, local +Z (the face) towards [head] (null = unknown: any face). False when [origin]
     * and [end] coincide; [out] is then unchanged.
     */
    fun beam(origin: Vec3, end: Vec3, from: Float, to: Float, head: Vec3?, out: FloatArray): Boolean {
        var yx = end.x - origin.x
        var yy = end.y - origin.y
        var yz = end.z - origin.z
        val length = sqrt(yx * yx + yy * yy + yz * yz)
        if (!length.isFinite() || length < 1e-4f) return false
        yx /= length
        yy /= length
        yz /= length
        val mid = (from + to) / 2f
        val px = origin.x + yx * mid
        val py = origin.y + yy * mid
        val pz = origin.z + yz * mid
        var zx = (head?.x ?: 0f) - px
        var zy = (head?.y ?: 0f) - py
        var zz = (head?.z ?: 0f) - pz
        var along = zx * yx + zy * yy + zz * yz
        zx -= yx * along
        zy -= yy * along
        zz -= yz * along
        var n = sqrt(zx * zx + zy * zy + zz * zz)
        if (n < 1e-4f) {
            // Head on the beam's line (or unknown and degenerate): any face perpendicular to the beam.
            zx = if (abs(yy) < 0.9f) 0f else 1f
            zy = 1f - zx
            along = zx * yx + zy * yy
            zx -= yx * along
            zy -= yy * along
            zz = -yz * along
            n = sqrt(zx * zx + zy * zy + zz * zz)
        }
        zx /= n
        zy /= n
        zz /= n
        out[0] = px
        out[1] = py
        out[2] = pz
        rotation(yy * zz - yz * zy, yz * zx - yx * zz, yx * zy - yy * zx, yx, yy, yz, zx, zy, zz, out)
        return true
    }

    /** Writes the rotation whose columns are the orthonormal right-handed basis x, y, z to [out] 3..6 (qx, qy, qz, qw). */
    fun rotation(
        m00: Float, m10: Float, m20: Float,
        m01: Float, m11: Float, m21: Float,
        m02: Float, m12: Float, m22: Float,
        out: FloatArray,
    ) {
        val trace = m00 + m11 + m22
        when {
            trace > 0f -> {
                val s = sqrt(trace + 1f) * 2f
                put(out, (m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
            }
            m00 > m11 && m00 > m22 -> {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                put(out, 0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
            }
            m11 > m22 -> {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                put(out, (m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
            }
            else -> {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                put(out, (m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
            }
        }
    }

    private fun put(out: FloatArray, x: Float, y: Float, z: Float, w: Float) {
        out[3] = x
        out[4] = y
        out[5] = z
        out[6] = w
    }
}

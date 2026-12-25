package com.nuvio.tv.xr.audio

import com.nuvio.xr.runtime.math.HeadTrack
import com.nuvio.xr.runtime.math.Quat
import kotlin.math.cos
import kotlin.math.sin

/**
 * P5.4: how the sound field lies around the head right now. The theater writes, the audio thread reads.
 * The field is fixed to the picture: [yawDeg] is the direction the picture's centre has (+ = left; the view's recentering),
 * and a recentering by the headset turns the space the head's poses are in.
 */
internal object SpatialScene {
    private val head = HeadTrack()

    /** Null: not in the theater. The field then keeps its front in front. */
    @Volatile var yawDeg: Float? = null

    /** Render thread, every frame; [timeNs]: the display time the pose was located for. */
    fun onHead(timeNs: Long, orientation: Quat) = head.add(timeNs, orientation)

    /** The theater is gone. */
    fun leave() {
        yawDeg = null
        head.clear()
    }

    /** Audio thread only (one player plays at a time). */
    private val pose = FloatArray(4)

    /** Writes the matrix for [FieldRotation.set] at [timeNs]. No garbage. */
    fun turnAt(timeNs: Long, nowNs: Long, out: FloatArray) {
        val yaw = yawDeg
        if (yaw == null || !head.orientationAt(timeNs, nowNs, pose)) {
            turn(0f, 0f, 0f, 1f, 0f, out)
        } else {
            turn(pose[0], pose[1], pose[2], pose[3], yaw, out)
        }
    }

    /**
     * From the picture's directions to the head's: turned by the picture's yaw, then by the inverse of the head's
     * orientation (x, y, z, w; OpenXR axes: x right, y up, -z forward), written for ambisonic axes (x front, y left, z up).
     */
    fun turn(qx: Float, qy: Float, qz: Float, qw: Float, yawDeg: Float, out: FloatArray) {
        val half = Math.toRadians(yawDeg.toDouble()).toFloat() / 2
        val s = sin(half)
        val c = cos(half)
        // conjugate(q) * (0, s, 0, c)
        val x = -qx * c + qz * s
        val y = qw * s - qy * c
        val z = -qz * c - qx * s
        val w = qw * c + qy * s
        // m[r][c]: the rotation in OpenXR axes; front = -z, left = -x, up = y.
        val xx = 1 - 2 * (y * y + z * z)
        val xy = 2 * (x * y - w * z)
        val xz = 2 * (x * z + w * y)
        val yx = 2 * (x * y + w * z)
        val yy = 1 - 2 * (x * x + z * z)
        val yz = 2 * (y * z - w * x)
        val zx = 2 * (x * z - w * y)
        val zy = 2 * (y * z + w * x)
        val zz = 1 - 2 * (x * x + y * y)
        out[0] = zz; out[1] = zx; out[2] = -zy
        out[3] = xz; out[4] = xx; out[5] = -xy
        out[6] = -yz; out[7] = -yx; out[8] = yy
    }
}

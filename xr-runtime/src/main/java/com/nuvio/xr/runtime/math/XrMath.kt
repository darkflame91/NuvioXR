package com.nuvio.xr.runtime.math

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Pose and ray math for the immersive UI (P0.6d; grows into the P2.3 screen rig / P2.5 input). Conventions match
 * the native renderer (xr-runtime/src/main/cpp/xr_math.h) and OpenXR: right-handed, +Y up, -Z forward, meters.
 * A quad lies in its local XY plane, centred on its pose, and faces +Z.
 */

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)
    fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun length() = sqrt(dot(this))
    fun normalized(): Vec3 {
        val len = length()
        return if (len < 1e-9f) this else this * (1f / len)
    }

    companion object {
        val ZERO = Vec3(0f, 0f, 0f)
        val FORWARD = Vec3(0f, 0f, -1f)
    }
}

/** Unit quaternion (x, y, z, w), as XrQuaternionf. */
data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    fun conjugate() = Quat(-x, -y, -z, w)

    operator fun times(o: Quat) = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
        w * o.w - x * o.x - y * o.y - z * o.z,
    )

    /** Rotates [v] by this quaternion (q v q*). */
    fun rotate(v: Vec3): Vec3 {
        val u = Vec3(x, y, z)
        val t = u.cross(v) * 2f
        return v + t * w + u.cross(t)
    }

    companion object {
        val IDENTITY = Quat(0f, 0f, 0f, 1f)

        fun fromAxisAngle(axis: Vec3, radians: Float): Quat {
            val a = axis.normalized()
            val s = sin(radians / 2f)
            return Quat(a.x * s, a.y * s, a.z * s, cos(radians / 2f))
        }
    }
}

data class Pose(val position: Vec3 = Vec3.ZERO, val orientation: Quat = Quat.IDENTITY) {
    fun transformPoint(local: Vec3): Vec3 = position + orientation.rotate(local)
    fun inverseTransformPoint(world: Vec3): Vec3 = orientation.conjugate().rotate(world - position)
    fun transformDirection(local: Vec3): Vec3 = orientation.rotate(local)
    fun inverseTransformDirection(world: Vec3): Vec3 = orientation.conjugate().rotate(world)

    /** OpenXR aim poses point along local -Z. */
    fun forwardRay(): Ray = Ray(position, transformDirection(Vec3.FORWARD))

    companion object {
        val IDENTITY = Pose()
    }
}

/** Ray with a normalized direction. */
class Ray(val origin: Vec3, direction: Vec3) {
    val direction: Vec3 = direction.normalized()
    fun at(t: Float): Vec3 = origin + direction * t

    companion object {
        fun through(origin: Vec3, target: Vec3) = Ray(origin, target - origin)
    }
}

/**
 * Intersection of a ray with a quad's plane.
 * [u] runs 0 (left) → 1 (right), [v] runs 0 (top) → 1 (bottom), i.e. pixel order of the panel's content.
 * Values outside 0..1 are kept (the hit is on the plane but off the quad; [inside] is false) so drags can continue
 * past an edge and be clamped by the caller.
 */
data class QuadHit(val u: Float, val v: Float, val distance: Float, val point: Vec3, val inside: Boolean) {
    fun pixelX(widthPx: Int): Float = u * widthPx
    fun pixelY(heightPx: Int): Float = v * heightPx
}

object QuadHitTest {
    private const val PARALLEL_EPSILON = 1e-6f

    /**
     * Ray against the quad centred on [quadPose] (local XY plane, size [width] x [height]). Returns null when the ray
     * is parallel to the plane, points away from it, or (unless [twoSided]) comes from behind the quad.
     */
    fun intersect(ray: Ray, quadPose: Pose, width: Float, height: Float, twoSided: Boolean = false): QuadHit? {
        val origin = quadPose.inverseTransformPoint(ray.origin)
        val dir = quadPose.inverseTransformDirection(ray.direction)
        if (abs(dir.z) < PARALLEL_EPSILON) return null
        if (!twoSided && origin.z <= 0f) return null  // behind the quad (it faces +Z)
        val t = -origin.z / dir.z
        if (t <= 0f) return null
        val local = origin + dir * t
        val u = local.x / width + 0.5f
        val v = 0.5f - local.y / height
        val inside = u in 0f..1f && v in 0f..1f
        return QuadHit(u, v, t, quadPose.transformPoint(Vec3(local.x, local.y, 0f)), inside)
    }

    /** World point of panel coordinates ([u], [v] as in [QuadHit]). Used to aim synthetic rays at a pixel. */
    fun pointOnQuad(quadPose: Pose, width: Float, height: Float, u: Float, v: Float): Vec3 =
        quadPose.transformPoint(Vec3((u - 0.5f) * width, (0.5f - v) * height, 0f))
}

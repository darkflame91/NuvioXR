package com.nuvio.xr.runtime.math

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * P2.3 screen rig (R5b): one transform shared by the video, subtitle (P2.7) and UI/controls (P2.4) layers.
 *
 * Parameterisation (all in the session's LOCAL space, viewer's head at the origin, -Z forward, +Y up, metres):
 *  - the rig pivot is the eye point raised by [ScreenRigSettings.heightM];
 *  - the screen centre sits [ScreenRigSettings.distanceM] in front of the pivot, then the pivot is rotated by
 *    [ScreenRigSettings.tiltDeg] (pitch about +X; positive = screen moves up and tips to keep facing the pivot) and by
 *    [ScreenRigSettings.yawDeg] (about +Y; positive = to the left, counter-clockwise seen from above). Orbiting the
 *    pivot keeps the screen facing the viewer at any tilt/yaw (lying-down use);
 *  - [ScreenRigSettings.widthM] is the screen width along its surface (arc length when curved), so the content aspect
 *    never changes with curvature; height = width / [ScreenRigSettings.aspect];
 *  - [ScreenRigSettings.curvature] = distance / radius: 0 = flat, 1 = a cylinder centred on the pivot (radius =
 *    distance). The cylinder axis is the rig's local Y (tilts with the screen). The arc is capped at
 *    [ScreenRigSettings.MAX_ARC_RAD] (the effective curvature is lowered for very wide screens).
 *
 * A layer of the rig ([ScreenRig.surface]) covers a rectangle of the screen in screen UV (u left->right, v
 * top->bottom) and is raised towards the viewer along the surface normal: flat = moved forward, same metric size;
 * curved = concentric cylinder with radius (R - raise) over the same angles, so it covers the same view directions as
 * the screen region it belongs to.
 *
 * A [RigSurface] is what the renderer needs: pose of its front centre (facing +Z like an XrQuad), width (arc length),
 * height and radius (0 = flat). Native twin of the cylinder layer formulas: layer_math.h CylinderLayerFor.
 */

/** Settings of the screen rig (persisted per profile by P3.3; [toPersisted] / [fromPersisted]). Values are clamped by [clamped]. */
data class ScreenRigSettings(
    val distanceM: Float = DEFAULT_DISTANCE_M,
    val widthM: Float = DEFAULT_WIDTH_M,
    val heightM: Float = 0f,
    val tiltDeg: Float = 0f,
    val yawDeg: Float = 0f,
    val curvature: Float = 0f,
    /** Screen aspect (width / height); content is letterboxed into it with [ScreenRig.fitContent]. */
    val aspect: Float = 16f / 9f,
) {
    val screenHeightM: Float get() = widthM / aspect

    /** Diagonal measured along the surface. */
    val diagonalM: Float get() = sqrt(widthM * widthM + screenHeightM * screenHeightM)

    fun clamped(): ScreenRigSettings {
        val a = finiteOr(aspect, 16f / 9f).coerceIn(MIN_ASPECT, MAX_ASPECT)
        val d = finiteOr(distanceM, DEFAULT_DISTANCE_M).coerceIn(MIN_DISTANCE_M, MAX_DISTANCE_M)
        val w = finiteOr(widthM, DEFAULT_WIDTH_M).coerceIn(MIN_WIDTH_M, MAX_WIDTH_M)
        return ScreenRigSettings(
            distanceM = d,
            widthM = w,
            heightM = finiteOr(heightM, 0f).coerceIn(-MAX_HEIGHT_M, MAX_HEIGHT_M),
            tiltDeg = finiteOr(tiltDeg, 0f).coerceIn(-MAX_TILT_DEG, MAX_TILT_DEG),
            yawDeg = wrapDegrees(finiteOr(yawDeg, 0f)),
            curvature = finiteOr(curvature, 0f).coerceIn(0f, 1f),
            aspect = a,
        )
    }

    /** Same screen with the width set from a diagonal (along the surface). */
    fun withDiagonal(diagonalM: Float): ScreenRigSettings =
        copy(widthM = diagonalM * aspect / sqrt(aspect * aspect + 1f))

    fun toPersisted(): Map<String, Float> = linkedMapOf(
        KEY_VERSION to VERSION.toFloat(),
        KEY_DISTANCE to distanceM, KEY_WIDTH to widthM, KEY_HEIGHT to heightM,
        KEY_TILT to tiltDeg, KEY_YAW to yawDeg, KEY_CURVATURE to curvature, KEY_ASPECT to aspect,
    )

    companion object {
        const val DEFAULT_DISTANCE_M = 2.5f
        const val DEFAULT_WIDTH_M = 2.4f
        const val MIN_DISTANCE_M = 0.5f
        const val MAX_DISTANCE_M = 20f
        const val MIN_WIDTH_M = 0.25f
        const val MAX_WIDTH_M = 30f
        const val MAX_HEIGHT_M = 5f
        const val MAX_TILT_DEG = 90f
        const val MIN_ASPECT = 0.25f
        const val MAX_ASPECT = 4f
        /** Largest arc of the screen content (180 deg); keeps the edge-bordered cylinder layer far below 2 pi. */
        const val MAX_ARC_RAD = PI.toFloat()

        const val VERSION = 1
        const val KEY_VERSION = "rig.version"
        const val KEY_DISTANCE = "rig.distanceM"
        const val KEY_WIDTH = "rig.widthM"
        const val KEY_HEIGHT = "rig.heightM"
        const val KEY_TILT = "rig.tiltDeg"
        const val KEY_YAW = "rig.yawDeg"
        const val KEY_CURVATURE = "rig.curvature"
        const val KEY_ASPECT = "rig.aspect"

        val DEFAULT = ScreenRigSettings()

        /** Missing keys keep the defaults; the result is clamped. */
        fun fromPersisted(values: Map<String, Float>): ScreenRigSettings = ScreenRigSettings(
            distanceM = values[KEY_DISTANCE] ?: DEFAULT.distanceM,
            widthM = values[KEY_WIDTH] ?: DEFAULT.widthM,
            heightM = values[KEY_HEIGHT] ?: DEFAULT.heightM,
            tiltDeg = values[KEY_TILT] ?: DEFAULT.tiltDeg,
            yawDeg = values[KEY_YAW] ?: DEFAULT.yawDeg,
            curvature = values[KEY_CURVATURE] ?: DEFAULT.curvature,
            aspect = values[KEY_ASPECT] ?: DEFAULT.aspect,
        ).clamped()

        private fun finiteOr(v: Float, fallback: Float) = if (v.isFinite()) v else fallback

        /** Into (-180, 180]. */
        fun wrapDegrees(deg: Float): Float {
            var d = deg % 360f
            if (d > 180f) d -= 360f
            if (d <= -180f) d += 360f
            return d
        }
    }
}

/** Rectangle in screen UV: u 0 (left) -> 1 (right), v 0 (top) -> 1 (bottom). */
data class UvRect(val u0: Float, val v0: Float, val u1: Float, val v1: Float) {
    val width: Float get() = u1 - u0
    val height: Float get() = v1 - v0

    /** UV of this rect's ([u], [v]) in the parent's UV. */
    fun toParent(u: Float, v: Float) = u0 + u * width to v0 + v * height

    companion object {
        val FULL = UvRect(0f, 0f, 1f, 1f)
    }
}

/**
 * A layer of the rig: front centre [pose] (faces +Z), [width] along the surface (arc length), [height], [radius]
 * (0 = flat; else the cylinder axis is the pose's local Y through `pose * (0, 0, radius)`).
 */
data class RigSurface(val pose: Pose, val width: Float, val height: Float, val radius: Float) {
    val curved: Boolean get() = radius > 0f

    /** Arc of the surface in radians (0 when flat). */
    val centralAngle: Float get() = if (curved) width / radius else 0f

    /** Centre of the cylinder (its pose for XrCompositionLayerCylinderKHR, same orientation as [pose]). */
    val cylinderCenter: Vec3 get() = pose.transformPoint(Vec3(0f, 0f, radius))

    /** World point of surface coordinates ([u], [v]); values outside 0..1 extend the surface. */
    fun pointAt(u: Float, v: Float): Vec3 = pose.transformPoint(localPoint(u, v))

    /** Unit normal (towards the viewing side) at ([u], [v]). */
    fun normalAt(u: Float, v: Float): Vec3 {
        if (!curved) return pose.transformDirection(Vec3(0f, 0f, 1f))
        val a = (u - 0.5f) * centralAngle
        return pose.transformDirection(Vec3(-sin(a), 0f, cos(a)))
    }

    /**
     * Pose at ([u], [v]) moved [offsetM] along the normal, facing the viewing side like the surface (for a cursor, a
     * laser end point or a small marker that should lie flat on the surface).
     */
    fun poseAt(u: Float, v: Float, offsetM: Float = 0f): Pose {
        val point = pointAt(u, v) + normalAt(u, v) * offsetM
        if (!curved) return Pose(point, pose.orientation)
        val a = (u - 0.5f) * centralAngle
        return Pose(point, pose.orientation * Quat.fromAxisAngle(Vec3(0f, 1f, 0f), -a))
    }

    private fun localPoint(u: Float, v: Float): Vec3 {
        val y = (0.5f - v) * height
        if (!curved) return Vec3((u - 0.5f) * width, y, 0f)
        val a = (u - 0.5f) * centralAngle
        return Vec3(radius * sin(a), y, radius - radius * cos(a))
    }

    /** Ray hit with u/v as [QuadHit] (null: no hit / back face unless [twoSided]). See [SurfaceHitTest]. */
    fun intersect(ray: Ray, twoSided: Boolean = false): QuadHit? = SurfaceHitTest.intersect(ray, this, twoSided)

    /** Cylinder-layer parameters of this surface with an edge border scale (see [LayerMath.fitBorderedLayer]). */
    fun cylinderLayer(scaleX: Float, scaleY: Float): CylinderLayer = cylinderLayerFor(width, height, radius, scaleX, scaleY)

    companion object {
        /** XrCompositionLayerCylinderKHR fields (twin: layer_math.h CylinderLayerFor). */
        data class CylinderLayer(val radius: Float, val centralAngle: Float, val aspectRatio: Float)

        /**
         * The layer covers the content arc plus the transparent border: centralAngle = (width / radius) * scaleX,
         * aspectRatio = (width * scaleX) / (height * scaleY), so the runtime's height radius * centralAngle /
         * aspectRatio = height * scaleY (the border, as for quads).
         */
        fun cylinderLayerFor(width: Float, height: Float, radius: Float, scaleX: Float, scaleY: Float): CylinderLayer {
            if (radius <= 0f || height <= 0f) return CylinderLayer(0f, 0f, 0f)
            return CylinderLayer(radius, width / radius * scaleX, width * scaleX / (height * scaleY))
        }
    }
}

/** The rig: maps [ScreenRigSettings] to the screen and its layers. */
class ScreenRig(settings: ScreenRigSettings = ScreenRigSettings.DEFAULT) {
    val settings: ScreenRigSettings = settings.clamped()

    /** Screen radius (0 = flat): distance / curvature, raised so the arc stays within MAX_ARC_RAD. */
    val radius: Float = run {
        val s = this.settings
        if (s.curvature <= CURVE_EPSILON) 0f else max(s.distanceM / s.curvature, s.widthM / ScreenRigSettings.MAX_ARC_RAD)
    }

    /** Pose of the screen centre (faces +Z, i.e. towards the pivot). */
    val screenPose: Pose = run {
        val s = this.settings
        val yaw = Quat.fromAxisAngle(Vec3(0f, 1f, 0f), Math.toRadians(s.yawDeg.toDouble()).toFloat())
        val tilt = Quat.fromAxisAngle(Vec3(1f, 0f, 0f), Math.toRadians(s.tiltDeg.toDouble()).toFloat())
        val orientation = yaw * tilt
        Pose(Vec3(0f, s.heightM, 0f) + orientation.rotate(Vec3(0f, 0f, -s.distanceM)), orientation)
    }

    val screen: RigSurface get() = surface(UvRect.FULL, 0f)

    /**
     * Layer covering [rect] of the screen, raised [raiseM] towards the viewer (subtitles, controls). Curved: concentric
     * (radius - raise), same angles; flat: moved along the normal, same metric size.
     */
    fun surface(rect: UvRect, raiseM: Float = 0f): RigSurface {
        val s = settings
        val h = s.screenHeightM
        val cy = (0.5f - (rect.v0 + rect.v1) / 2f) * h
        val height = rect.height * h
        if (radius <= 0f) {
            val cx = ((rect.u0 + rect.u1) / 2f - 0.5f) * s.widthM
            val pose = Pose(screenPose.transformPoint(Vec3(cx, cy, raiseM)), screenPose.orientation)
            return RigSurface(pose, rect.width * s.widthM, height, 0f)
        }
        val theta = s.widthM / radius
        val r = max(radius - raiseM, MIN_RADIUS)
        val a = ((rect.u0 + rect.u1) / 2f - 0.5f) * theta
        // Point at angle a on radius r around the axis at local (0, cy, R); orientation turned by -a about Y faces the axis.
        val local = Vec3(r * sin(a), cy, radius - r * cos(a))
        val orientation = screenPose.orientation * Quat.fromAxisAngle(Vec3(0f, 1f, 0f), -a)
        return RigSurface(Pose(screenPose.transformPoint(local), orientation), rect.width * theta * r, height, r)
    }

    companion object {
        const val CURVE_EPSILON = 1e-3f
        private const val MIN_RADIUS = 0.05f

        /** Default raises (towards the viewer) of the subtitle and controls layers over the video. */
        const val SUBTITLE_RAISE_M = 0.02f
        const val CONTROLS_RAISE_M = 0.05f

        /** Letterbox/pillarbox rect of content with [contentAspect] inside a screen of [screenAspect] (centred). */
        fun fitContent(contentAspect: Float, screenAspect: Float): UvRect {
            if (contentAspect <= 0f || screenAspect <= 0f || !contentAspect.isFinite()) return UvRect.FULL
            return if (contentAspect >= screenAspect) {
                val h = screenAspect / contentAspect
                UvRect(0f, (1f - h) / 2f, 1f, (1f + h) / 2f)
            } else {
                val w = contentAspect / screenAspect
                UvRect((1f - w) / 2f, 0f, (1f + w) / 2f, 1f)
            }
        }
    }
}

/** Ray against flat ([QuadHitTest]) and curved surfaces. */
object SurfaceHitTest {
    private const val EPSILON = 1e-6f

    /**
     * Flat: [QuadHitTest.intersect]. Curved: the visible side is the concave one (facing the axis). From inside the
     * cylinder the ray meets it once going outwards (front face). A ray from outside first meets the outside of the
     * cylinder (back face, only with [twoSided] and only if that point lies on the section). u = angle / centralAngle +
     * 0.5 (unbounded beyond the section for drags, wraps at the back of the cylinder), v from the height along the axis.
     */
    fun intersect(ray: Ray, surface: RigSurface, twoSided: Boolean = false): QuadHit? {
        if (!surface.curved) return QuadHitTest.intersect(ray, surface.pose, surface.width, surface.height, twoSided)
        val r = surface.radius
        val frame = Pose(surface.cylinderCenter, surface.pose.orientation)
        val o = frame.inverseTransformPoint(ray.origin)
        val d = frame.inverseTransformDirection(ray.direction)
        val a = d.x * d.x + d.z * d.z
        if (a < EPSILON) return null  // parallel to the axis
        val b = 2f * (o.x * d.x + o.z * d.z)
        val c = o.x * o.x + o.z * o.z - r * r
        val disc = b * b - 4f * a * c
        if (disc < 0f) return null
        val sq = sqrt(disc)
        val tNear = (-b - sq) / (2f * a)
        val tFar = (-b + sq) / (2f * a)
        val theta = surface.centralAngle
        fun hitAt(t: Float): QuadHit {
            val p = o + d * t
            val angle = atan2(p.x, -p.z)
            val u = angle / theta + 0.5f
            val v = 0.5f - p.y / surface.height
            return QuadHit(u, v, t, frame.transformPoint(p), u in 0f..1f && v in 0f..1f)
        }
        // Back face (outside of the cylinder): only when the origin is outside and asked for.
        if (twoSided && c > 0f && tNear > 0f) {
            val back = hitAt(tNear)
            if (back.inside) return back
        }
        if (tFar <= 0f) return null
        return hitAt(tFar)
    }
}

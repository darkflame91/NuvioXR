package com.nuvio.xr.runtime.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * P5.1 (D88, ARCHITECTURE-render.md §3.10): how one eye's picture covers the sphere around the viewer. Combines with any
 * [StereoLayout]: the layout picks the eye's part of the frame, the projection says what that part shows.
 *
 * - The picture's centre is straight ahead; [coverageDeg] is the horizontal angle of the equirectangular picture handed to
 *   the compositor (always 180° high). Outside it is black.
 * - [ERP_360] / [ERP_180] are copied as they are; the others are redrawn as an equirectangular picture by the copy pass.
 * - [nativeValue] is `VrKind` in `layer_math.h` and `uProj.x` in `projection_glsl.inc`.
 */
enum class VrProjection(val nativeValue: Int, val coverageDeg: Float, val fisheyeFovDeg: Float = 0f) {
    ERP_360(1, 360f),
    ERP_180(2, 180f),

    /** Equidistant ("f-theta") fisheye whose image circle fills the eye's picture. */
    FISHEYE_180(4, 180f, 180f),
    FISHEYE_190(4, 190f, 190f),
    FISHEYE_200(4, 200f, 200f),
    FISHEYE_220(4, 220f, 220f),

    /** Faces right left up / down front back (the MP4 `cbmp` layout 0). */
    CUBEMAP_3X2(5, 360f),

    /** Faces right left up down front back in one row. */
    CUBEMAP_6X1(6, 360f),

    /** YouTube's equi-angular cubemap: left front right / down back up, the bottom row turned. */
    EAC(7, 360f);

    val coverageRad: Float get() = Math.toRadians(coverageDeg.toDouble()).toFloat()
    val fisheyeFovRad: Float get() = Math.toRadians(fisheyeFovDeg.toDouble()).toFloat()

    /** Aspect (width / height) of one eye's picture as such files are made; used to guess the stereo packing. */
    val eyeAspect: Float
        get() = when (this) {
            ERP_360 -> 2f
            CUBEMAP_3X2, EAC -> 1.5f
            CUBEMAP_6X1 -> 6f
            else -> 1f
        }

    companion object {
        /** Menu / debug names: `180`, `360`, `fisheye` (= 180), `fisheye190`, `cubemap`, `c6x1`, `eac` or an enum name. */
        fun parse(value: String?): VrProjection? {
            val v = value?.trim()?.lowercase()?.replace('-', '_') ?: return null
            entries.firstOrNull { it.name.lowercase() == v }?.let { return it }
            return when (v) {
                "360", "vr360" -> ERP_360
                "180", "vr180", "heq" -> ERP_180
                "fisheye", "fisheye180" -> FISHEYE_180
                "fisheye190" -> FISHEYE_190
                "fisheye200" -> FISHEYE_200
                "fisheye220" -> FISHEYE_220
                "cubemap", "c3x2" -> CUBEMAP_3X2
                "c6x1" -> CUBEMAP_6X1
                else -> null
            }
        }
    }
}

/** Sizes and mapping of [VrProjection]. Pure; JVM-tested (`VrProjectionTest`). */
object VrProjectionMath {
    /**
     * Widest sphere picture per degree: 6144 px around, 3072 for 180°, a little under Quest 2's ~20 px per degree. A
     * larger one costs memory (3 images per eye) and copy time without showing more. Native twin: `kSpherePxPerDeg`.
     */
    const val MAX_PX_PER_DEG = 6144f / 360f

    /** BL54: most texels per eye of a stereo sphere picture. Native twin: `kMaxStereoSpherePixels`. */
    const val MAX_STEREO_PIXELS = 4096L * 2048L

    /** BL54: decoded pictures above this many pixels may exhaust the headset's memory (a little over 5760 x 2880; 4096 x 4096 is about the same). */
    private const val VERY_LARGE_PIXELS = 5760L * 2944L

    /** BL54: whether a VR video of this decoded size is so large that playback may stop. */
    fun veryLarge(width: Int, height: Int): Boolean = width.toLong() * height > VERY_LARGE_PIXELS

    /**
     * Size of the equirectangular layer picture for one eye's [width] × [height] source; [stereo]: one layer per eye,
     * capped at [MAX_STEREO_PIXELS] (BL54). Native twins: `SphereLayerSize`, `LimitStereoSphere`.
     */
    fun layerSize(projection: VrProjection, width: Int, height: Int, stereo: Boolean = false): LayerMath.Size {
        if (width <= 0 || height <= 0) return LayerMath.Size(0, 0)
        var w = width.toFloat()
        var h = height.toFloat()
        when (projection) {
            VrProjection.ERP_360, VrProjection.ERP_180 -> Unit
            // As many texels per degree as the fisheye has along its radius.
            VrProjection.FISHEYE_180, VrProjection.FISHEYE_190, VrProjection.FISHEYE_200, VrProjection.FISHEYE_220 ->
                h = height * 180f / projection.fisheyeFovDeg
            VrProjection.CUBEMAP_3X2, VrProjection.EAC -> { w = width * 4f / 3f; h = height.toFloat() }
            VrProjection.CUBEMAP_6X1 -> { w = width * 4f / 6f; h = height * 2f }
        }
        val scaleW = min(1f, projection.coverageDeg * MAX_PX_PER_DEG / w)
        val scaleH = min(1f, 180f * MAX_PX_PER_DEG / h)
        val size = LayerMath.Size(maxOf(1, (w * scaleW).roundToInt()), maxOf(1, (h * scaleH).roundToInt()))
        val pixels = size.width.toLong() * size.height
        if (!stereo || pixels <= MAX_STEREO_PIXELS) return size
        val scale = sqrt(MAX_STEREO_PIXELS.toFloat() / pixels)
        return LayerMath.Size(maxOf(1, (size.width * scale).roundToInt()), maxOf(1, (size.height * scale).roundToInt()))
    }

    /** Direction (x right, y up, z forward) of a point of the layer picture ([u] from the left, [v] from the bottom, 0..1). */
    fun direction(projection: VrProjection, u: Float, v: Float): Vec3 {
        val lon = (u - 0.5f) * projection.coverageRad
        val lat = (v - 0.5f) * PI.toFloat()
        return Vec3(sin(lon) * cos(lat), sin(lat), cos(lon) * cos(lat))
    }

    /**
     * Where the eye's source picture shows direction [d] (x right, y up, z forward): u from the left, v from the bottom.
     * Null = not in the picture. Twin of `synthUv` in `projection_glsl.inc` (without its half-texel face inset).
     */
    fun sourceUv(projection: VrProjection, d: Vec3): Pair<Float, Float>? {
        val kind = projection.nativeValue
        if (kind <= 2) {
            val lat = Math.toDegrees(kotlin.math.asin(d.y.coerceIn(-1f, 1f)).toDouble()).toFloat()
            val lon = Math.toDegrees(kotlin.math.atan2(d.x, d.z).toDouble()).toFloat()
            if (abs(lon) > projection.coverageDeg / 2f + 1e-3f) return null
            return (lon / projection.coverageDeg + 0.5f) to (lat / 180f + 0.5f)
        }
        if (kind == 4) {
            val theta = acos(d.z.coerceIn(-1f, 1f))
            val r = theta / (projection.fisheyeFovRad / 2f)
            if (r > 1f + 1e-4f) return null
            val s = hypot(d.x, d.y)
            if (s < 1e-6f) return 0.5f to 0.5f
            return (0.5f + d.x / s * r * 0.5f) to (0.5f + d.y / s * r * 0.5f)
        }
        val ax = abs(d.x)
        val ay = abs(d.y)
        val az = abs(d.z)
        val face: Int
        var s: Float
        var t: Float
        if (ax >= ay && ax >= az) {
            face = if (d.x > 0f) 0 else 1
            s = (if (d.x > 0f) -d.z else d.z) / ax
            t = -d.y / ax
        } else if (ay >= az) {
            face = if (d.y > 0f) 2 else 3
            s = d.x / ay
            t = (if (d.y > 0f) d.z else -d.z) / ay
        } else {
            face = if (d.z > 0f) 4 else 5
            s = (if (d.z > 0f) d.x else -d.x) / az
            t = -d.y / az
        }
        var cols = 3f
        var rows = 2f
        val col: Int
        val row: Int
        when (kind) {
            7 -> {
                val cell = intArrayOf(2, 0, 5, 3, 1, 4)[face]
                col = cell % 3
                row = cell / 3
                val s0 = s
                if (face == 2 || face == 3) { s = t; t = -s0 } else if (face == 5) { s = -t; t = s0 }
                s = atan(s) * (4f / PI.toFloat())
                t = atan(t) * (4f / PI.toFloat())
            }
            6 -> { cols = 6f; rows = 1f; col = face; row = 0 }
            else -> { col = face % 3; row = face / 3 }
        }
        return ((col + s * 0.5f + 0.5f) / cols) to (1f - (row + t * 0.5f + 0.5f) / rows)
    }
}

package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.QuadHit
import kotlin.math.max
import kotlin.math.tan

/**
 * P2.5 (ARCHITECTURE-input.md §5.9.1): maps a ray hit on a panel surface ([com.nuvio.xr.runtime.math.RigSurface.intersect],
 * u left→right, v top→bottom, unbounded off the surface) to panel pixels. The panel texture is mapped linearly along
 * the surface (also along a cylinder's arc), so pixels are u × width, v × height. Pure (JVM-tested).
 */
object PanelHitMapper {

    sealed interface Target {
        /** The ray is on the panel; pixels in [0, size − 1]. */
        data class Inside(val x: Float, val y: Float) : Target

        /**
         * The ray meets the panel's surface outside the panel. [x]/[y] are clamped to the panel edge; [overshoot] is
         * how far outside, as a fraction of the panel size (max of the u and v excess, > 0).
         */
        data class Outside(val x: Float, val y: Float, val overshoot: Float) : Target

        /** No intersection (untracked hand, ray parallel to or pointing away from the panel, invalid numbers). */
        data object Miss : Target
    }

    fun map(hit: QuadHit?, widthPx: Int, heightPx: Int): Target {
        if (hit == null || !hit.u.isFinite() || !hit.v.isFinite() || widthPx <= 0 || heightPx <= 0) return Target.Miss
        val x = (hit.u * widthPx).coerceIn(0f, (widthPx - 1).toFloat())
        val y = (hit.v * heightPx).coerceIn(0f, (heightPx - 1).toFloat())
        val overshoot = max(max(-hit.u, hit.u - 1f), max(-hit.v, hit.v - 1f))
        return if (overshoot <= 0f) Target.Inside(x, y) else Target.Outside(x, y, overshoot)
    }

    /**
     * Pixels covered by [angleDeg] of ray rotation at the centre of a panel [surfaceWidthM] wide (arc length) and
     * [widthPx] pixels wide, seen from [distanceM]: the press slop of [RayPointerGesture] in pixels.
     */
    fun slopPxForAngle(angleDeg: Float, distanceM: Float, surfaceWidthM: Float, widthPx: Int): Float {
        if (surfaceWidthM <= 0f || distanceM <= 0f || widthPx <= 0) return 0f
        val metres = tan(Math.toRadians(angleDeg.toDouble())).toFloat() * distanceM
        return metres / surfaceWidthM * widthPx
    }
}

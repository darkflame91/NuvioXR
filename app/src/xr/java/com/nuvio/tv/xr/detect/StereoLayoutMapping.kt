package com.nuvio.tv.xr.detect

import com.nuvio.xr.runtime.math.StereoLayout as RuntimeLayout
import com.nuvio.xr.runtime.math.StereoPacking

/**
 * P3.2b: the one explicit map from the detection result ([DetectedFormat], ARCHITECTURE.md §6) to the renderer's
 * `com.nuvio.xr.runtime.math.StereoLayout` (packing + swapEyes, ARCHITECTURE-render-stereo.md §3.11). Pure; JVM-tested.
 *
 * - Frame-packed layouts map one to one; `eyeOrder == RIGHT_FIRST` becomes `swapEyes`.
 * - Anything the flat screen cannot draw as stereo maps to MONO (the 2D picture): MV-HEVC / MVC unless the playing
 *   track was rewritten to alternating eye frames ([frameSequential], P4.3: then FRAME_SEQUENTIAL, eyes from the
 *   per-frame tags, so the detected eye order is not applied), and every VR projection until Phase 5 (a fisheye or
 *   equirect frame split like a flat SBS frame would be wrong, so the packing of a VR projection is ignored here).
 */
object StereoLayoutMapping {

    fun toRuntime(format: DetectedFormat, frameSequential: Boolean = false): RuntimeLayout =
        toRuntime(format.layout, format.projection, format.eyeOrder, frameSequential)

    fun toRuntime(
        layout: StereoLayout,
        projection: Projection,
        eyeOrder: EyeOrder = EyeOrder.LEFT_FIRST,
        frameSequential: Boolean = false,
    ): RuntimeLayout {
        if (projection.isVr) return RuntimeLayout.MONO
        if ((layout == StereoLayout.MV_HEVC || layout == StereoLayout.MVC) && frameSequential) {
            return RuntimeLayout(StereoPacking.FRAME_SEQUENTIAL)
        }
        val packing = when (layout) {
            StereoLayout.SBS_HALF -> StereoPacking.SBS_HALF
            StereoLayout.SBS_FULL -> StereoPacking.SBS_FULL
            StereoLayout.TB_HALF -> StereoPacking.TB_HALF
            StereoLayout.TB_FULL -> StereoPacking.TB_FULL
            StereoLayout.MONO, StereoLayout.MV_HEVC, StereoLayout.MVC -> return RuntimeLayout.MONO
        }
        return RuntimeLayout(packing, swapEyes = eyeOrder == EyeOrder.RIGHT_FIRST)
    }
}

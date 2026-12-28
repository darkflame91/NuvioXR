package com.nuvio.tv.xr.detect

import com.nuvio.xr.runtime.math.StereoLayout as RuntimeLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.VrProjection
import kotlin.math.abs
import kotlin.math.ln

/**
 * The one explicit map from the detection result ([DetectedFormat]) to the renderer's
 * `com.nuvio.xr.runtime.math.StereoLayout` (packing + swapEyes). Pure.
 * - Frame-packed layouts map one to one; `eyeOrder == RIGHT_FIRST` becomes `swapEyes`. A VR video keeps its packing;
 *   [toVrProjection] names how each eye's part covers the sphere.
 * - MV-HEVC / MVC is MONO (the 2D base view) unless the playing track was rewritten to alternating eye frames
 *   ([frameSequential]); then the eyes come from per-frame tags and the detected eye order is not applied.
 * - A VR projection the renderer does not know ([toVrProjection] null: `sv3d` mesh) is shown whole and flat.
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
        if (projection.isVr && toVrProjection(projection) == null) return RuntimeLayout.MONO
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

    /** The renderer's projection of a detected one; null = flat screen (also for the unsupported `sv3d` mesh). */
    fun toVrProjection(projection: Projection): VrProjection? = when (projection) {
        Projection.FLAT, Projection.MESH -> null
        Projection.ERP_360 -> VrProjection.ERP_360
        Projection.ERP_180, Projection.HEQ_180 -> VrProjection.ERP_180
        Projection.CUBEMAP_3X2 -> VrProjection.CUBEMAP_3X2
        Projection.CUBEMAP_6X1 -> VrProjection.CUBEMAP_6X1
        Projection.EAC -> VrProjection.EAC
        Projection.FISHEYE_180 -> VrProjection.FISHEYE_180
        Projection.FISHEYE_190 -> VrProjection.FISHEYE_190
        Projection.FISHEYE_200 -> VrProjection.FISHEYE_200
        Projection.FISHEYE_220 -> VrProjection.FISHEYE_220
    }

    /**
     * The packing of a video the user declared [projection] while detection found nothing (it was looking at a flat
     * video), from the frame's shape: 180° at 2:1 is side by side, 360° at 1:1 is top-bottom. MONO when neither fits.
     */
    fun guessVrPacking(projection: VrProjection, frameAspect: Float): StereoPacking {
        if (frameAspect <= 0f || !frameAspect.isFinite()) return StereoPacking.MONO
        val eye = projection.eyeAspect
        val (packing, aspect) = listOf(StereoPacking.MONO to eye, StereoPacking.SBS_FULL to eye * 2f, StereoPacking.TB_FULL to eye / 2f)
            .minBy { abs(ln(frameAspect / it.second)) }
        return if (abs(ln(frameAspect / aspect)) <= ln(GUESS_TOLERANCE)) packing else StereoPacking.MONO
    }

    private const val GUESS_TOLERANCE = 1.15f
}

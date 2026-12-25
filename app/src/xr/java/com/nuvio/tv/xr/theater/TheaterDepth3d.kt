package com.nuvio.tv.xr.theater

import com.nuvio.tv.xr.view.XrDepthModel
import com.nuvio.xr.runtime.depth.DepthMap
import com.nuvio.xr.runtime.depth.DepthModelSpec
import com.nuvio.xr.runtime.depth.DepthPacer
import com.nuvio.xr.runtime.depth.DepthPostProcess
import com.nuvio.xr.runtime.depth.SynthStereo
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking

/**
 * P3.5 2D to 3D (notes:ARCHITECTURE-render-zipdepth ZD-5): when the theater synthesises stereo, and from what
 * depth. Pure (JVM-tested in TheaterDepth3dTest).
 */
object TheaterDepth3d {
    /**
     * The synthesis for the screen quad, or null (plain 2D / real stereo): only when [enabled] (view setting
     * `depth3d`), the resolved [stereo] is MONO (detected or forced 2D; real SBS / TB / MV stereo always wins) and the
     * rig geometry gives a positive comfort range ([SynthStereo.forScreen]). P3.5c: [strength] (1 = default) scales that
     * parallax after the comfort caps, so above 1 it may exceed them (the user's experiment, D84). Null at 0 (flat, P3.6).
     */
    fun synthFor(enabled: Boolean, stereo: StereoLayout, rig: ScreenRigSettings, strength: Float = 1f): SynthStereo? {
        if (!enabled || stereo.packing != StereoPacking.MONO || strength <= 0f) return null
        val r = rig.clamped()
        return SynthStereo.forScreen(screenWidthM = r.widthM, distanceM = r.distanceM)?.scaled(strength)
    }

    /** P3.5c, BL52: the bundled model and its pace for [model]. */
    fun modelSpec(model: XrDepthModel): DepthModelSpec = when (model) {
        XrDepthModel.EDGEPAD -> DepthModelSpec(EDGEPAD_ASSET, "EdgePad")
        XrDepthModel.EDGEPAD_INT8 -> DepthModelSpec(EDGEPAD_INT8_ASSET, "EdgePad int8", DepthPacer.INT8_DUTY)
        XrDepthModel.FP32 -> DepthModelSpec(MODEL_ASSET, "ZipDepth")
        XrDepthModel.INT8 -> DepthModelSpec(MODEL_INT8_ASSET, "ZipDepth int8", DepthPacer.INT8_DUTY)
    }

    /**
     * The depth map used until an estimated one is available (ZD-3, "without the model"): the ground-plane prior.
     * Estimated maps (ZipDepth through ONNX Runtime, ZD-3a/b, com.nuvio.xr.runtime.depth.DepthEstimator) replace it
     * through XrImmersiveSession.setTextureDepth.
     */
    val fallbackMap: DepthMap by lazy { DepthPostProcess.groundPlanePrior() }

    /**
     * P3.5b ZD-8: the bundled ZipDepth model (xr flavor assets only), exported by xr-scripts/zipdepth_export.py from
     * the `_npu` checkpoint of fabiotosi92/ZipDepth at commit 91f3fd2 (static 1x3x224x384 input, opset 17).
     */
    const val MODEL_ASSET = "zipdepth/zipdepth_base_npu_384x224.onnx"
    /** SHA-256 of [MODEL_ASSET] (checked by TheaterDepth3dTest, so a changed export updates this pin too). */
    const val MODEL_SHA256 = "10aed46fdc7fbce128f6cbaf5a493392b16a4fc23f8e1b337267eccbd172acf7"

    /**
     * P3.5c: the int8 variant of [MODEL_ASSET] (static QDQ, per-channel int8 weights, uint8 activations), made by
     * xr-scripts/zipdepth_quantize.py; same input and output names and shapes.
     */
    const val MODEL_INT8_ASSET = "zipdepth/zipdepth_base_npu_384x224_int8.onnx"
    /** SHA-256 of [MODEL_INT8_ASSET] (checked by TheaterDepth3dTest). */
    const val MODEL_INT8_SHA256 = "b4aee3dd33be0c498ac8b3c85df390ce37bc1f035fd0e57906cd149ca9934383"

    /**
     * BL52: ZipDepth tuned for 16:9 films with a steadier depth between pictures (static 1x3x288x512 input): the file
     * `zipdepth_wide_512x288.onnx` of the release edgepad-models-2026-10-08 of github.com/tB0nE/nightfall, unchanged.
     */
    const val EDGEPAD_ASSET = "zipdepth/zipdepth_wide_512x288.onnx"
    const val EDGEPAD_SHA256 = "197d598f50ee3270b12831096dbab260c6bd5979bab13b87f01a28fad0268274"

    /** Its int8 variant, made by xr-scripts/zipdepth_quantize.py --model edgepad. */
    const val EDGEPAD_INT8_ASSET = "zipdepth/zipdepth_wide_512x288_int8.onnx"
    const val EDGEPAD_INT8_SHA256 = "839bd5753fa95ed85da47905bf81ca099bf1b7da6b180aae142be4f859eb6a75"
}

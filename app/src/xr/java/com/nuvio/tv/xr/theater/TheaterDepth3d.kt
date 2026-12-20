package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.depth.DepthMap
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
     * rig geometry gives a positive comfort range ([SynthStereo.forScreen]).
     */
    fun synthFor(enabled: Boolean, stereo: StereoLayout, rig: ScreenRigSettings): SynthStereo? {
        if (!enabled || stereo.packing != StereoPacking.MONO) return null
        val r = rig.clamped()
        return SynthStereo.forScreen(screenWidthM = r.widthM, distanceM = r.distanceM)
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
}

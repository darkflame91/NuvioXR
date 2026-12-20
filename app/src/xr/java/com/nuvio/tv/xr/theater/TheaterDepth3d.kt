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
     * Estimated maps (ZipDepth through ONNX Runtime, ZD-3a/b) replace it through XrImmersiveSession.setTextureDepth.
     */
    val fallbackMap: DepthMap by lazy { DepthPostProcess.groundPlanePrior() }
}

package com.nuvio.tv.xr.theater

import com.nuvio.tv.xr.view.XrDepthModel
import com.nuvio.tv.xr.view.XrViewResolver
import com.nuvio.tv.xr.view.XrViewSettings
import com.nuvio.xr.runtime.depth.DepthRuntime
import com.nuvio.xr.runtime.math.ScreenRigSettings
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class TheaterDepth3dTest {
    private val rig = ScreenRigSettings()

    @Test
    fun bundledModelMatchesItsPin() = assertPinned(TheaterDepth3d.MODEL_ASSET, TheaterDepth3d.MODEL_SHA256)

    @Test
    fun bundledInt8ModelMatchesItsPin() = assertPinned(TheaterDepth3d.MODEL_INT8_ASSET, TheaterDepth3d.MODEL_INT8_SHA256)

    @Test
    fun bundledEdgePadModelsMatchTheirPins() {
        assertPinned(TheaterDepth3d.EDGEPAD_ASSET, TheaterDepth3d.EDGEPAD_SHA256)
        assertPinned(TheaterDepth3d.EDGEPAD_INT8_ASSET, TheaterDepth3d.EDGEPAD_INT8_SHA256)
        assertPinned(TheaterDepth3d.EDGEPAD_GPU_ASSET, TheaterDepth3d.EDGEPAD_GPU_SHA256)
    }

    @Test
    fun everyModelHasItsOwnAssetAndName() {
        assertEquals(TheaterDepth3d.MODEL_ASSET, TheaterDepth3d.modelSpec(XrDepthModel.FP32).asset)
        assertEquals(TheaterDepth3d.MODEL_INT8_ASSET, TheaterDepth3d.modelSpec(XrDepthModel.INT8).asset)
        assertEquals(TheaterDepth3d.EDGEPAD_ASSET, TheaterDepth3d.modelSpec(XrDepthModel.EDGEPAD).asset)
        assertEquals(TheaterDepth3d.EDGEPAD_INT8_ASSET, TheaterDepth3d.modelSpec(XrDepthModel.EDGEPAD_INT8).asset)
        val specs = XrDepthModel.entries.map { TheaterDepth3d.modelSpec(it) }
        assertEquals(specs.size, specs.map { it.name }.toSet().size)
        // Nothing else in the folder: a forgotten model costs the download 20 MB.
        assertEquals(specs.map { it.asset }.toSet() + TheaterDepth3d.EDGEPAD_GPU_ASSET,
            java.io.File("src/xr/assets/zipdepth").list()!!.filterNot { it.startsWith(".") }.map { "zipdepth/$it" }.toSet())
    }

    /** BL52 b: one model on the graphics chip; the chosen one takes over when that fails. */
    @Test
    fun theGraphicsChipAlwaysRunsEdgePad() {
        for (model in XrDepthModel.entries) {
            val gpu = TheaterDepth3d.modelSpec(model, DepthRuntime.GPU)
            assertEquals(TheaterDepth3d.EDGEPAD_GPU_ASSET, gpu.asset)
            assertEquals(DepthRuntime.GPU, gpu.runtime)
            assertEquals(TheaterDepth3d.modelSpec(model), gpu.orProcessor(failed = true))
            assertEquals(DepthRuntime.CPU, gpu.orProcessor(failed = true).runtime)
        }
    }

    @Test
    fun theMenuShowsWhatRunsAfterAFailedLoad() {
        val asked = XrViewSettings(depth3d = true, depth3dModel = XrDepthModel.EDGEPAD_INT8)
        val askedSpec = TheaterDepth3d.modelSpec(XrDepthModel.EDGEPAD_INT8)
        val before = TheaterDepth3d.modelSpec(XrDepthModel.INT8)
        assertEquals(asked.copy(depth3dModel = XrDepthModel.INT8), TheaterDepth3d.afterFailedLoad(asked, before, askedSpec))
        // From the graphics chip to a processor's model that does not load: back to the graphics chip.
        assertEquals(asked.copy(depth3dModel = XrDepthModel.FP32, depth3dRuntime = DepthRuntime.GPU),
            TheaterDepth3d.afterFailedLoad(asked, TheaterDepth3d.modelSpec(XrDepthModel.FP32, DepthRuntime.GPU), askedSpec))
        // Another choice since: it stays.
        val again = asked.copy(depth3dModel = XrDepthModel.EDGEPAD)
        assertEquals(again, TheaterDepth3d.afterFailedLoad(again, before, askedSpec))
    }

    @Test
    fun theProcessorIsOnlySpedUpWhileItComputesDepth() {
        fun synth(strength: Float) = TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig, strength)
        assertTrue(TheaterDepth3d.loadsProcessor(synth(1f), DepthRuntime.CPU, gpuFailed = false))
        assertFalse(TheaterDepth3d.loadsProcessor(synth(0f), DepthRuntime.CPU, gpuFailed = false))
        assertFalse(TheaterDepth3d.loadsProcessor(synth(1f), DepthRuntime.GPU, gpuFailed = false))
        assertTrue(TheaterDepth3d.loadsProcessor(synth(1f), DepthRuntime.GPU, gpuFailed = true))
        assertFalse(TheaterDepth3d.loadsProcessor(null, DepthRuntime.GPU, gpuFailed = true))
    }

    @Test
    fun strengthScalesTheParallaxOnly() {
        val base = assertNotNull(TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig))
        assertEquals(base, TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig, 1f))
        val half = assertNotNull(TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig, 0.5f))
        assertEquals(base.halfShift * 0.5f, half.halfShift, 1e-7f)
        assertEquals(base.convergence, half.convergence)
        // Above 100 % the D84 cap (P <= 3 %) may be exceeded on purpose; bad factors change nothing.
        val double = assertNotNull(TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig, 2f))
        assertEquals(base.halfShift * 2f, double.halfShift, 1e-7f)
        assertEquals(base, TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig, Float.NaN))
        assertNull(TheaterDepth3d.synthFor(false, StereoLayout.MONO, rig, 2f))
    }

    private fun assertPinned(asset: String, sha256: String) {
        // Unit tests run in the app module directory; the models are xr-flavor assets (ZD-8).
        val file = java.io.File("src/xr/assets/$asset")
        assertTrue(file.isFile, "missing ${file.absolutePath}")
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        assertEquals(sha256, digest.digest().joinToString("") { "%02x".format(it) })
    }

    @Test
    fun offByDefaultAndResolvedFromTheProfile() {
        assertFalse(XrViewSettings().depth3d)
        assertFalse(XrViewResolver.resolve(XrViewSettings()).depth3d)
        assertTrue(XrViewResolver.resolve(XrViewSettings(depth3d = true)).depth3d)
        // P3.5c defaults = today's behaviour; the resolved view carries the model and the strength.
        assertEquals(XrDepthModel.FP32, XrViewSettings().depth3dModel)
        assertEquals(0, XrViewSettings().depth3dStrength)
        val e = XrViewResolver.resolve(XrViewSettings(depth3dModel = XrDepthModel.INT8, depth3dStrength = 5, filmDepthStrength = -3))
        assertEquals(XrDepthModel.INT8, e.depth3dModel)
        assertEquals(1.5f, e.depth3dStrength)
        assertEquals(-3, e.filmDepthStrength)
        assertEquals(-10, XrViewSettings(depth3dStrength = -99).clamped().depth3dStrength)
        assertEquals(10, XrViewSettings(depth3dStrength = 900).clamped().depth3dStrength)
    }

    @Test
    fun onlyForMonoWithTheToggleOn() {
        assertNull(TheaterDepth3d.synthFor(false, StereoLayout.MONO, rig))
        val synth = assertNotNull(TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig))
        assertTrue(synth.halfShift > 0f && synth.halfShift * 2f <= 0.03f)
        assertEquals(0.5f, synth.convergence)
        assertNull(TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig, DepthStrength.gain(-10)), "P3.6: flat at -10")
        assertEquals(synth.halfShift * 2, TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig, DepthStrength.gain(10))!!.halfShift, 1e-6f)
        for (packing in StereoPacking.values().filter { it != StereoPacking.MONO }) {
            assertNull(TheaterDepth3d.synthFor(true, StereoLayout(packing), rig), "real stereo wins: $packing")
        }
    }

    @Test
    fun fallbackMapIsNearAtTheBottom() {
        val map = TheaterDepth3d.fallbackMap
        assertTrue(map.nearness(0, map.height - 1) > map.nearness(0, 0))
    }
}

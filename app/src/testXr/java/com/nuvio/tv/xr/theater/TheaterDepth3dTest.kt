package com.nuvio.tv.xr.theater

import com.nuvio.tv.xr.view.XrDepthModel
import com.nuvio.tv.xr.view.XrViewResolver
import com.nuvio.tv.xr.view.XrViewSettings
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
    fun modelAssetPerVariant() {
        assertEquals(TheaterDepth3d.MODEL_ASSET, TheaterDepth3d.modelAsset(XrDepthModel.FP32))
        assertEquals(TheaterDepth3d.MODEL_INT8_ASSET, TheaterDepth3d.modelAsset(XrDepthModel.INT8))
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
        assertEquals(100, XrViewSettings().depth3dStrengthPct)
        val e = XrViewResolver.resolve(XrViewSettings(depth3dModel = XrDepthModel.INT8, depth3dStrengthPct = 150))
        assertEquals(XrDepthModel.INT8, e.depth3dModel)
        assertEquals(1.5f, e.depth3dStrength)
        assertEquals(25, XrViewSettings(depth3dStrengthPct = 0).clamped().depth3dStrengthPct)
        assertEquals(200, XrViewSettings(depth3dStrengthPct = 900).clamped().depth3dStrengthPct)
    }

    @Test
    fun onlyForMonoWithTheToggleOn() {
        assertNull(TheaterDepth3d.synthFor(false, StereoLayout.MONO, rig))
        val synth = assertNotNull(TheaterDepth3d.synthFor(true, StereoLayout.MONO, rig))
        assertTrue(synth.halfShift > 0f && synth.halfShift * 2f <= 0.03f)
        assertEquals(0.5f, synth.convergence)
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

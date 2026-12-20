package com.nuvio.tv.xr.theater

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
    fun bundledModelMatchesItsPin() {
        // Unit tests run in the app module directory; the model is an xr-flavor asset (ZD-8).
        val file = java.io.File("src/xr/assets/${TheaterDepth3d.MODEL_ASSET}")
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
        assertEquals(TheaterDepth3d.MODEL_SHA256, digest.digest().joinToString("") { "%02x".format(it) })
    }

    @Test
    fun offByDefaultAndResolvedFromTheProfile() {
        assertFalse(XrViewSettings().depth3d)
        assertFalse(XrViewResolver.resolve(XrViewSettings()).depth3d)
        assertTrue(XrViewResolver.resolve(XrViewSettings(depth3d = true)).depth3d)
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

package com.nuvio.tv.xr.theater

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.xr.view.XrEnvironmentMode
import com.nuvio.tv.xr.view.XrViewResolver
import com.nuvio.tv.xr.view.XrViewSettings
import com.nuvio.tv.xr.view.XrViewSettingsCodec
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.math.VrProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TheaterGlowTest {
    private val on = XrViewSettings(glow = XrGlowMode.PICTURE)

    @Test
    fun onlyWhereTheUserAllowsIt() {
        val allowed = XrEnvironmentMode.entries.filter { TheaterGlow.allowed(it, vrVideo = false) } - XrEnvironmentMode.TEST_ROOM
        assertEquals(listOf(XrEnvironmentMode.BLACK, XrEnvironmentMode.HOME_THEATER, XrEnvironmentMode.PASSTHROUGH), allowed)
        assertTrue(XrEnvironmentMode.entries.none { TheaterGlow.allowed(it, vrVideo = true) })
    }

    @Test
    fun followsWhatIsReallyShown() {
        assertNull(XrViewResolver.resolve(XrViewSettings.DEFAULT).glow)
        assertEquals(XrQuad.Glow.Mode.PICTURE, XrViewResolver.resolve(on).glow?.mode)
        assertNull(XrViewResolver.resolve(on.copy(environment = XrEnvironmentMode.CAMP)).glow)
        // A scene that did not load is black, and black may glow.
        val failed = XrViewResolver.resolve(on.copy(environment = XrEnvironmentMode.CAMP), unavailable = setOf(XrEnvironmentMode.CAMP))
        assertEquals(XrQuad.Glow.Mode.PICTURE, failed.glow?.mode)
        assertNull(XrViewResolver.resolve(on, detectedProjection = VrProjection.ERP_360).glow)
        val home = XrViewResolver.resolve(on.copy(environment = XrEnvironmentMode.HOME_THEATER)).glow!!
        assertTrue(home.gapM > XrQuad.Glow.DEFAULT_GAP_M)
    }

    @Test
    fun brightness() {
        assertEquals(0.05f, TheaterGlow.strength(XrGlowMode.NEUTRAL, 20), 1e-6f)
        assertEquals(0.10f, TheaterGlow.strength(XrGlowMode.NEUTRAL, 100), 1e-6f)
        assertEquals(0.12f, TheaterGlow.strength(XrGlowMode.PICTURE, TheaterGlow.DEFAULT_BRIGHTNESS_PCT), 1e-6f)
        assertEquals(0.6f, TheaterGlow.strength(XrGlowMode.PICTURE, 500), 1e-6f)
        assertEquals(40, TheaterGlow.steppedBrightness(20, up = true))
        assertEquals(20, TheaterGlow.steppedBrightness(20, up = false))
        assertEquals(100, TheaterGlow.steppedBrightness(100, up = true))
    }

    @Test
    fun modeSteps() {
        assertEquals(XrGlowMode.NEUTRAL, TheaterGlow.steppedMode(XrGlowMode.OFF, up = true))
        assertEquals(XrGlowMode.OFF, TheaterGlow.steppedMode(XrGlowMode.PICTURE, up = true))
        assertEquals(XrGlowMode.PICTURE, TheaterGlow.steppedMode(XrGlowMode.OFF, up = false))
    }

    @Test
    fun isStored() {
        val prefs = mutablePreferencesOf()
        val settings = on.copy(glowBrightnessPct = 60)
        XrViewSettingsCodec.writeDefaults(prefs, settings)
        assertEquals(settings, XrViewSettingsCodec.readDefaults(prefs))
        prefs[stringPreferencesKey("view.glow")] = "LATER"
        prefs[XrViewSettingsCodec.KEY_GLOW_BRIGHTNESS] = 900
        val read = XrViewSettingsCodec.readDefaults(prefs)
        assertEquals(XrGlowMode.OFF, read.glow)
        assertEquals(100, read.glowBrightnessPct)
        assertFalse(XrViewSettingsCodec.readDefaults(mutablePreferencesOf()).glow != XrGlowMode.OFF)
    }
}

package com.nuvio.tv.xr.view

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.TestPreferencesStore
import com.nuvio.tv.xr.theater.DepthStrength
import com.nuvio.tv.xr.theater.PictureSharpness
import com.nuvio.xr.runtime.depth.DepthRuntime
import com.nuvio.xr.runtime.math.ScreenRigSettings
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class XrViewSettingsStoreTest {

    @Test
    fun defaultsRoundTrip() {
        val s = XrViewSettings(screenWidthM = 3.1f, distanceM = 4f, curvature = 0.4f, tiltDeg = -20f, heightM = 0.3f,
            stereoMode = XrStereoMode.TB_FULL, swapEyes = true, subtitleDepthM = 0.1f, environment = XrEnvironmentMode.PASSTHROUGH)
        val prefs = mutablePreferencesOf()
        XrViewSettingsCodec.writeDefaults(prefs, s)
        assertEquals(s, XrViewSettingsCodec.readDefaults(prefs))
        assertEquals(XrViewSettingsCodec.VERSION, prefs[XrViewSettingsCodec.KEY_VERSION])
        assertEquals(3.1f, prefs[androidx.datastore.preferences.core.floatPreferencesKey(ScreenRigSettings.KEY_WIDTH)],
            "rig keys use the ScreenRigSettings names")
    }

    /** BL21: what was stored before the depth was drawn (the 2 cm default, or a try on the slider) must not move anything. */
    @Test
    fun oldSubtitleDepthIsIgnored() {
        val prefs = mutablePreferencesOf()
        for (old in listOf(0.02f, 0.5f)) {
            prefs[androidx.datastore.preferences.core.floatPreferencesKey("view.subtitleDepthM")] = old
            assertEquals(0f, XrViewSettingsCodec.readDefaults(prefs).subtitleDepthM)
        }
        XrViewSettingsCodec.writeDefaults(prefs, XrViewSettings(subtitleDepthM = 0.3f))
        assertEquals(0.3f, XrViewSettingsCodec.readDefaults(prefs).subtitleDepthM)
    }

    @Test
    fun depthModelAndStrengthRoundTripAndFallBack() {
        val s = XrViewSettings(depth3d = true, depth3dModel = XrDepthModel.INT8, depth3dStrength = 7, filmDepthStrength = -4,
            depth3dRuntime = DepthRuntime.GPU)
        val prefs = mutablePreferencesOf()
        XrViewSettingsCodec.writeDefaults(prefs, s)
        assertEquals(s, XrViewSettingsCodec.readDefaults(prefs))
        prefs[XrViewSettingsCodec.KEY_DEPTH3D_MODEL] = "FP16"
        prefs[XrViewSettingsCodec.KEY_DEPTH3D_RUNTIME] = "NPU"
        prefs[XrViewSettingsCodec.KEY_DEPTH3D_STRENGTH] = 5000
        val r = XrViewSettingsCodec.readDefaults(prefs)
        assertEquals(XrDepthModel.FP32, r.depth3dModel)
        assertEquals(DepthRuntime.CPU, r.depth3dRuntime)
        assertEquals(DepthStrength.MAX, r.depth3dStrength)
    }

    @Test
    fun sharpnessRoundTripsAndIsClamped() {
        val prefs = mutablePreferencesOf()
        assertEquals(0, XrViewSettingsCodec.readDefaults(prefs).sharpness, "off unless chosen")
        XrViewSettingsCodec.writeDefaults(prefs, XrViewSettings(sharpness = 3))
        assertEquals(3, XrViewSettingsCodec.readDefaults(prefs).sharpness)
        prefs[XrViewSettingsCodec.KEY_SHARPNESS] = 99
        assertEquals(PictureSharpness.MAX, XrViewSettingsCodec.readDefaults(prefs).sharpness)
        assertEquals(null, PictureSharpness.amount(0), "0 leaves the film as it was")
        val amounts = (1..PictureSharpness.MAX).map { PictureSharpness.amount(it)!! }
        assertEquals(amounts.distinct().sorted(), amounts)
        assertTrue(amounts.first() > 0f, "without sharpening a step looks like 0 on the headset")
    }

    /** P3.6: the percentage of 2D to 3D that was stored before becomes a step of the new slider, once. */
    @Test
    fun oldDepthPercentageBecomesAStep() {
        for ((pct, level) in mapOf(100 to 0, 25 to -7, 150 to 5, 200 to 10, 175 to 8)) {
            val prefs = mutablePreferencesOf(XrViewSettingsCodec.KEY_DEPTH3D_STRENGTH_PCT to pct)
            val r = XrViewSettingsCodec.readDefaults(prefs)
            assertEquals(level, r.depth3dStrength, "$pct %")
            assertEquals(0, r.filmDepthStrength)
            XrViewSettingsCodec.writeDefaults(prefs, r.copy(depth3dStrength = 1))
            assertNull(prefs[XrViewSettingsCodec.KEY_DEPTH3D_STRENGTH_PCT])
            assertEquals(1, XrViewSettingsCodec.readDefaults(prefs).depth3dStrength)
        }
    }

    /** P3.6: "3D position" (P7.8) is gone. A title that has one stored is shown without it, and everything else stays. */
    @Test
    fun oldFilmPositionOfATitleIsForgotten() {
        val prefs = mutablePreferencesOf(XrViewSettingsCodec.KEY_TITLE_OVERRIDES to
            """{"only":{"f":75,"t":1},"both":{"s":"SBS_FULL","w":true,"f":-50,"t":2},"odd":{"f":"x","t":3}}""")
        assertEquals(setOf("both"), XrViewSettingsCodec.readTitleOverrides(prefs).keys)
        assertTrue(XrViewSettingsCodec.readTitleOverride(prefs, "only").isEmpty)
        assertTrue(XrViewSettingsCodec.readTitleOverride(prefs, "odd").isEmpty)
        val both = XrTitleOverride(stereoMode = XrStereoMode.SBS_FULL, swapEyes = true)
        assertEquals(both, XrViewSettingsCodec.readTitleOverride(prefs, "both"))
        XrViewSettingsCodec.writeTitleOverride(prefs, "new", XrTitleOverride(swapEyes = true), 4)
        assertEquals(both, XrViewSettingsCodec.readTitleOverride(prefs, "both"))
        assertFalse("\"f\"" in prefs[XrViewSettingsCodec.KEY_TITLE_OVERRIDES]!!)
        assertTrue(XrTitleOverride().isEmpty)
    }

    @Test
    fun deviceStatsAreOffByDefaultStoredAndResolved() {
        assertEquals(false, XrViewSettingsCodec.readDefaults(mutablePreferencesOf()).deviceStats)
        val prefs = mutablePreferencesOf()
        XrViewSettingsCodec.writeDefaults(prefs, XrViewSettings(deviceStats = true))
        val r = XrViewSettingsCodec.readDefaults(prefs)
        assertEquals(true, r.deviceStats)
        assertEquals(true, XrViewResolver.resolve(r).deviceStats)
    }

    @Test
    fun emptyOrBadValuesReadAsClampedDefaults() {
        assertEquals(XrViewSettings.DEFAULT, XrViewSettingsCodec.readDefaults(mutablePreferencesOf()))
        val prefs = mutablePreferencesOf()
        prefs[XrViewSettingsCodec.KEY_DISTANCE] = 99f
        prefs[XrViewSettingsCodec.KEY_STEREO_MODE] = "SBS_QUARTER"
        prefs[XrViewSettingsCodec.KEY_ENVIRONMENT] = "SPACE"
        val r = XrViewSettingsCodec.readDefaults(prefs)
        assertEquals(ScreenRigSettings.MAX_DISTANCE_M, r.distanceM)
        assertEquals(XrStereoMode.AUTO, r.stereoMode)
        assertEquals(XrEnvironmentMode.BLACK, r.environment)
    }

    @Test
    fun titleOverridesSetReadRemove() {
        val prefs = mutablePreferencesOf()
        XrViewSettingsCodec.writeTitleOverride(prefs, "a", XrTitleOverride(XrStereoMode.SBS_HALF, true), 10)
        XrViewSettingsCodec.writeTitleOverride(prefs, "b", XrTitleOverride(swapEyes = false), 11)
        assertEquals(XrTitleOverride(XrStereoMode.SBS_HALF, true), XrViewSettingsCodec.readTitleOverride(prefs, "a"))
        assertEquals(XrTitleOverride(swapEyes = false), XrViewSettingsCodec.readTitleOverride(prefs, "b"))
        assertEquals(XrTitleOverride.NONE, XrViewSettingsCodec.readTitleOverride(prefs, "c"))
        XrViewSettingsCodec.writeTitleOverride(prefs, "a", XrTitleOverride.NONE, 12)
        assertEquals(XrTitleOverride.NONE, XrViewSettingsCodec.readTitleOverride(prefs, "a"))
        XrViewSettingsCodec.writeTitleOverride(prefs, "b", XrTitleOverride.NONE, 13)
        assertNull(prefs[XrViewSettingsCodec.KEY_TITLE_OVERRIDES], "no entries: key removed")
    }

    @Test
    fun titleOverridesKeepTheMostRecent() {
        val prefs = mutablePreferencesOf()
        val n = XrViewSettingsCodec.MAX_TITLE_OVERRIDES
        for (i in 0..n) XrViewSettingsCodec.writeTitleOverride(prefs, "k$i", XrTitleOverride(XrStereoMode.MONO), i.toLong())
        val all = XrViewSettingsCodec.readTitleOverrides(prefs)
        assertEquals(n, all.size)
        assertEquals(XrTitleOverride.NONE, XrViewSettingsCodec.readTitleOverride(prefs, "k0"), "oldest dropped")
        assertEquals(XrTitleOverride(XrStereoMode.MONO), XrViewSettingsCodec.readTitleOverride(prefs, "k$n"))
    }

    @Test
    fun brokenTitleJsonReadsAsEmpty() {
        val prefs = mutablePreferencesOf(stringPreferencesKey("title.overrides") to "{not json")
        assertEquals(emptyMap(), XrViewSettingsCodec.readTitleOverrides(prefs))
        prefs[XrViewSettingsCodec.KEY_TITLE_OVERRIDES] = """{"a":{"s":"NOPE","w":"x"},"b":3,"c":{"s":"TB_HALF"}}"""
        assertEquals(mapOf("c" to XrTitleOverride(XrStereoMode.TB_HALF)), XrViewSettingsCodec.readTitleOverrides(prefs).mapValues { it.value.override })
        XrViewSettingsCodec.writeTitleOverride(prefs, "d", XrTitleOverride(swapEyes = true), 1)
        assertEquals(setOf("c", "d"), XrViewSettingsCodec.readTitleOverrides(prefs).keys)
    }

    @Test
    fun storeFollowsTheActiveProfile() = runTest {
        val stores = mapOf(1 to TestPreferencesStore(), 2 to TestPreferencesStore())
        val profile = MutableStateFlow(1)
        val store = XrViewSettingsStore({ stores.getValue(it) }, profile, { 5L })
        store.setDefaults(XrViewSettings(distanceM = 3f))
        store.setTitleOverride("t", XrTitleOverride(XrStereoMode.SBS_FULL))
        assertEquals(3f, store.defaults.first().distanceM)
        assertEquals(XrTitleOverride(XrStereoMode.SBS_FULL), store.titleOverride("t").first())
        profile.value = 2
        assertEquals(XrViewSettings.DEFAULT, store.defaults.first(), "profile 2 has its own defaults")
        assertEquals(XrTitleOverride.NONE, store.titleOverride("t").first())
        assertEquals(3f, XrViewSettingsCodec.readDefaults(stores.getValue(1).value).distanceM)
    }

    /** BL52: what the former two rows ("2D to 3D" and "2D to 3D model") stored means the same in the one row. */
    @Test
    fun formerDepthRowsKeepTheirMeaning() {
        fun stored(on: Boolean, model: String?) = mutablePreferencesOf().let {
            it[XrViewSettingsCodec.KEY_DEPTH3D] = on
            if (model != null) it[XrViewSettingsCodec.KEY_DEPTH3D_MODEL] = model
            XrViewSettingsCodec.readDefaults(it)
        }
        for (model in listOf("FP32", "INT8")) {
            assertEquals(false, stored(false, model).depth3d)
            assertEquals(true to XrDepthModel.valueOf(model), stored(true, model).let { it.depth3d to it.depth3dModel })
        }
        assertEquals(true to XrDepthModel.FP32, stored(true, null).let { it.depth3d to it.depth3dModel })
    }
}

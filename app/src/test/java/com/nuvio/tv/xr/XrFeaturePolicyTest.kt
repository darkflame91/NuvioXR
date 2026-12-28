package com.nuvio.tv.xr

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.local.Dv7HandlingMode
import com.nuvio.tv.data.local.FrameRateMatchingMode
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class XrFeaturePolicyTest {

    /** Every TV-only option switched on (non-default), plus a few unrelated fields changed. */
    private val allTvOptionsOn = PlayerSettings(
        internalPlayerEngine = InternalPlayerEngine.AUTO,
        autoSwitchInternalPlayerOnError = true,
        tunnelingEnabled = true,
        forceOpticalPassthrough = true,
        frameRateMatchingMode = FrameRateMatchingMode.START_STOP,
        resolutionMatchingEnabled = true,
        dv7HandlingMode = Dv7HandlingMode.DV81_LIBDOVI,
        dv5ToDv81Enabled = true,
        dv7ToDv81PreserveMappingEnabled = true,
        dv7LibdoviModeOverride = 3,
        stripHdr10PlusSei = true,
        playbackIssueReportsEnabled = true,
        downmixEnabled = true,
        decoderPriority = 2,
        skipSilence = true
    )

    @Test
    fun `non-xr adjust is identity`() {
        assertSame(allTvOptionsOn, XrFeaturePolicy.adjust(allTvOptionsOn, isXr = false))
        val defaults = PlayerSettings()
        assertSame(defaults, XrFeaturePolicy.adjust(defaults, isXr = false))
    }

    @Test
    fun `xr adjust clamps every TV-only field`() {
        val adjusted = XrFeaturePolicy.adjust(allTvOptionsOn, isXr = true)
        assertEquals(InternalPlayerEngine.EXOPLAYER, adjusted.internalPlayerEngine)
        assertFalse(adjusted.autoSwitchInternalPlayerOnError)
        assertFalse(adjusted.tunnelingEnabled)
        assertFalse(adjusted.effectiveTunnelingEnabled)
        assertFalse(adjusted.forceOpticalPassthrough)
        assertEquals(FrameRateMatchingMode.OFF, adjusted.frameRateMatchingMode)
        assertFalse(adjusted.resolutionMatchingEnabled)
        assertEquals(Dv7HandlingMode.STRIP_DV, adjusted.dv7HandlingMode)
        assertEquals(XrFeaturePolicy.XR_DV_HANDLING_MODE, adjusted.dv7HandlingMode)
        assertFalse(adjusted.dv5ToDv81Enabled)
        assertFalse(adjusted.dv7ToDv81PreserveMappingEnabled)
        assertEquals(-1, adjusted.dv7LibdoviModeOverride)
        assertFalse(adjusted.stripHdr10PlusSei)
        assertFalse(adjusted.playbackIssueReportsEnabled)
    }

    @Test
    fun `xr adjust leaves non-TV fields alone`() {
        val adjusted = XrFeaturePolicy.adjust(allTvOptionsOn, isXr = true)
        val expected = allTvOptionsOn.copy(
            internalPlayerEngine = InternalPlayerEngine.EXOPLAYER,
            autoSwitchInternalPlayerOnError = false,
            tunnelingEnabled = false,
            forceOpticalPassthrough = false,
            frameRateMatchingMode = FrameRateMatchingMode.OFF,
            resolutionMatchingEnabled = false,
            dv7HandlingMode = Dv7HandlingMode.STRIP_DV,
            dv5ToDv81Enabled = false,
            dv7ToDv81PreserveMappingEnabled = false,
            dv7LibdoviModeOverride = -1,
            stripHdr10PlusSei = false,
            playbackIssueReportsEnabled = false
        )
        assertEquals(expected, adjusted)
        assertTrue(adjusted.downmixEnabled)
        assertEquals(2, adjusted.decoderPriority)
    }

    @Test
    fun `xr adjust maps only AUTO engine to EXOPLAYER`() {
        for ((stored, expected) in listOf(
            InternalPlayerEngine.AUTO to InternalPlayerEngine.EXOPLAYER,
            InternalPlayerEngine.EXOPLAYER to InternalPlayerEngine.EXOPLAYER,
            InternalPlayerEngine.MVP_PLAYER to InternalPlayerEngine.MVP_PLAYER
        )) {
            val adjusted = XrFeaturePolicy.adjust(PlayerSettings(internalPlayerEngine = stored), isXr = true)
            assertEquals(expected, adjusted.internalPlayerEngine, "stored $stored")
        }
    }

    @Test
    fun `xr adjust is idempotent`() {
        val once = XrFeaturePolicy.adjust(allTvOptionsOn, isXr = true)
        assertEquals(once, XrFeaturePolicy.adjust(once, isXr = true))
    }

    @Test
    fun `flags follow the build flavor`() {
        val xr = BuildConfig.IS_XR_BUILD
        assertEquals(xr, XrFeaturePolicy.isXr)
        assertEquals(xr, XrFeaturePolicy.hideTvAudioOptions)
        assertEquals(xr, XrFeaturePolicy.hideTvVideoSection)
        assertEquals(xr, XrFeaturePolicy.hideAutoEngine)
        assertEquals(xr, XrFeaturePolicy.hideAppIconPicker)
        assertEquals(xr, XrFeaturePolicy.hideSentryReports)
        assertEquals(xr, XrFeaturePolicy.hidePlaybackReports)
        assertEquals(!xr, XrFeaturePolicy.allowAmbient)
        val settings = allTvOptionsOn
        assertEquals(XrFeaturePolicy.adjust(settings, xr), XrFeaturePolicy.adjustPlayerSettings(settings))
    }
}

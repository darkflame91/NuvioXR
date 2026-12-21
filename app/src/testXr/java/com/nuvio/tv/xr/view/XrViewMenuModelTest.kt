package com.nuvio.tv.xr.view

import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class XrViewMenuModelTest {

    @Test
    fun snapStepMovesToTheNextGridPoint() {
        assertEquals(110f, XrViewMenuModel.snapStep(108.4f, 10f, 30f, 300f, up = true))
        assertEquals(100f, XrViewMenuModel.snapStep(108.4f, 10f, 30f, 300f, up = false))
        assertEquals(120f, XrViewMenuModel.snapStep(110f, 10f, 30f, 300f, up = true), "on the grid: a whole step")
        assertEquals(0.4f, XrViewMenuModel.snapStep(0.3f, 0.1f, -1.5f, 1.5f, up = true), 1e-5f)
        assertEquals(0.2f, XrViewMenuModel.snapStep(0.3f, 0.1f, -1.5f, 1.5f, up = false), 1e-5f)
        assertEquals(300f, XrViewMenuModel.snapStep(299f, 10f, 30f, 300f, up = true), "clamped to the range")
        assertEquals(30f, XrViewMenuModel.snapStep(31f, 10f, 30f, 300f, up = false))
        assertEquals(-5f, XrViewMenuModel.snapStep(0f, 5f, -45f, 45f, up = false))
    }

    @Test
    fun controlsReadWriteAndStepTheDefaults() {
        val d = XrViewSettings.DEFAULT
        // Default 2.4 m wide 16:9 = 108 in diagonal.
        assertEquals("108 in", XrViewControl.SIZE.format(d))
        val bigger = XrViewControl.SIZE.stepped(d, up = true)
        assertEquals(110f, XrViewControl.SIZE.read(bigger), 0.01f)
        assertEquals("2.50 m", XrViewControl.DISTANCE.format(d))
        assertEquals(2.75f, XrViewControl.DISTANCE.stepped(d, up = true).distanceM)
        assertEquals(0.1f, XrViewControl.CURVE.stepped(d, up = true).curvature, 1e-5f)
        assertEquals("0 %", XrViewControl.CURVE.format(d))
        assertEquals(-5f, XrViewControl.TILT.stepped(d, up = false).tiltDeg)
        assertEquals("-5°", XrViewControl.TILT.format(-5f))
        assertEquals("+5°", XrViewControl.TILT.format(5f))
        assertEquals("0°", XrViewControl.TILT.format(0f))
        assertEquals("+0.3 m", XrViewControl.HEIGHT.format(0.3f))
        assertEquals("0.0 m", XrViewControl.HEIGHT.format(-0.01f), "no negative zero")
        assertEquals("2 cm", XrViewControl.SUBTITLE_DEPTH.format(d))
        assertEquals(0.05f, XrViewControl.SUBTITLE_DEPTH.stepped(d, up = true).subtitleDepthM, 1e-5f)
        assertEquals(0f, XrViewControl.SUBTITLE_DEPTH.stepped(d, up = false).subtitleDepthM)
        // Only the row's field changes.
        val tilted = XrViewControl.TILT.stepped(d, up = true)
        assertEquals(d.copy(tiltDeg = 5f), tilted)
    }

    @Test
    fun depthStrengthStepsIn25PercentWithinRange() {
        assertEquals(125, XrViewMenuActions.steppedStrength(100, up = true))
        assertEquals(75, XrViewMenuActions.steppedStrength(100, up = false))
        assertEquals(200, XrViewMenuActions.steppedStrength(200, up = true))
        assertEquals(25, XrViewMenuActions.steppedStrength(25, up = false))
        assertEquals(125, XrViewMenuActions.steppedStrength(110, up = true), "snaps to the grid")
        assertFalse(XrViewMenuActions.canStepDepthStrength(200, up = true))
        assertFalse(XrViewMenuActions.canStepDepthStrength(25, up = false))
        assertTrue(XrViewMenuActions.canStepDepthStrength(100, up = true) && XrViewMenuActions.canStepDepthStrength(100, up = false))
    }

    @Test
    fun rangeEndsDisableTheStepButtons() {
        val near = XrViewSettings(distanceM = 1f)
        assertFalse(XrViewControl.DISTANCE.canStep(near, up = false))
        assertTrue(XrViewControl.DISTANCE.canStep(near, up = true))
        val flat = XrViewSettings.DEFAULT
        assertFalse(XrViewControl.CURVE.canStep(flat, up = false))
        // Subtitle depth: at most half the distance (1 m → 50 cm).
        val deep = XrViewControl.SUBTITLE_DEPTH.write(near, 80f)
        assertEquals(0.5f, deep.subtitleDepthM, 1e-5f)
        assertFalse(XrViewControl.SUBTITLE_DEPTH.canStep(deep, up = true))
        // Non-finite input changes nothing; out-of-range is clamped to the menu range.
        assertEquals(flat, XrViewControl.DISTANCE.write(flat, Float.NaN))
        assertEquals(10f, XrViewControl.DISTANCE.write(flat, 50f).distanceM)
    }

    @Test
    fun stereoCyclesAndParses() {
        assertEquals(XrStereoMode.MONO, XrViewMenuModel.nextStereo(XrStereoMode.AUTO, up = true))
        assertEquals(XrStereoMode.TB_FULL, XrViewMenuModel.nextStereo(XrStereoMode.AUTO, up = false), "wraps")
        assertEquals(XrStereoMode.AUTO, XrViewMenuModel.nextStereo(XrStereoMode.TB_FULL, up = true))
        assertEquals(XrStereoMode.entries.toSet(), XrViewMenuModel.STEREO_MODES.toSet(), "every mode is offered")
        assertEquals(listOf(XrEnvironmentMode.BLACK), XrViewMenuModel.ENVIRONMENTS, "passthrough hidden until P2.8")
        assertEquals(XrStereoMode.AUTO, XrViewMenuActions.parseStereo("Auto"))
        assertEquals(XrStereoMode.MONO, XrViewMenuActions.parseStereo("2d"))
        assertEquals(XrStereoMode.SBS_HALF, XrViewMenuActions.parseStereo("hsbs"))
        assertEquals(XrStereoMode.TB_FULL, XrViewMenuActions.parseStereo("TB_FULL"))
        assertNull(XrViewMenuActions.parseStereo("nope"))
        assertEquals(XrViewControl.SUBTITLE_DEPTH, XrViewControl.parse("subdepth"))
        assertNull(XrViewControl.parse("yaw"))
    }

    @Test
    fun titleRowsShowTheTitleChoiceElseTheDefault() {
        val base = TheaterViewSettings.State(defaults = XrViewSettings(swapEyes = true), titleKey = "t",
            detected = StereoLayout(StereoPacking.SBS_HALF))
        val r = XrViewMenuModel.titleRows(base)
        assertEquals(XrStereoMode.AUTO, r.stereoMode)
        assertFalse(r.stereoFromTitle)
        assertTrue(r.swapEyes)
        assertEquals(StereoPacking.SBS_HALF, r.detected)
        assertTrue(r.enabled)
        assertFalse(r.hasOverride)
        val t = XrViewMenuModel.titleRows(base.copy(titleOverride = XrTitleOverride(XrStereoMode.MONO, swapEyes = false)))
        assertEquals(XrStereoMode.MONO, t.stereoMode)
        assertTrue(t.stereoFromTitle && t.swapFromTitle && t.hasOverride)
        assertFalse(t.swapEyes)
        assertFalse(XrViewMenuModel.titleRows(base.copy(titleKey = null)).enabled, "no title: rows disabled")
    }

    @Test
    fun titleRowsCarryTheDetectedMvCodec() {
        // HF5: the Auto label names MV-HEVC / MVC ("Auto (MVC 3D)"), so the rows pass the detected stream layout on.
        val s = TheaterViewSettings.State(titleKey = "t", detected = StereoLayout(StereoPacking.FRAME_SEQUENTIAL),
            detectedFormat = com.nuvio.tv.xr.detect.StereoLayout.MVC)
        val r = XrViewMenuModel.titleRows(s)
        assertEquals(StereoPacking.FRAME_SEQUENTIAL, r.detected)
        assertEquals(com.nuvio.tv.xr.detect.StereoLayout.MVC, r.detectedFormat)
        assertNull(XrViewMenuModel.titleRows(TheaterViewSettings.State()).detectedFormat)
    }
}

package com.nuvio.tv.xr.view

import com.nuvio.xr.runtime.depth.DepthRuntime
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.tv.xr.env.EnvironmentCatalog
import com.nuvio.tv.xr.env.EnvironmentProblem
import com.nuvio.tv.xr.detect.StereoLayout as DetectedLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.VrProjection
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
        assertEquals("0 cm", XrViewControl.SUBTITLE_DEPTH.format(d))
        assertEquals(0.1f, XrViewControl.SUBTITLE_DEPTH.stepped(d, up = true).subtitleDepthM, 1e-5f)
        assertEquals(0f, XrViewControl.SUBTITLE_DEPTH.stepped(d, up = false).subtitleDepthM)
        // Only the row's field changes.
        val tilted = XrViewControl.TILT.stepped(d, up = true)
        assertEquals(d.copy(tiltDeg = 5f), tilted)
    }

    @Test
    fun subtitleDepthRowIsOffWhileTheDiscSetsIt() {
        assertTrue(XrViewControl.SUBTITLE_DEPTH in XrViewMenuModel.MENU_CONTROLS)
        val d = XrViewSettings(subtitleDepthM = 0.1f)
        val free = TheaterViewSettings.State(defaults = d)
        val byDisc = free.copy(discSubtitleDepth = true)
        for (up in listOf(true, false)) {
            assertTrue(XrViewMenuModel.canStep(XrViewControl.SUBTITLE_DEPTH, free, up))
            assertFalse(XrViewMenuModel.canStep(XrViewControl.SUBTITLE_DEPTH, byDisc, up))
            assertTrue(XrViewMenuModel.canStep(XrViewControl.SIZE, byDisc, up), "the other rows stay")
        }
        assertTrue(XrViewMenuModel.setByDisc(XrViewControl.SUBTITLE_DEPTH, byDisc))
        assertFalse(XrViewMenuModel.setByDisc(XrViewControl.DISTANCE, byDisc))
        assertFalse(XrViewMenuModel.canStep(XrViewControl.SUBTITLE_DEPTH, TheaterViewSettings.State(), up = false), "0 cm is the least")
        // In front of VR video there is no screen to set up, but the subtitles still have a depth.
        val vr = free.copy(effective = free.effective.copy(projection = com.nuvio.xr.runtime.math.VrProjection.ERP_180))
        assertTrue(XrViewMenuModel.canStep(XrViewControl.SUBTITLE_DEPTH, vr, up = true))
        assertFalse(XrViewMenuModel.canStep(XrViewControl.SIZE, vr, up = true))
    }

    @Test
    fun subtitleDepthInVrVideoEndsHalfWayToItsNearRig() {
        val row = XrViewControl.SUBTITLE_DEPTH
        val d = XrViewSettings(distanceM = 5f, subtitleDepthM = 2f)
        val flat = TheaterViewSettings.State(defaults = d)
        val vr = flat.copy(effective = flat.effective.copy(projection = com.nuvio.xr.runtime.math.VrProjection.ERP_180,
            rig = XrVrPanel.rig(0f)))
        assertEquals(250f, XrViewMenuModel.max(row, flat))
        assertEquals(200f, XrViewMenuModel.value(row, flat))
        assertEquals(100f, XrViewMenuModel.max(row, vr))
        assertEquals(100f, XrViewMenuModel.value(row, vr))
        assertFalse(XrViewMenuModel.canStep(row, vr, up = true))
        assertTrue(XrViewMenuModel.canStep(row, vr, up = false))
        assertEquals(2f, vr.defaults.subtitleDepthM, "looking changes nothing")
        assertEquals(0.9f, row.stepped(vr.defaults, up = false, XrViewMenuModel.max(row, vr)).subtitleDepthM, 1e-5f)
        // A near screen still limits what can be stored.
        val near = vr.copy(defaults = XrViewSettings(distanceM = 1f, subtitleDepthM = 0.5f))
        assertFalse(XrViewMenuModel.canStep(row, near, up = true))
    }

    /** One row for the film's own 3D and for 2D to 3D, each with its own value. */
    @Test
    fun depthStrengthRowShowsThe3dOnTheScreen() {
        val settings = XrViewSettings(filmDepthStrength = 10, depth3dStrength = -4)
        fun row(film: StereoLayout, depth3d: Boolean) = settings.copy(depth3d = depth3d).let {
            XrViewMenuModel.depthStrengthRow(TheaterViewSettings.State(defaults = it, effective = XrViewResolver.resolve(it, detected = film)))
        }
        val sbs = StereoLayout(StereoPacking.SBS_FULL)
        assertEquals(XrViewMenuModel.DepthStrengthRow("+10", canDec = true, canInc = false), row(sbs, depth3d = false))
        assertEquals(row(sbs, depth3d = false), row(sbs, depth3d = true), "the film's own 3D wins")
        assertEquals(XrViewMenuModel.DepthStrengthRow("-4", canDec = true, canInc = true), row(StereoLayout.MONO, depth3d = true))
        assertEquals(XrViewMenuModel.DepthStrengthRow(null, canDec = false, canInc = false), row(StereoLayout.MONO, depth3d = false))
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
        assertEquals(XrStereoMode.FRAME_SEQUENTIAL, XrViewMenuModel.nextStereo(XrStereoMode.AUTO, up = false), "wraps")
        assertEquals(XrStereoMode.AUTO, XrViewMenuModel.nextStereo(XrStereoMode.FRAME_SEQUENTIAL, up = true))
        assertEquals(XrStereoMode.entries.toSet(), XrViewMenuModel.STEREO_MODES.toSet(), "every mode is offered")
        assertEquals(XrStereoMode.AUTO, XrViewMenuActions.parseStereo("Auto"))
        assertEquals(XrStereoMode.MONO, XrViewMenuActions.parseStereo("2d"))
        assertEquals(XrStereoMode.SBS_HALF, XrViewMenuActions.parseStereo("hsbs"))
        assertEquals(XrStereoMode.TB_FULL, XrViewMenuActions.parseStereo("TB_FULL"))
        assertEquals(XrStereoMode.FRAME_SEQUENTIAL, XrViewMenuActions.parseStereo("frame_sequential"))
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
        assertTrue(r.enabled)
        assertFalse(r.hasOverride)
        val t = XrViewMenuModel.titleRows(base.copy(titleOverride = XrTitleOverride(XrStereoMode.MONO, swapEyes = false)))
        assertEquals(XrStereoMode.MONO, t.stereoMode)
        assertTrue(t.stereoFromTitle && t.swapFromTitle && t.hasOverride)
        assertFalse(t.swapEyes)
        assertFalse(XrViewMenuModel.titleRows(base.copy(titleKey = null)).enabled, "no title: rows disabled")
    }

    /** The menu's state as [TheaterViewSettings] builds it: the effective view is the resolver's. */
    private fun rendered(
        detected: StereoPacking?,
        format: DetectedLayout? = null,
        defaults: XrViewSettings = XrViewSettings.DEFAULT,
        title: XrTitleOverride = XrTitleOverride.NONE,
        debug: StereoLayout? = null,
    ): XrRenderedType {
        val layout = detected?.let { StereoLayout(it) }
        return XrViewMenuModel.renderedType(
            TheaterViewSettings.State(
                defaults = defaults, titleKey = "k", titleOverride = title, detected = layout, detectedFormat = format,
                effective = XrViewResolver.resolve(defaults, title, layout, debug),
            ),
        )
    }

    @Test
    fun autoNamesEveryRenderedMode() {
        assertEquals(XrRenderedType.DETECTING, rendered(null))
        assertEquals(XrRenderedType.MONO, rendered(StereoPacking.MONO, DetectedLayout.MONO))
        assertEquals(XrRenderedType.SBS_HALF, rendered(StereoPacking.SBS_HALF, DetectedLayout.SBS_HALF))
        assertEquals(XrRenderedType.SBS_FULL, rendered(StereoPacking.SBS_FULL, DetectedLayout.SBS_FULL))
        assertEquals(XrRenderedType.TB_HALF, rendered(StereoPacking.TB_HALF, DetectedLayout.TB_HALF))
        assertEquals(XrRenderedType.TB_FULL, rendered(StereoPacking.TB_FULL, DetectedLayout.TB_FULL))
        assertEquals(XrRenderedType.MVC_3D, rendered(StereoPacking.FRAME_SEQUENTIAL, DetectedLayout.MVC))
        assertEquals(XrRenderedType.MV_HEVC_3D, rendered(StereoPacking.FRAME_SEQUENTIAL, DetectedLayout.MV_HEVC))
        // A mono file with a "3D" name at twice the film rate.
        assertEquals(XrRenderedType.FRAME_SEQUENTIAL_3D, rendered(StereoPacking.FRAME_SEQUENTIAL, DetectedLayout.MONO))
        assertEquals(XrRenderedType.MVC_BASE_VIEW, rendered(StereoPacking.MONO, DetectedLayout.MVC))
        assertEquals(XrRenderedType.MV_HEVC_BASE_VIEW, rendered(StereoPacking.MONO, DetectedLayout.MV_HEVC))
    }

    @Test
    fun theRenderedModeWinsOverDetection() {
        val on = XrViewSettings.DEFAULT.copy(depth3d = true)
        assertEquals(XrRenderedType.DEPTH_3D, rendered(StereoPacking.MONO, DetectedLayout.MONO, on))
        assertEquals(XrRenderedType.DEPTH_3D, rendered(StereoPacking.MONO, DetectedLayout.MVC, on))
        assertEquals(XrRenderedType.DEPTH_3D,
            rendered(StereoPacking.SBS_HALF, defaults = on, title = XrTitleOverride(stereoMode = XrStereoMode.MONO)))
        assertEquals(XrRenderedType.SBS_HALF, rendered(StereoPacking.SBS_HALF, defaults = on), "real 3D wins")
        assertEquals(XrRenderedType.TB_FULL,
            rendered(StereoPacking.MONO, title = XrTitleOverride(stereoMode = XrStereoMode.TB_FULL)))
        assertEquals(XrRenderedType.MONO, rendered(StereoPacking.FRAME_SEQUENTIAL, DetectedLayout.MVC,
            title = XrTitleOverride(stereoMode = XrStereoMode.MONO)), "forced 2D")
        assertEquals(XrRenderedType.SBS_FULL,
            rendered(StereoPacking.MONO, debug = StereoLayout(StereoPacking.SBS_FULL)), "debug override")
    }

    // --- surroundings ---

    private fun surrounded(mode: XrEnvironmentMode, settings: XrViewSettings = XrViewSettings(distanceM = 2f, subtitleDepthM = 0.2f),
                           failed: Map<XrEnvironmentMode, EnvironmentProblem> = emptyMap(), vr: VrProjection? = null): TheaterViewSettings.State {
        val d = settings.copy(environment = mode)
        return TheaterViewSettings.State(defaults = d, environments = XrEnvironmentMode.entries, failedEnvironments = failed,
            effective = XrViewResolver.resolve(d, detectedProjection = vr, unavailable = failed.keys))
    }

    @Test
    fun aSceneSetsTheScreenAndKeepsTheUsersValues() {
        val s = surrounded(XrEnvironmentMode.HOME_THEATER)
        val scene = s.effective.scene!!
        assertEquals(scene.rig(0f), s.effective.rig)
        for (c in XrViewControl.entries) {
            val fixed = c != XrViewControl.SUBTITLE_DEPTH
            assertEquals(fixed, XrViewMenuModel.setByScene(c, s), "$c")
            if (fixed) assertFalse(XrViewMenuModel.canStep(c, s, up = true) || XrViewMenuModel.canStep(c, s, up = false), "$c")
        }
        // 20 cm at 2 m are 36 cm at 3.6 m, and the row shows and steps that.
        assertEquals(0.36f, s.effective.subtitleDepthM, 1e-4f)
        assertEquals(36f, XrViewMenuModel.value(XrViewControl.SUBTITLE_DEPTH, s), 1e-2f)
        assertTrue(XrViewMenuModel.canStep(XrViewControl.SUBTITLE_DEPTH, s, up = true))
        // Back in the black void everything is as it was.
        val black = surrounded(XrEnvironmentMode.BLACK, s.defaults)
        assertNull(black.effective.scene)
        assertEquals(2f, black.effective.rig.distanceM)
        assertEquals(0.2f, black.effective.subtitleDepthM)
        assertTrue(XrViewControl.entries.none { XrViewMenuModel.setByScene(it, black) })
        assertNull(surrounded(XrEnvironmentMode.PASSTHROUGH).effective.scene, "the user's own screen in passthrough")
    }

    @Test
    fun theEnvironmentRowGoesRoundWhatIsOffered() {
        val offered = EnvironmentCatalog.offered { true }  // a debug build: with the test room
        val menu = offered - XrEnvironmentMode.TEST_ROOM
        fun at(mode: XrEnvironmentMode, list: List<XrEnvironmentMode> = offered) = surrounded(mode).copy(environments = list)
        fun round(up: Boolean) = generateSequence(XrEnvironmentMode.BLACK) { XrViewMenuModel.nextEnvironment(at(it), up) }
            .take(menu.size + 1).toList()
        assertEquals(menu + XrEnvironmentMode.BLACK, round(up = true))
        assertEquals(listOf(XrEnvironmentMode.BLACK) + menu.reversed(), round(up = false))
        // Both ends, by name: on from passthrough is black, back from black is passthrough.
        assertEquals(XrEnvironmentMode.BLACK, XrViewMenuModel.nextEnvironment(at(XrEnvironmentMode.PASSTHROUGH), up = true))
        assertEquals(XrEnvironmentMode.PASSTHROUGH, XrViewMenuModel.nextEnvironment(at(XrEnvironmentMode.BLACK), up = false))
        for (mode in menu) {
            assertEquals(XrViewMenuModel.EnvironmentRow(mode, null, canDec = true, canInc = true), XrViewMenuModel.environmentRow(at(mode)))
        }
    }

    @Test
    fun theEnvironmentRowSkipsWhatItDoesNotOffer() {
        fun at(mode: XrEnvironmentMode, list: List<XrEnvironmentMode>) = surrounded(mode).copy(environments = list)
        // A scene whose files are missing.
        val campOnly = EnvironmentCatalog.offered { it == "camp" }
        assertEquals(XrEnvironmentMode.CAMP, XrViewMenuModel.nextEnvironment(at(XrEnvironmentMode.BLACK, campOnly), up = true))
        assertEquals(XrEnvironmentMode.CAMP, XrViewMenuModel.nextEnvironment(at(XrEnvironmentMode.PASSTHROUGH, campOnly), up = false))
        // The test room, chosen by the debug command: shown as chosen, the next step goes to a normal one.
        val all = EnvironmentCatalog.offered { true }
        val test = at(XrEnvironmentMode.TEST_ROOM, all)
        assertEquals(XrEnvironmentMode.TEST_ROOM, XrViewMenuModel.environmentRow(test).chosen)
        assertEquals(XrEnvironmentMode.PASSTHROUGH, XrViewMenuModel.nextEnvironment(test, up = true))
        assertEquals(XrEnvironmentMode.CAMP, XrViewMenuModel.nextEnvironment(test, up = false))
        // Stored by a build that had the scene: shown and stepped as black.
        val gone = at(XrEnvironmentMode.TEST_ROOM, all - XrEnvironmentMode.TEST_ROOM)
        assertEquals(XrEnvironmentMode.BLACK, XrViewMenuModel.environmentRow(gone).chosen)
        assertEquals(all[1], XrViewMenuModel.nextEnvironment(gone, up = true))
        // Only one to be had: nothing happens.
        val one = at(XrEnvironmentMode.BLACK, listOf(XrEnvironmentMode.BLACK))
        assertEquals(XrViewMenuModel.EnvironmentRow(XrEnvironmentMode.BLACK, null, canDec = false, canInc = false),
            XrViewMenuModel.environmentRow(one))
        assertEquals(XrEnvironmentMode.BLACK, XrViewMenuModel.nextEnvironment(one, up = true))
        assertEquals(XrEnvironmentMode.BLACK, XrViewMenuModel.nextEnvironment(one, up = false))
    }

    @Test
    fun whatCannotBeShownIsBlackAndSaysWhy() {
        val failed = surrounded(XrEnvironmentMode.CAMP, failed = mapOf(XrEnvironmentMode.CAMP to EnvironmentProblem.TOO_SLOW))
        assertEquals(XrEnvironmentMode.BLACK, failed.effective.environment)
        assertEquals(2f, failed.effective.rig.distanceM, "the user's own screen")
        assertEquals(EnvironmentProblem.TOO_SLOW, XrViewMenuModel.environmentRow(failed).problem)
        assertTrue(XrViewMenuModel.environmentRow(failed).canDec)
        val vr = surrounded(XrEnvironmentMode.CAMP, vr = VrProjection.ERP_360)
        assertEquals(XrEnvironmentMode.BLACK, vr.effective.environment, "VR video replaces the surroundings")
        assertNull(vr.effective.scene)
        assertEquals(XrViewMenuModel.EnvironmentRow(XrEnvironmentMode.CAMP, EnvironmentProblem.VR_VIDEO, canDec = false, canInc = false),
            XrViewMenuModel.environmentRow(vr))
    }

    /** One row for off and the models. */
    @Test
    fun theDepthRowStepsThroughOffAndEveryModel() {
        fun around(up: Boolean) = generateSequence(XrViewSettings()) { XrViewMenuModel.nextDepth3d(it, up) }.drop(1)
            .take(XrDepthModel.entries.size + 1).map { if (it.depth3d) it.depth3dModel else null }.toList()
        assertEquals(XrDepthModel.entries + null, around(up = true))
        assertEquals(XrDepthModel.entries.reversed() + null, around(up = false))
        // Off keeps the model, for the debug hook's depth3d=on.
        val off = XrViewMenuModel.nextDepth3d(XrViewSettings(depth3d = true, depth3dModel = XrDepthModel.INT8), up = true)
        assertEquals(XrViewSettings(depth3d = false, depth3dModel = XrDepthModel.INT8), off)
    }

    /** The graphics chip has one model: off or on, and the processor's model stays for later. */
    @Test
    fun onTheGraphicsChipTheDepthRowIsOffOrOn() {
        val gpu = XrViewSettings(depth3dModel = XrDepthModel.INT8, depth3dRuntime = DepthRuntime.GPU)
        for (up in listOf(true, false)) {
            assertEquals(gpu.copy(depth3d = true), XrViewMenuModel.nextDepth3d(gpu, up))
            assertEquals(gpu, XrViewMenuModel.nextDepth3d(gpu.copy(depth3d = true), up))
        }
        // It failed, so the processor runs: its models can be chosen again.
        assertFalse(XrViewMenuModel.depthOnGpu(gpu, gpuFailed = true))
        assertEquals(gpu.copy(depth3d = true, depth3dModel = XrDepthModel.EDGEPAD), XrViewMenuModel.nextDepth3d(gpu, up = true, gpuFailed = true))
    }
}

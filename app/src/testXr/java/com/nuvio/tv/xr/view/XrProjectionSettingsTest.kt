package com.nuvio.tv.xr.view

import androidx.datastore.preferences.core.mutablePreferencesOf
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.VrProjection
import com.nuvio.xr.runtime.panel.PanelLayout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** P5.1: the projection choice: resolution with detection and stereo, storage, menu. */
class XrProjectionSettingsTest {
    private val d = XrViewSettings(screenWidthM = 6.42f, distanceM = 5f, curvature = 0.3f, tiltDeg = -5f, heightM = 0.3f, depth3d = true)
    private val sbs = StereoLayout(StereoPacking.SBS_FULL)

    private fun title(p: XrProjectionMode?, s: XrStereoMode? = null) = XrTitleOverride(stereoMode = s, projection = p)

    @Test
    fun flatTitlesKeepTheProfileScreen() {
        for (o in listOf(XrTitleOverride.NONE, title(XrProjectionMode.AUTO), title(XrProjectionMode.FLAT))) {
            val e = XrViewResolver.resolve(d, o, detected = StereoLayout.MONO, yawDeg = 20f, frameAspect = 2f)
            assertNull(e.projection)
            assertEquals(d.toRig(20f), e.rig)
            assertEquals(StereoLayout.MONO, e.stereo, "a flat 2:1 film is not split")
            assertTrue(e.depth3d)
        }
    }

    @Test
    fun autoFollowsTheDetectedProjection() {
        val e = XrViewResolver.resolve(d, detected = sbs, yawDeg = 20f, detectedProjection = VrProjection.ERP_180, frameAspect = 2f)
        assertEquals(VrProjection.ERP_180, e.projection)
        assertEquals(sbs, e.stereo)
        assertEquals(XrVrPanel.rig(20f), e.rig, "controls near the viewer, turned by recenter")
        assertEquals(20f, e.rig.yawDeg)
        assertFalse(e.depth3d, "no 2D to 3D on VR video")
        // Detected mono stays mono even if the frame's shape would also fit side by side.
        assertEquals(StereoLayout.MONO, XrViewResolver.resolve(d, detected = StereoLayout.MONO, detectedProjection = VrProjection.ERP_180,
            frameAspect = 2f).stereo)
    }

    @Test
    fun theTitleChoiceBeatsDetection() {
        assertNull(XrViewResolver.resolve(d, title(XrProjectionMode.FLAT), sbs, detectedProjection = VrProjection.ERP_180).projection)
        assertEquals(VrProjection.FISHEYE_200,
            XrViewResolver.resolve(d, title(XrProjectionMode.FISHEYE_200), sbs, detectedProjection = VrProjection.ERP_180).projection)
    }

    @Test
    fun aChosenProjectionPicksTheEyesFromTheFrameShapeUnlessChosen() {
        fun stereo(p: XrProjectionMode, aspect: Float, s: XrStereoMode? = null) =
            XrViewResolver.resolve(d, title(p, s), StereoLayout.MONO, frameAspect = aspect).stereo.packing
        assertEquals(StereoPacking.SBS_FULL, stereo(XrProjectionMode.VR_180, 2f))
        assertEquals(StereoPacking.TB_FULL, stereo(XrProjectionMode.VR_360, 1f))
        assertEquals(StereoPacking.MONO, stereo(XrProjectionMode.VR_360, 2f))
        assertEquals(StereoPacking.TB_HALF, stereo(XrProjectionMode.VR_360, 2f, XrStereoMode.TB_HALF))
        assertEquals(StereoPacking.MONO, stereo(XrProjectionMode.VR_180, 2f, XrStereoMode.MONO))
        val fs = StereoLayout(StereoPacking.FRAME_SEQUENTIAL)  // MV-HEVC 180
        assertEquals(fs, XrViewResolver.resolve(d, title(XrProjectionMode.VR_180), fs, frameAspect = 1f).stereo)
    }

    @Test
    fun withoutALayerAroundTheViewerVrVideoIsAFilmOnTheUsersScreen() {
        fun flat(o: XrTitleOverride, detected: StereoLayout?, vr: VrProjection?, aspect: Float) =
            XrViewResolver.resolve(d, o, detected, yawDeg = 20f, detectedProjection = vr, frameAspect = aspect, vrAround = false)
        val auto = flat(XrTitleOverride.NONE, sbs, VrProjection.ERP_180, 2f)
        val chosen = flat(title(XrProjectionMode.VR_180), StereoLayout.MONO, null, 2f)
        for (e in listOf(auto, chosen)) {
            assertNull(e.projection)
            assertEquals(VrProjection.ERP_180, e.flatVr, "for the picture's shape")
            assertEquals(1f, e.flatVr?.eyeAspect)
            assertEquals(d.toRig(20f), e.rig, "size, distance, tilt and curve of the user's screen")
            assertEquals(StereoPacking.SBS_FULL, e.stereo.packing, "one eye's picture for each eye")
        }
        assertNull(flat(title(XrProjectionMode.FLAT), sbs, VrProjection.ERP_180, 2f).flatVr)
        assertNull(XrViewResolver.resolve(d, detected = sbs, detectedProjection = VrProjection.ERP_180).flatVr)
    }

    @Test
    fun projectionIsStoredPerTitleAndOldStoresStillLoad() {
        val prefs = mutablePreferencesOf()
        for (mode in XrProjectionMode.entries) {
            XrViewSettingsCodec.writeTitleOverride(prefs, "k", title(mode, XrStereoMode.TB_FULL), 1)
            assertEquals(title(mode, XrStereoMode.TB_FULL), XrViewSettingsCodec.readTitleOverride(prefs, "k"))
        }
        prefs[XrViewSettingsCodec.KEY_TITLE_OVERRIDES] =
            """{"old":{"s":"SBS_HALF","w":true,"t":5},"new":{"p":"VR_360","t":6},"later":{"p":"SOMETHING","s":"MONO","t":7},"bad":{"p":3,"t":8}}"""
        assertEquals(XrTitleOverride(XrStereoMode.SBS_HALF, true), XrViewSettingsCodec.readTitleOverride(prefs, "old"))
        assertEquals(title(XrProjectionMode.VR_360), XrViewSettingsCodec.readTitleOverride(prefs, "new"))
        assertEquals(title(null, XrStereoMode.MONO), XrViewSettingsCodec.readTitleOverride(prefs, "later"))
        assertTrue(XrViewSettingsCodec.readTitleOverride(prefs, "bad").isEmpty)
    }

    @Test
    fun theMenuReachesEveryProjectionAndNamesParse() {
        var mode = XrProjectionMode.AUTO
        val seen = LinkedHashSet<XrProjectionMode>()
        repeat(XrProjectionMode.entries.size) { mode = XrViewMenuModel.nextProjection(mode, up = true); seen += mode }
        assertEquals(XrProjectionMode.entries.toSet(), seen)
        assertEquals(XrProjectionMode.CUBEMAP_6X1, XrViewMenuModel.nextProjection(XrProjectionMode.AUTO, up = false))
        assertEquals(VrProjection.entries.toSet(), XrProjectionMode.entries.mapNotNull { it.vr }.toSet())
        assertEquals(XrProjectionMode.VR_180, XrViewMenuActions.parseProjection("180"))
        assertEquals(XrProjectionMode.FLAT, XrViewMenuActions.parseProjection("Flat"))
        assertNull(XrViewMenuActions.parseProjection("round"))
    }

    private class Repo : XrViewSettingsRepository {
        val stored = MutableStateFlow(XrViewSettings.DEFAULT)
        val titles = MutableStateFlow<Map<String, XrTitleOverride>>(emptyMap())
        override val defaults: Flow<XrViewSettings> = stored
        override fun titleOverride(key: String): Flow<XrTitleOverride> = titles.map { it[key] ?: XrTitleOverride.NONE }
        override suspend fun setDefaults(settings: XrViewSettings) { stored.value = settings }
        override suspend fun setTitleOverride(key: String, override: XrTitleOverride) {
            titles.value = if (override.isEmpty) titles.value - key else titles.value + (key to override)
        }
    }

    @Test
    fun menuActionsApplyLiveAndUseForAllLeavesTheProjectionWithTheTitle() = runTest {
        val repo = Repo()
        val applied = ArrayList<XrEffectiveView>()
        val c = TheaterViewSettings(repo, TestScope(testScheduler)) { applied += it }
        c.start()
        c.onDetected(StereoLayout.MONO, frameAspect = 2f)
        c.onTitle("t")
        XrViewMenuActions.stepProjection(c, up = true)  // Auto -> flat
        XrViewMenuActions.stepProjection(c, up = true)  // -> 180
        advanceUntilIdle()
        assertEquals(VrProjection.ERP_180, applied.last().projection)
        assertEquals(StereoPacking.SBS_FULL, applied.last().stereo.packing)
        assertEquals(title(XrProjectionMode.VR_180), repo.titles.value["t"])
        assertFalse(XrViewMenuModel.titleRows(c.state.value).canUseForAll)
        XrViewMenuActions.toggleSwap(c)
        assertTrue(XrViewMenuModel.titleRows(c.state.value).canUseForAll)
        c.saveTitleAsDefaults()
        advanceUntilIdle()
        assertTrue(repo.stored.value.swapEyes)
        assertEquals(title(XrProjectionMode.VR_180), repo.titles.value["t"])
        c.onTitle("another")
        advanceUntilIdle()
        assertNull(applied.last().projection, "the next title is flat again")
        c.close()
    }

    @Test
    fun vrVideoLeavesOutTheFlatScreenRows() {
        val flat = TheaterViewSettings.State()
        assertTrue(XrViewMenuModel.flatScreen(flat))
        assertEquals(XrViewMenuModel.MENU_CONTROLS, XrViewMenuModel.controls(flat))
        for (p in VrProjection.entries) {
            val vr = flat.copy(effective = flat.effective.copy(projection = p))
            assertFalse(XrViewMenuModel.flatScreen(vr))
            assertEquals(listOf(XrViewControl.SUBTITLE_DEPTH), XrViewMenuModel.controls(vr))
            assertEquals(p.fisheyeFovDeg > 0f, XrViewMenuModel.lensRow(vr) != null, "$p: lens row")
        }
        assertNull(XrViewMenuModel.lensRow(flat))
        assertNull(XrViewMenuModel.nextLens(flat, up = true))
    }

    @Test
    fun theLensRowStepsTheFisheyeAnglesAndStopsAtBothEnds() = runTest {
        val repo = Repo()
        val c = TheaterViewSettings(repo, TestScope(testScheduler)) {}
        c.start()
        c.onDetected(sbs, projection = VrProjection.FISHEYE_180, frameAspect = 2f)
        assertEquals(XrViewMenuModel.LensRow(180, canDec = false, canInc = false), XrViewMenuModel.lensRow(c.state.value),
            "no title to store it for yet")
        c.onTitle("t")
        advanceUntilIdle()
        assertEquals(XrViewMenuModel.LensRow(180, canDec = false, canInc = true), XrViewMenuModel.lensRow(c.state.value))
        val seen = (1..4).map { XrViewMenuActions.stepLens(c, up = true); XrViewMenuModel.lensRow(c.state.value)!!.angleDeg }
        assertEquals(listOf(190, 200, 220, 220), seen)
        assertFalse(XrViewMenuModel.lensRow(c.state.value)!!.canInc)
        XrViewMenuActions.stepLens(c, up = false)
        advanceUntilIdle()
        assertEquals(title(XrProjectionMode.FISHEYE_200), repo.titles.value["t"], "stored as the title's projection")
        c.close()
    }

    @Test
    fun theVrPanelHasTheScreensShape() {
        // The panel's pixel layout is made once for the screen's aspect, whichever rig is up when the theater starts.
        assertEquals(d.toRig().aspect, XrVrPanel.rig(0f).aspect)
        assertNotNull(PanelLayout.forScreen(XrVrPanel.rig(0f).aspect, 720))
    }
}

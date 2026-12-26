package com.nuvio.tv.xr.view

import com.nuvio.tv.xr.env.EnvironmentProblem
import com.nuvio.tv.xr.theater.XrGlowMode
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.Vec3
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.IOException
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TheaterViewSettingsTest {

    private class FakeRepo(initial: XrViewSettings = XrViewSettings.DEFAULT) : XrViewSettingsRepository {
        val stored = MutableStateFlow(initial)
        val titles = MutableStateFlow<Map<String, XrTitleOverride>>(emptyMap())
        var writes = 0
        override val defaults: Flow<XrViewSettings> = stored
        override fun titleOverride(key: String): Flow<XrTitleOverride> =
            titles.map { it[key] ?: XrTitleOverride.NONE }.distinctUntilChanged()
        override suspend fun setDefaults(settings: XrViewSettings) { writes++; stored.value = settings }
        override suspend fun setTitleOverride(key: String, override: XrTitleOverride) {
            writes++
            titles.value = if (override.isEmpty) titles.value - key else titles.value + (key to override)
        }
    }

    private val sbs = StereoLayout(StereoPacking.SBS_HALF)

    private fun TestScope.controller(
        repo: XrViewSettingsRepository,
        applied: MutableList<XrEffectiveView>,
        head: Pose? = null,
        debug: () -> StereoLayout? = { null },
    ) = TheaterViewSettings(repo, TestScope(UnconfinedTestDispatcher(testScheduler)), { head }, debug) { applied += it }

    @Test
    fun startAppliesTheStoredDefaults() = runTest {
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(FakeRepo(XrViewSettings(distanceM = 4f)), applied)
        c.start()
        assertEquals(4f, applied.last().rig.distanceM)
        assertEquals(StereoLayout.MONO, applied.last().stereo)
        c.onDetected(sbs)
        assertEquals(sbs, applied.last().stereo)
        assertEquals(XrStereoSource.DETECTION, c.state.value.effective.stereoSource)
        c.close()
    }

    @Test
    fun titleOverrideLoadsAppliesAndPersists() = runTest {
        val repo = FakeRepo()
        repo.titles.value = mapOf("t1" to XrTitleOverride(XrStereoMode.TB_HALF))
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(repo, applied)
        c.start()
        c.onDetected(sbs)
        c.onTitle("t1")
        assertEquals(StereoLayout(StereoPacking.TB_HALF), applied.last().stereo)
        c.setTitleSwapEyes(true)
        assertEquals(StereoLayout(StereoPacking.TB_HALF, swapEyes = true), applied.last().stereo, "applied at once")
        advanceUntilIdle()
        assertEquals(XrTitleOverride(XrStereoMode.TB_HALF, true), repo.titles.value["t1"])
        c.resetTitleOverride()
        advanceUntilIdle()
        assertEquals(sbs, applied.last().stereo, "back to detection")
        assertFalse("t1" in repo.titles.value)
        c.onTitle("t2")
        c.setTitleStereoMode(XrStereoMode.MONO)
        assertEquals(StereoLayout.MONO, applied.last().stereo)
        c.onTitle(null)
        c.setTitleStereoMode(XrStereoMode.SBS_FULL)
        advanceUntilIdle()
        assertEquals(setOf("t2"), repo.titles.value.keys, "no title: title actions do nothing")
        c.close()
    }

    @Test
    fun defaultsUpdateLiveClampedAndStored() = runTest {
        val repo = FakeRepo()
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(repo, applied)
        c.start()
        c.updateDefaults { it.copy(curvature = 5f, tiltDeg = 10f) }
        assertEquals(1f, applied.last().rig.curvature)
        assertEquals(10f, applied.last().rig.tiltDeg)
        advanceUntilIdle()
        assertEquals(XrViewSettings(curvature = 1f, tiltDeg = 10f), repo.stored.value)
        val writes = repo.writes
        c.updateDefaults { it }
        assertEquals(writes, repo.writes, "no change, no write")
        c.close()
    }

    @Test
    fun debugOverrideWinsAndRecenterSetsYaw() = runTest {
        var debug: StereoLayout? = null
        val head = Pose(orientation = Quat.fromAxisAngle(Vec3(0f, 1f, 0f), Math.toRadians(45.0).toFloat()))
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(FakeRepo(XrViewSettings(stereoMode = XrStereoMode.MONO)), applied, head) { debug }
        c.start()
        debug = StereoLayout(StereoPacking.TB_FULL)
        c.refresh()
        assertEquals(debug, applied.last().stereo)
        assertEquals(XrStereoSource.DEBUG, applied.last().stereoSource)
        assertTrue(c.recenter())
        assertEquals(45f, applied.last().rig.yawDeg, 1e-3f)
        val n = applied.size
        c.close()
        c.onDetected(sbs)
        assertEquals(n, applied.size, "nothing applies after close")
        assertFalse(controller(FakeRepo(), applied).recenter(), "no head pose")
    }

    // --- P3.3b ---

    @Test
    fun rapidStepsAreCoalescedIntoOneWrite() = runTest {
        val repo = FakeRepo()
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(repo, applied)
        c.start()
        repeat(5) { XrViewMenuActions.step(c, XrViewControl.DISTANCE, up = true) }
        assertEquals(3.75f, applied.last().rig.distanceM, "every step applies at once")
        assertEquals(0, repo.writes, "nothing written inside the window")
        advanceTimeBy(TheaterViewSettings.WRITE_DELAY_MS + 1)
        assertEquals(1, repo.writes, "one write for the burst")
        assertEquals(3.75f, repo.stored.value.distanceM)
        c.close()
    }

    @Test
    fun pendingWritesSurviveClose() = runTest {
        val repo = FakeRepo()
        val theaterScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val writeScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val c = TheaterViewSettings(repo, theaterScope, writeScope = writeScope) {}
        c.start()
        c.onTitle("t1")
        c.updateDefaults { it.copy(tiltDeg = 10f) }
        c.setTitleStereoMode(XrStereoMode.SBS_HALF)
        c.close()
        advanceUntilIdle()
        assertEquals(10f, repo.stored.value.tiltDeg, "flushed on close, written after the theater scope ended")
        assertEquals(XrTitleOverride(XrStereoMode.SBS_HALF), repo.titles.value["t1"])
        writeScope.cancel()
    }

    @Test
    fun titleChangeFlushesThePendingTitleWrite() = runTest {
        val repo = FakeRepo()
        val c = controller(repo, mutableListOf())
        c.start()
        c.onTitle("a")
        c.setTitleStereoMode(XrStereoMode.TB_HALF)
        c.onTitle("b")
        assertEquals(XrTitleOverride(XrStereoMode.TB_HALF), repo.titles.value["a"], "written for the old title at once")
        assertEquals(XrTitleOverride.NONE, c.state.value.titleOverride)
        c.close()
    }

    @Test
    fun storeReadErrorsAreLoggedNotThrown() = runTest {
        val broken = object : XrViewSettingsRepository {
            override val defaults: Flow<XrViewSettings> = flow { throw IOException("disk") }
            override fun titleOverride(key: String): Flow<XrTitleOverride> = flow { throw IOException("disk") }
            override suspend fun setDefaults(settings: XrViewSettings) = Unit
            override suspend fun setTitleOverride(key: String, override: XrTitleOverride) = Unit
        }
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(broken, applied)
        c.start()
        c.onTitle("t")
        advanceUntilIdle()
        assertEquals(XrViewSettings.DEFAULT.distanceM, applied.last().rig.distanceM, "defaults kept")
        c.setTitleStereoMode(XrStereoMode.MONO)
        assertEquals(StereoLayout.MONO, applied.last().stereo, "menu keeps working")
        c.close()
    }

    @Test
    fun menuActionsWriteTitleVsDefaultsPerD75() = runTest {
        val repo = FakeRepo()
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(repo, applied)
        c.start()
        c.onDetected(sbs)
        c.onTitle("t")
        // Stereo / swap = this title only.
        XrViewMenuActions.stepStereo(c, up = true)  // AUTO -> MONO
        XrViewMenuActions.toggleSwap(c)
        advanceUntilIdle()
        assertEquals(XrTitleOverride(XrStereoMode.MONO, swapEyes = true), repo.titles.value["t"])
        assertEquals(XrViewSettings.DEFAULT, repo.stored.value, "profile defaults untouched")
        assertEquals(StereoLayout.MONO, applied.last().stereo)
        // Rig rows = profile defaults.
        XrViewMenuActions.step(c, XrViewControl.CURVE, up = true)
        advanceUntilIdle()
        assertEquals(0.1f, repo.stored.value.curvature, 1e-5f)
        // "Use for all titles": the title's choice becomes the default, the override goes.
        c.saveTitleAsDefaults()
        advanceUntilIdle()
        assertEquals(XrStereoMode.MONO, repo.stored.value.stereoMode)
        assertTrue(repo.stored.value.swapEyes)
        assertFalse("t" in repo.titles.value)
        assertEquals(StereoLayout.MONO, applied.last().stereo, "this title looks the same")
        // "Reset this title" after a new choice: back to the (new) default.
        c.setTitleStereoMode(XrStereoMode.SBS_HALF)
        c.resetTitleOverride()
        advanceUntilIdle()
        assertEquals(StereoLayout.MONO, applied.last().stereo)
        assertFalse("t" in repo.titles.value)
        c.close()
    }

    @Test
    fun debugCommandsUseTheMenuPaths() = runTest {
        val repo = FakeRepo()
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(repo, applied)
        c.start()
        c.onDetected(sbs)
        c.onTitle("t")
        val out = XrViewMenuActions.runCommands(c, "stereo=mono; distance=+ ;tilt=-10;swap=on;bogus=1;size=x")
        assertEquals(6, out.size)
        assertTrue(out[4].endsWith("unknown key") && out[5].endsWith("bad value"), out.toString())
        assertEquals(StereoLayout.MONO, applied.last().stereo)
        assertEquals(2.75f, applied.last().rig.distanceM)
        assertEquals(-10f, applied.last().rig.tiltDeg)
        XrViewMenuActions.runCommands(c, "stereo=hsbs")
        assertEquals(StereoLayout(StereoPacking.SBS_HALF, swapEyes = true), applied.last().stereo)
        XrViewMenuActions.runCommands(c, "stats=on")
        assertTrue(applied.last().deviceStats)
        advanceUntilIdle()
        assertEquals(XrTitleOverride(XrStereoMode.SBS_HALF, swapEyes = true), repo.titles.value["t"])
        assertTrue(repo.stored.value.deviceStats, "for every title, not only this one")
        c.close()
    }

    /** P7.1 */
    @Test
    fun surroundingsSwitchLiveAreStoredAndFallBackToBlack() = runTest {
        val repo = FakeRepo(XrViewSettings(distanceM = 4f, environment = XrEnvironmentMode.TEST_ROOM))
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(repo, applied)
        c.onEnvironments(listOf(XrEnvironmentMode.BLACK, XrEnvironmentMode.PASSTHROUGH, XrEnvironmentMode.CAMP))
        c.start()
        assertEquals(XrEnvironmentMode.BLACK, applied.last().environment, "stored, but not in this APK")
        c.setEnvironment(XrEnvironmentMode.CAMP)
        advanceUntilIdle()
        assertEquals(XrEnvironmentMode.CAMP, applied.last().environment)
        assertEquals(applied.last().scene!!.distanceM, applied.last().rig.distanceM)
        assertEquals(XrEnvironmentMode.CAMP, repo.stored.value.environment)
        assertEquals(4f, repo.stored.value.distanceM, "the user's own screen stays stored")
        c.onEnvironmentFailed(XrEnvironmentMode.CAMP)
        assertEquals(XrEnvironmentMode.BLACK, applied.last().environment)
        assertEquals(4f, applied.last().rig.distanceM)
        assertEquals(XrEnvironmentMode.CAMP, repo.stored.value.environment, "a failure does not change the choice")
        c.setEnvironment(XrEnvironmentMode.PASSTHROUGH)
        c.setEnvironment(XrEnvironmentMode.CAMP)
        assertEquals(XrEnvironmentMode.CAMP, applied.last().environment, "chosen again: tried again")
        c.close()
    }

    /** Review M2: giving something up changes what is shown, never what is stored. */
    @Test
    fun tooSlowSwitchesOffButKeepsTheChoice() = runTest {
        val wanted = XrViewSettings(environment = XrEnvironmentMode.HOME_THEATER, glow = XrGlowMode.NEUTRAL)
        val repo = FakeRepo(wanted)
        val applied = mutableListOf<XrEffectiveView>()
        val c = controller(repo, applied)
        c.onEnvironments(XrEnvironmentMode.entries)
        c.start()
        assertTrue(applied.last().glow != null)
        c.onGlowTooSlow()
        assertEquals(null, applied.last().glow)
        assertEquals(XrEnvironmentMode.HOME_THEATER, applied.last().environment, "one step at a time")
        c.updateDefaults { it.copy(glowBrightnessPct = 40) }
        assertEquals(null, applied.last().glow)
        c.onEnvironmentFailed(XrEnvironmentMode.HOME_THEATER, EnvironmentProblem.TOO_SLOW)
        assertEquals(XrEnvironmentMode.BLACK, applied.last().environment)
        assertEquals(null, applied.last().glow, "not back by itself")
        advanceUntilIdle()
        assertEquals(wanted.copy(glowBrightnessPct = 40), repo.stored.value)
        c.updateDefaults { it.copy(glow = XrGlowMode.PICTURE) }
        assertTrue(applied.last().glow != null, "chosen again")
        c.close()
    }

    /** PQ3: one value for all titles, at work on every flat screen; VR video is left alone. */
    @Test
    fun sharpnessIsForAllTitlesButNotForVrVideo() = runTest {
        val repo = FakeRepo()
        val c = controller(repo, mutableListOf())
        c.start()
        c.onTitle("t")
        repeat(7) { XrViewMenuActions.stepSharpness(c, up = true) }
        assertEquals(5, c.state.value.effective.sharpness)
        XrViewMenuActions.runCommands(c, "sharpness=2,sharpness=-")
        assertEquals(1, c.state.value.effective.sharpness)
        c.setTitleProjection(XrProjectionMode.VR_180)
        assertEquals(0, c.state.value.effective.sharpness)
        assertEquals(1, c.state.value.defaults.sharpness)
        advanceUntilIdle()
        assertEquals(1, repo.stored.value.sharpness)
        c.close()
    }

    /** P3.6: two values, each for all titles; the menu's row changes the one for the 3D on the screen. */
    @Test
    fun depthStrengthOfTheFilmAndOf2dTo3dAreTwoValues() = runTest {
        val repo = FakeRepo()
        val c = controller(repo, mutableListOf())
        c.start()
        c.onTitle("t")
        c.onDetected(sbs)
        XrViewMenuActions.stepDepthStrength(c, up = true)
        XrViewMenuActions.stepDepthStrength(c, up = true)
        assertEquals("+2", XrViewMenuModel.depthStrengthRow(c.state.value).value)
        c.onDetected(StereoLayout.MONO)
        assertEquals(null, XrViewMenuModel.depthStrengthRow(c.state.value).value, "no 3D, nothing to change")
        XrViewMenuActions.stepDepthStrength(c, up = true)
        c.updateDefaults { it.copy(depth3d = true) }
        XrViewMenuActions.setDepthStrength(c, -99)
        assertEquals(XrViewMenuModel.DepthStrengthRow("-10", canDec = false, canInc = true), XrViewMenuModel.depthStrengthRow(c.state.value))
        advanceUntilIdle()
        assertEquals(2, repo.stored.value.filmDepthStrength)
        assertEquals(-10, repo.stored.value.depth3dStrength)
        assertEquals(null, repo.titles.value["t"], "not kept with the title")
        c.close()
    }
}

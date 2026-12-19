package com.nuvio.tv.xr.view

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.Vec3
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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
}

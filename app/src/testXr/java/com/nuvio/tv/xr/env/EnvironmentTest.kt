package com.nuvio.tv.xr.env

import com.nuvio.tv.xr.view.XrEnvironmentMode
import com.nuvio.xr.runtime.SceneState
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.ScreenRigSettings
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** P7.1 (D98): scene list, fixed screen, house lights. */
class EnvironmentTest {
    private val scenes = XrEnvironmentMode.entries.mapNotNull { mode -> EnvironmentSpec.of(mode)?.let { mode to it } }

    @Test
    fun onlyScenesWithFilesAreOffered() {
        assertEquals(listOf(XrEnvironmentMode.BLACK, XrEnvironmentMode.PASSTHROUGH), EnvironmentCatalog.offered { false })
        assertEquals(XrEnvironmentMode.entries.toList(), EnvironmentCatalog.offered { true })
        assertEquals(listOf(XrEnvironmentMode.BLACK, XrEnvironmentMode.CAMP, XrEnvironmentMode.PASSTHROUGH), EnvironmentCatalog.offered { it == "camp" })
        assertFalse(File("src/xr/assets/env/testroom").exists(), "the test room is not for release builds")
        assertTrue(File("src/xrDebug/assets/env/testroom/${EnvironmentCatalog.MARKER}").exists())
    }

    @Test
    fun specsAreValid() {
        assertEquals(XrEnvironmentMode.entries - setOf(XrEnvironmentMode.BLACK, XrEnvironmentMode.PASSTHROUGH), scenes.map { it.first })
        assertEquals(scenes.size, scenes.map { it.second.folder }.toSet().size)
        for ((mode, spec) in scenes) {
            val rig = spec.rig(20f)
            assertTrue(spec.folder.matches(Regex("[a-z_]+")), "$mode")
            // Nothing of the scene's numbers may be cut off by the limits of the user's screen.
            assertEquals(spec.distanceM, rig.distanceM, "$mode")
            assertEquals(maxOf(spec.maxWidthM, spec.maxHeightM * 16 / 9), rig.widthM, 1e-3f, "$mode")
            assertEquals(spec.centerYM, rig.heightM, "$mode")
            assertEquals(spec.curvature, rig.curvature, "$mode")
            assertEquals(20f, rig.yawDeg)
            assertEquals(ScreenRigSettings.DEFAULT.tiltDeg, rig.tiltDeg)
            // The whole picture is in view without turning the head much: at most 70 degrees wide, 45 high.
            assertTrue(spec.maxWidthM / spec.distanceM < 1.41f && spec.maxHeightM / spec.distanceM < 0.83f, "$mode")
        }
    }

    @Test
    fun filmIsFittedIntoTheSceneAreaByItsAspect() {
        for ((mode, spec) in scenes) for (aspect in listOf(4f / 3, 16f / 9, 1.85f, 2f, 2.39f, 0.5f)) {
            val film = ScreenRig(spec.rig(0f)).surface(spec.filmRect(aspect))
            assertEquals(aspect, film.width / film.height, aspect * 1e-3f, "$mode $aspect")
            assertTrue(film.width <= spec.maxWidthM * 1.001f && film.height <= spec.maxHeightM * 1.001f, "$mode $aspect")
            assertTrue(abs(film.width - spec.maxWidthM) < 0.01f || abs(film.height - spec.maxHeightM) < 0.01f, "$mode $aspect fills it")
            assertEquals(spec.centerYM, film.pose.position.y, 1e-3f)
        }
        // Constant height in the grand theater: a wide film is wider than a 16:9 one, not lower.
        val grand = EnvironmentSpec.of(XrEnvironmentMode.GRAND_THEATER)!!
        assertEquals(1f, grand.filmRect(16f / 9).height, 0.13f)
        val unknown = grand.filmRect(0f)
        assertTrue(unknown.width in 0.99f..1f && unknown.height in 0.5f..1f, "$unknown")
    }

    @Test
    fun campScreenEqualsTheNativeLayout() {
        val header = File("../xr-runtime/src/main/cpp/env/camp_layout.h").readText()
        fun native(name: String) = assertNotNull(Regex("$name = (-?[0-9.]+)f").find(header), name).groupValues[1].toFloat()
        val camp = EnvironmentSpec.of(XrEnvironmentMode.CAMP)!!
        assertEquals(listOf(-native("kScreenZ"), native("kScreenCenterY"), native("kScreenWidth"), native("kScreenHeight")),
            listOf(camp.distanceM, camp.centerYM, camp.maxWidthM, camp.maxHeightM))
    }

    private val timing = HouseLightsTiming(upDelayS = 0.5f, upS = 1f, downDelayS = 0.2f, downS = 1f)
    private fun HouseLights.run(film: FilmState, seconds: Float): Float {
        repeat((seconds * 100).toInt()) { step(film, 0.01f) }
        return value
    }

    @Test
    fun lightsFollowPauseWithDelayAndWithoutJumps() {
        val lights = HouseLights(timing)
        assertEquals(0f, lights.step(FilmState.PLAYING, 0.01f), "chosen in the middle of a film: dark at once")
        assertEquals(0f, lights.run(FilmState.PAUSED, 0.45f), "waits")
        var last = lights.value
        repeat(120) {
            val v = lights.step(FilmState.PAUSED, 0.01f)
            assertTrue(v >= last && v - last < 0.02f)
            last = v
        }
        assertEquals(1f, lights.value)
        assertEquals(1f, lights.run(FilmState.PLAYING, 0.15f))
        val half = lights.run(FilmState.PLAYING, 0.5f)
        assertTrue(half in 0.3f..0.8f, "$half")
        // Paused again midway: goes on down for the delay, then turns around.
        val turned = lights.run(FilmState.PAUSED, 0.4f)
        assertTrue(turned < half)
        assertEquals(1f, lights.run(FilmState.PAUSED, 1.2f))
    }

    @Test
    fun bufferingAndShortPausesDoNotFlash() {
        val lights = HouseLights(timing)
        lights.step(FilmState.PLAYING, 0.01f)
        assertEquals(0f, lights.run(FilmState.BUSY, 5f))
        repeat(10) {
            assertEquals(0f, lights.run(FilmState.PAUSED, 0.4f))
            assertEquals(0f, lights.run(FilmState.BUSY, 0.4f))
            assertEquals(0f, lights.run(FilmState.PLAYING, 0.1f))
        }
        lights.run(FilmState.PAUSED, 2f)
        assertEquals(1f, lights.run(FilmState.BUSY, 5f), "a seek while paused")
    }

    @Test
    fun lightsDimWhenTheFilmStarts() {
        val lights = HouseLights(timing)
        assertEquals(1f, lights.run(FilmState.BUSY, 2f), "loading: the lights are still on")
        assertEquals(1f, lights.step(FilmState.PLAYING, 0.01f))
        assertEquals(0f, lights.run(FilmState.PLAYING, 1.3f))
        assertEquals(0f, lights.step(FilmState.PLAYING, Float.NaN))
        assertTrue(HouseLights(timing).step(FilmState.PAUSED, -5f) == 1f)
        lights.run(FilmState.PAUSED, 0.55f)
        assertTrue(lights.step(FilmState.PAUSED, 600f) < 0.3f, "a gap without frames does not make them jump")
    }

    @Test
    fun filmState() {
        assertEquals(FilmState.PLAYING, HouseLights.filmState(playWhenReady = true, ready = true, ended = false))
        assertEquals(FilmState.BUSY, HouseLights.filmState(playWhenReady = true, ready = false, ended = false))
        assertEquals(FilmState.PAUSED, HouseLights.filmState(playWhenReady = false, ready = true, ended = false))
        assertEquals(FilmState.PAUSED, HouseLights.filmState(playWhenReady = false, ready = false, ended = false), "seek while paused")
        assertEquals(FilmState.PAUSED, HouseLights.filmState(playWhenReady = true, ready = false, ended = true), "end of the film")
    }

    @Test
    fun sceneStateLayout() {
        val spec = EnvironmentSpec.of(XrEnvironmentMode.GRAND_THEATER)!!
        val film = ScreenRig(spec.rig(0f)).surface(spec.filmRect(2f))
        val v = SceneState(yawDeg = 90f, paused = 0.5f, film = film, filmCovers = true).toFloats()
        assertEquals(SceneState.FLOATS, v.size)
        assertEquals((Math.PI / 2).toFloat(), v[0], 1e-6f)
        assertEquals(listOf(0.5f, 1f, 1f), v.slice(1..3))
        assertEquals(listOf(film.pose.position.x, film.pose.position.y, film.pose.position.z, film.width, film.height, film.radius), v.slice(4..9))
        assertEquals(listOf(0f, 0f), SceneState(filmCovers = true).toFloats().slice(2..3), "no film: nothing is covered")
        assertNull(EnvironmentSpec.of(XrEnvironmentMode.BLACK))
    }
}

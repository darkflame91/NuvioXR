package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.XrLayerStats
import com.nuvio.xr.runtime.input.ControllerFrame
import com.nuvio.xr.runtime.math.Vec3
import com.nuvio.tv.xr.theater.SubtitleLayerCheck.Result
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** HF16: the laser and the subtitles shared quad id 102, so subtitles never showed while a controller was in use. */
class TheaterQuadTest {

    @After
    fun tearDown() {
        TheaterPointerOverride.mode = null
    }

    @Test
    fun `every quad of the theater has its own id and layer order`() {
        val quads = TheaterQuad.entries
        assertEquals(quads.size, quads.map { it.id }.toSet().size, "quad ids must be unique: the native scene is a map by id")
        assertEquals(quads.size, quads.map { it.z }.toSet().size)
        assertEquals(
            listOf(TheaterQuad.SCREEN, TheaterQuad.SUBTITLES, TheaterQuad.CONTROLS, TheaterQuad.LASER, TheaterQuad.CURSOR),
            quads.sortedBy { it.z }.filter { it in BASE },
        )
    }

    @Test
    fun `the layer check tells submitted from missing`() {
        val check = SubtitleLayerCheck(subtitleId = 104, screenId = 100)
        assertEquals(Result.UNKNOWN, check.look(listOf(layer(100, 10), layer(104, 5))))
        assertEquals(Result.SUBMITTED, check.look(listOf(layer(100, 82), layer(104, 77))))
        // The layer is gone from the renderer (what the laser did), then there but never submitted.
        assertEquals(Result.MISSING, check.look(listOf(layer(100, 154))))
        assertEquals(Result.MISSING, check.look(listOf(layer(100, 226), layer(104, 0))))
        assertEquals(2, check.missing)
        // Set again: a new layer counts from zero.
        assertEquals(Result.SUBMITTED, check.look(listOf(layer(100, 298), layer(104, 72))))
    }

    @Test
    fun `no alarm while no frames run or right after the layer was wanted again`() {
        val check = SubtitleLayerCheck(subtitleId = 104, screenId = 100)
        check.look(listOf(layer(100, 100), layer(104, 100)))
        assertEquals(Result.UNKNOWN, check.look(listOf(layer(100, 101), layer(104, 100))))
        assertEquals(Result.UNKNOWN, check.look(emptyList()))
        check.look(listOf(layer(100, 200), layer(104, 100)))
        check.reset()
        assertEquals(Result.UNKNOWN, check.look(listOf(layer(100, 400), layer(104, 100))))
        assertEquals(0, check.missing)
    }

    @Test
    fun `the debug pointer aims at the screen and is off by default`() {
        val frame = ControllerFrame.NONE
        assertFalse(TheaterPointerOverride.apply(frame, SCREEN).right.tracked)
        TheaterPointerOverride.mode = TheaterPointerOverride.Mode.ON_SCREEN
        val hand = TheaterPointerOverride.apply(frame, SCREEN).right
        assertTrue(hand.tracked)
        val ray = hand.ray()!!
        val miss = (SCREEN - ray.origin).cross(ray.direction).length()
        assertTrue(miss < 0.01f, "ray passes $miss m from the screen's centre")
        assertTrue((SCREEN - ray.origin).dot(ray.direction) > 0f)
    }

    private fun layer(id: Int, frames: Long) = XrLayerStats(id, 1952, 1112, 5, 1, 2f, 850f, 5f, 2, true, 16, true, frames)

    private companion object {
        val SCREEN = Vec3(1f, -0.14f, -4.9f)
        val BASE = setOf(TheaterQuad.SCREEN, TheaterQuad.SUBTITLES, TheaterQuad.CONTROLS, TheaterQuad.LASER, TheaterQuad.CURSOR)
    }
}

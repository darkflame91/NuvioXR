package com.nuvio.tv.xr.theater

import androidx.media3.common.C
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class TheaterOutputGuardTest {

    @Test
    fun textureSizeIsNotATakeover() {
        val guard = TheaterOutputGuard()
        assertFalse(guard.onSurfaceSize(C.LENGTH_UNSET, C.LENGTH_UNSET, 0))
        assertEquals(0, guard.reasserts)
    }

    @Test
    fun surfaceViewSizeOrClearedSurfaceReasserts() {
        val guard = TheaterOutputGuard()
        assertTrue(guard.onSurfaceSize(1920, 1080, 0), "PlayerView's SurfaceView with a valid surface")
        assertTrue(guard.onSurfaceSize(0, 0, 10), "SurfaceView without a surface (window stopped) or cleared")
        assertEquals(2, guard.reasserts)
    }

    @Test
    fun firstFrameOffTheTextureReasserts() {
        val guard = TheaterOutputGuard()
        assertFalse(guard.onFirstFrame(onTexture = true, nowMs = 0))
        assertTrue(guard.onFirstFrame(onTexture = false, nowMs = 0))
    }

    @Test
    fun pingPongIsCappedPerWindowAndRecovers() {
        val guard = TheaterOutputGuard(maxPerWindow = 3, windowMs = 1_000)
        repeat(3) { assertTrue(guard.onSurfaceSize(0, 0, it * 10L)) }
        assertFalse(guard.onSurfaceSize(0, 0, 50))
        assertEquals(1, guard.suppressed)
        // The oldest re-assert (t=0) has left the window.
        assertTrue(guard.onSurfaceSize(0, 0, 1_000))
        assertEquals(4, guard.reasserts)
    }

    @Test
    fun resetRestoresTheBudget() {
        val guard = TheaterOutputGuard(maxPerWindow = 1, windowMs = 10_000)
        assertTrue(guard.onSurfaceSize(0, 0, 0))
        assertFalse(guard.onSurfaceSize(0, 0, 1))
        guard.reset()
        assertTrue(guard.onSurfaceSize(0, 0, 2))
    }
}

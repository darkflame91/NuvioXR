package com.nuvio.xr.runtime

import com.nuvio.xr.runtime.XrImmersiveSession.RenderPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrFoveationTest {

    @Test
    fun `levels map to XrFoveationLevelFB values`() {
        assertEquals(listOf(0, 1, 2, 3), FoveationLevel.entries.map { it.nativeValue })
        assertEquals(FoveationLevel.HIGH, FoveationLevel.fromNative(3))
        assertEquals(FoveationLevel.OFF, FoveationLevel.fromNative(42))
        assertEquals(FoveationLevel.MEDIUM, FoveationLevel.parse(" Med "))
        assertEquals(FoveationLevel.OFF, FoveationLevel.parse("none"))
        assertNull(FoveationLevel.parse("ultra"))
        assertNull(FoveationLevel.parse(null))
    }

    @Test
    fun `config parses level and options`() {
        assertEquals(FoveationConfig(FoveationLevel.HIGH), FoveationConfig.parse("high"))
        val c = assertNotNull(FoveationConfig.parse("medium,dynamic+video"))
        assertEquals(FoveationLevel.MEDIUM, c.level)
        assertTrue(c.dynamic)
        assertTrue(c.allowOnEyeBufferVideo)
        assertNull(FoveationConfig.parse("dynamic"))
        assertNull(FoveationConfig.parse(""))
        assertEquals(FoveationLevel.OFF, FoveationConfig.OFF.level)
        assertFalse(FoveationConfig.OFF.dynamic)
    }

    @Test
    fun `foveation is off by default and stays off for video in the eye buffers`() {
        assertEquals(FoveationLevel.OFF, FoveationPolicy.effectiveLevel(FoveationConfig.OFF, RenderPath.COMPOSITOR_LAYERS))
        val high = FoveationConfig(FoveationLevel.HIGH)
        assertEquals(FoveationLevel.HIGH, FoveationPolicy.effectiveLevel(high, RenderPath.COMPOSITOR_LAYERS))
        assertEquals(FoveationLevel.OFF, FoveationPolicy.effectiveLevel(high, RenderPath.PROJECTION))
        assertEquals(
            FoveationLevel.HIGH,
            FoveationPolicy.effectiveLevel(high.copy(allowOnEyeBufferVideo = true), RenderPath.PROJECTION),
        )
    }

    @Test
    fun `environment falls back to black without passthrough`() {
        assertEquals(XrEnvironment.PASSTHROUGH, XrEnvironment.parse("pt"))
        assertEquals(XrEnvironment.BLACK, XrEnvironment.parse("Black"))
        assertNull(XrEnvironment.parse("grey"))
        assertEquals(XrEnvironment.PASSTHROUGH, XrEnvironment.effective(XrEnvironment.PASSTHROUGH, true))
        assertEquals(XrEnvironment.BLACK, XrEnvironment.effective(XrEnvironment.PASSTHROUGH, false))
        assertEquals(XrEnvironment.BLACK, XrEnvironment.effective(XrEnvironment.BLACK, true))
    }

    @Test
    fun `render info decodes the native layout`() {
        val info = assertNotNull(XrImmersiveSession.RenderInfo.fromNative(intArrayOf(1, 1440, 1584, 1, 2, 0, 1)))
        assertTrue(info.multiview)
        assertEquals(1440, info.eyeWidth)
        assertEquals(1584, info.eyeHeight)
        assertEquals(1, info.eyeSwapchains)
        assertEquals(FoveationLevel.MEDIUM, info.foveationLevel)
        assertEquals(1, info.recoveries)
        assertEquals("1440x1584", info.toMap()["eyeBuffer"])
        assertNull(XrImmersiveSession.RenderInfo.fromNative(intArrayOf(1, 2)))
        assertEquals(9, XrImmersiveSession.RESOURCE_NAMES.size)
    }

    @Test
    fun `fresh swapchains get the requested level before their first frame`() {
        val r = FoveationUpdateRule
        assertEquals(FoveationUpdate.APPLY, r.decide(true, true, 3, false, 0, false))
        assertEquals(FoveationUpdate.APPLY, r.decide(true, true, 3, false, 3, false))  // re-applied after recreation
        assertEquals(FoveationUpdate.RECORD_NONE, r.decide(true, true, 0, false, 3, false))
        assertEquals(FoveationUpdate.RECORD_NONE, r.decide(true, false, 0, true, 0, false))
        assertEquals(FoveationUpdate.APPLY, r.decide(true, false, 2, false, 0, false))  // unavailable: logged only
    }

    @Test
    fun `a change on swapchains in use recreates them instead of updating them`() {
        val r = FoveationUpdateRule
        // P2.1a churn: OFF -> HIGH on the in-use multiview swapchain, then back.
        assertEquals(FoveationUpdate.RECREATE, r.decide(false, true, 3, false, 0, false))
        assertEquals(FoveationUpdate.RECREATE, r.decide(false, true, 0, false, 3, false))
        assertEquals(FoveationUpdate.RECREATE, r.decide(false, true, 3, true, 3, false))
        assertEquals(FoveationUpdate.NONE, r.decide(false, true, 3, false, 3, false))
        assertEquals(FoveationUpdate.NONE, r.decide(false, false, 0, false, 0, false))
        assertEquals(FoveationUpdate.APPLY, r.decide(false, false, 1, false, 0, false))
        assertEquals(listOf(0, 1, 2, 3), FoveationUpdate.entries.map { it.nativeValue })
    }
}

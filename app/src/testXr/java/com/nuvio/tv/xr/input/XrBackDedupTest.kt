package com.nuvio.tv.xr.input

import com.nuvio.tv.xr.input.XrBackDedup.Source
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XrBackDedupTest {
    @Test
    fun `the same press from both sources acts once, whichever comes first`() {
        val d = XrBackDedup(windowMs = 400)
        assertTrue(d.accept(Source.XR_ACTION, 1_000))
        assertFalse(d.accept(Source.SYSTEM_KEY, 1_050))
        assertTrue(d.accept(Source.SYSTEM_KEY, 3_000))
        assertFalse(d.accept(Source.XR_ACTION, 3_020))
    }

    @Test
    fun `repeated presses on one source all count`() {
        val d = XrBackDedup(windowMs = 400)
        assertTrue(d.accept(Source.XR_ACTION, 0))
        assertTrue(d.accept(Source.XR_ACTION, 100))
        assertTrue(d.accept(Source.XR_ACTION, 200))
    }

    @Test
    fun `the other source counts again after the window or after one duplicate`() {
        val d = XrBackDedup(windowMs = 400)
        assertTrue(d.accept(Source.XR_ACTION, 0))
        assertTrue(d.accept(Source.SYSTEM_KEY, 401))
        assertFalse(d.accept(Source.XR_ACTION, 450))
        assertTrue(d.accept(Source.SYSTEM_KEY, 500), "a second system BACK is a new press")
    }
}

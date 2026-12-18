package com.nuvio.xr.runtime.panel

import com.nuvio.xr.runtime.XrSessionLifecycle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PanelRedrawTest {

    @Test
    fun `layer waits for the first frame`() {
        val r = PanelRedraw()
        r.onContentVisible(true, 0)
        assertFalse(r.layerVisible(hasFrame = false, nowMs = 10))
        assertTrue(r.layerVisible(hasFrame = true, nowMs = 10))
    }

    @Test
    fun `never shown content keeps the layer off`() {
        val r = PanelRedraw()
        assertFalse(r.layerVisible(true, 0))
        r.onContentVisible(false, 5)
        assertFalse(r.layerVisible(true, 6))
        assertNull(r.nextChangeAtMs(6))
    }

    @Test
    fun `layer stays for the fade-out, then goes`() {
        val r = PanelRedraw(hideDelayMs = 400)
        r.onContentVisible(true, 0)
        r.onContentVisible(false, 1_000)
        assertTrue(r.layerVisible(true, 1_399))
        assertEquals(1_400L, r.nextChangeAtMs(1_100))
        assertFalse(r.layerVisible(true, 1_400))
        assertNull(r.nextChangeAtMs(1_400))
        // Shown again: visible at once, no pending change.
        r.onContentVisible(true, 2_000)
        assertTrue(r.layerVisible(true, 2_000))
        assertNull(r.nextChangeAtMs(2_000))
    }

    @Test
    fun `repeated hidden reports do not extend the fade`() {
        val r = PanelRedraw(hideDelayMs = 400)
        r.onContentVisible(true, 0)
        r.onContentVisible(false, 100)
        r.onContentVisible(false, 300)
        assertFalse(r.layerVisible(true, 500))
    }

    @Test
    fun `producer renders only while the session runs frames`() {
        val running = setOf(
            XrSessionLifecycle.Phase.STARTING, XrSessionLifecycle.Phase.RESUMING, XrSessionLifecycle.Phase.HIDDEN,
            XrSessionLifecycle.Phase.VISIBLE, XrSessionLifecycle.Phase.FOCUSED,
        )
        for (phase in XrSessionLifecycle.Phase.values()) {
            assertEquals(phase in running, PanelRedraw.producerAttached(phase), phase.name)
        }
    }
}

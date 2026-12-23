package com.nuvio.xr.runtime.panel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PanelLayoutTest {

    @Test
    fun `default 16 by 9 panel is the TV design size at 2 px per dp`() {
        val l = PanelLayout.forScreen(16f / 9f)
        assertEquals(PanelLayout(1920, 1080, 320), l)
        assertEquals(960f, l.widthDp, 0.5f)
        assertEquals(540f, l.heightDp, 0.01f)
    }

    @Test
    fun `panel keeps the screen aspect and the 2D window height in dp`() {
        val l = PanelLayout.forScreen(2.39f, heightDp = 600)
        assertEquals(600f, l.heightDp, 0.01f)
        assertEquals(2.39f, l.widthPx.toFloat() / l.heightPx, 0.01f)
        assertEquals(0, l.widthPx % 2)
        assertEquals(0, l.heightPx % 2)
    }

    @Test
    fun `height is clamped and unknown means the default`() {
        assertEquals(540f, PanelLayout.forScreen(16f / 9f, heightDp = 0).heightDp, 0.01f)
        assertEquals(360f, PanelLayout.forScreen(16f / 9f, heightDp = 100).heightDp, 0.01f)
        assertEquals(1080f, PanelLayout.forScreen(16f / 9f, heightDp = 5000).heightDp, 0.01f)
    }

    @Test
    fun `a larger 2D window keeps its dp size but not more pixels`() {
        val l = PanelLayout.forScreen(16f / 9f, heightDp = 1080)
        assertEquals(PanelLayout(1920, 1080, 160), l)
        assertEquals(1080f, l.heightDp, 0.01f)
        val m = PanelLayout.forScreen(16f / 9f, heightDp = 640)
        assertEquals(PanelLayout(1920, 1080, 270), m)
        assertEquals(640f, m.heightDp, 0.5f)
    }

    @Test
    fun `density drops past the swapchain limit and keeps the dp size`() {
        val l = PanelLayout.forScreen(32f / 9f, heightDp = 1080, maxPx = 4088)
        assertTrue(l.widthPx <= 4088, "width ${l.widthPx}")
        assertTrue(l.densityDpi < 320)
        assertEquals(1080f, l.heightDp, 1080f * 0.01f)
        assertEquals(32f / 9f, l.widthPx.toFloat() / l.heightPx, 0.01f)
    }

    @Test
    fun `bad aspect falls back to 16 by 9`() {
        assertEquals(PanelLayout(1920, 1080, 320), PanelLayout.forScreen(Float.NaN))
        assertEquals(PanelLayout(1920, 1080, 320), PanelLayout.forScreen(0f))
    }
}

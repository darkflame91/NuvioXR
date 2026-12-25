package com.nuvio.tv.xr.pointer

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XrPanelHoverTest {

    @Test
    fun `searches again only where the last search does not hold`() {
        XrPanelHover.onAttach(density = 2f)
        assertFalse(XrPanelHover.clickable)
        assertTrue(XrPanelHover.needsLook(10f, 10f, 1_000))

        XrPanelHover.onLook(XrBounds(0f, 0f, 100f, 50f), 10f, 10f, 1_000)
        assertTrue(XrPanelHover.clickable)
        assertFalse(XrPanelHover.needsLook(99f, 49f, 1_400))
        assertTrue(XrPanelHover.needsLook(101f, 49f, 1_400))
        assertTrue(XrPanelHover.needsLook(10f, 10f, 1_500), "the controls may have changed under it")

        XrPanelHover.onLook(null, 200f, 200f, 2_000)
        assertFalse(XrPanelHover.clickable)
        assertFalse(XrPanelHover.needsLook(210f, 200f, 2_100))
        assertTrue(XrPanelHover.needsLook(217f, 200f, 2_100))

        XrPanelHover.onLook(XrBounds(0f, 0f, 100f, 50f), 10f, 10f, 3_000)
        XrPanelHover.onExit()
        assertFalse(XrPanelHover.clickable)
        assertTrue(XrPanelHover.needsLook(10f, 10f, 3_001))
    }
}

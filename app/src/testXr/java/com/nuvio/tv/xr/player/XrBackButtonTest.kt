package com.nuvio.tv.xr.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XrBackButtonTest {
    private fun shows(menu: Boolean = false, modal: Boolean = false, card: Boolean = false, controls: Boolean = false) =
        XrPlayerControlsSlot.backButtonShows(menu, modal, card, controls)

    @Test
    fun `whatever only BACK closes has a button for a bare hand`() {
        assertTrue(shows(menu = true))
        assertTrue(shows(modal = true))
        assertTrue(shows(card = true))
    }

    @Test
    fun `none over the film alone or the controls, which a pinch beside them hides`() {
        assertFalse(shows())
        assertFalse(shows(controls = true))
        assertFalse(shows(card = true, controls = true), "BACK would hide the controls first")
    }
}

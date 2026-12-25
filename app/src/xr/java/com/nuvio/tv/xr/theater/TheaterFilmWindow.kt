package com.nuvio.tv.xr.theater

import com.nuvio.tv.xr.player.XrPlayerControlsSlot
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.UvRect

/**
 * P2.11: where the film plays while upstream's recommendation page covers the player: the small 16:9 window at the top
 * right (top left in a right-to-left language, where upstream's page is mirrored), at the place
 * [XrPlayerControlsSlot.PanelContent] leaves for it. Pure; JVM-tested.
 */
internal object TheaterFilmWindow {
    /** The film (display aspect [aspect], 0 = unknown) in that window, as a part of the screen. */
    fun rect(panelWidthDp: Float, panelHeightDp: Float, aspect: Float, rightToLeft: Boolean = false): UvRect {
        val pad = XrPlayerControlsSlot.FILM_WINDOW_PAD_DP
        val width = (panelWidthDp - pad) * XrPlayerControlsSlot.FILM_WINDOW_SHARE
        val height = width * 9f / 16f
        val left = if (rightToLeft) pad.toFloat() else panelWidthDp - pad - width
        val window = UvRect(left / panelWidthDp, pad / panelHeightDp, (left + width) / panelWidthDp, (pad + height) / panelHeightDp)
        val film = ScreenRig.fitContent(aspect, 16f / 9f)
        val (u0, v0) = window.toParent(film.u0, film.v0)
        val (u1, v1) = window.toParent(film.u1, film.v1)
        return UvRect(u0, v0, u1, v1)
    }
}

package com.nuvio.xr.runtime.panel

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pixel size and density of a UI panel's VirtualDisplay (P2.4). A full-screen 2D layout (the player controls) keeps
 * its positions when the panel has the screen's aspect ratio and about the same height in dp as the 2D window, so the
 * panel is [heightDp] dp tall and `heightDp × aspect` dp wide, rendered at [densityDpi] (pixels = dp × dpi / 160).
 * The pixel height stops at [MAX_HEIGHT_PX] however large the user made the window (HF17).
 * Pure (JVM-tested in PanelLayoutTest).
 */
data class PanelLayout(val widthPx: Int, val heightPx: Int, val densityDpi: Int) {
    val widthDp: Float get() = widthPx * DP_DPI / densityDpi
    val heightDp: Float get() = heightPx * DP_DPI / densityDpi

    companion object {
        private const val DP_DPI = 160f
        const val MIN_HEIGHT_DP = 360
        const val MAX_HEIGHT_DP = 1080
        /** TV design height of the upstream UI (960 × 540 dp at 16:9). */
        const val DEFAULT_HEIGHT_DP = 540
        /** 2 px per dp (320 dpi): 1920 × 1080 for the default 16:9 panel, sharp at the screen-rig distances. */
        const val DEFAULT_DENSITY_DPI = 320
        const val MIN_DENSITY_DPI = 120
        /**
         * HF17: more is not visible (1080 rows are over 2 texels per eye pixel on the user's screen) and is paid for in
         * every panel frame: with a large 2D window the panels were 3840 × 2160, and the Quest 2 fell to 14-22 fps for
         * 4 s on entering the theater. There are two such panels (controls, subtitles).
         */
        const val MAX_HEIGHT_PX = 1080

        /**
         * Layout for a panel covering a screen of [aspect] (width / height). [heightDp] is clamped to
         * [MIN_HEIGHT_DP]..[MAX_HEIGHT_DP] (0 or less = [DEFAULT_HEIGHT_DP]); the density drops (keeping the dp size)
         * when the height would pass [MAX_HEIGHT_PX], or a side [maxPx] (the runtime's swapchain limit less the P2.0a
         * border).
         * Sizes are even.
         */
        fun forScreen(
            aspect: Float,
            heightDp: Int = DEFAULT_HEIGHT_DP,
            densityDpi: Int = DEFAULT_DENSITY_DPI,
            maxPx: Int = 4088,
        ): PanelLayout {
            val a = if (aspect.isFinite() && aspect > 0f) aspect.coerceIn(0.25f, 8f) else 16f / 9f
            val hDp = (if (heightDp <= 0) DEFAULT_HEIGHT_DP else heightDp).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)
            val wDp = hDp * a
            var dpi = min(densityDpi, (MAX_HEIGHT_PX * DP_DPI / hDp).toInt()).coerceAtLeast(MIN_DENSITY_DPI)
            val largestDp = max(wDp, hDp.toFloat())
            if (largestDp * dpi / DP_DPI > maxPx) dpi = max(MIN_DENSITY_DPI, (maxPx * DP_DPI / largestDp).toInt())
            fun px(dp: Float) = (even((dp * dpi / DP_DPI).roundToInt())).coerceIn(2, max(2, maxPx - maxPx % 2))
            return PanelLayout(px(wDp), px(hDp.toFloat()), dpi)
        }

        private fun even(v: Int) = v - v % 2
    }
}

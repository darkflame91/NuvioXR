package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.math.StereoPacking
import com.nuvio.xr.runtime.math.UvRect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * P2.7 pure placement math for the theater subtitle layer (ARCHITECTURE-render-subtitles.md SU-3). JVM-tested in
 * `TheaterSubtitlePlacementTest`.
 */
internal object TheaterSubtitlePlacement {

    /** Uniform scale and offset that fit a source of `srcW × srcH` centred into `dstW × dstH` (aspect kept). */
    data class Fit(val scale: Float, val dx: Float, val dy: Float)

    /** Pixel rectangle (left/top inclusive, right/bottom exclusive). */
    data class PxRect(val left: Float, val top: Float, val right: Float, val bottom: Float)

    /** libass overlay margins, as upstream's `AssHandler.setMargins(top, bottom, left, right)` takes them. */
    data class Margins(val top: Int, val bottom: Int, val left: Int, val right: Int)

    /**
     * Where the 2D window's subtitle view is drawn in the subtitle panel: fit-centre (the panel has the screen aspect,
     * the 2D window may not). Null for empty sizes.
     */
    fun fit(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Fit? {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return null
        val s = min(dstW.toFloat() / srcW, dstH.toFloat() / srcH)
        return Fit(s, (dstW - srcW * s) / 2f, (dstH - srcH * s) / 2f)
    }

    /** The displayed video rect (screen UV, v down) in panel pixels. */
    fun videoRectPx(rect: UvRect, panelW: Int, panelH: Int): PxRect =
        PxRect(rect.u0 * panelW, rect.v0 * panelH, rect.u1 * panelW, rect.v1 * panelH)

    /**
     * libass margins for a video rect inside the panel (same rounding as upstream's `libassOverlayMargins`), or null
     * when the rect is empty / not finite.
     */
    fun assMargins(rect: PxRect, panelW: Int, panelH: Int): Margins? {
        if (panelW <= 0 || panelH <= 0) return null
        if (!rect.left.isFinite() || !rect.top.isFinite() || !rect.right.isFinite() || !rect.bottom.isFinite()) return null
        if (rect.right <= rect.left || rect.bottom <= rect.top) return null
        return Margins(
            top = max(0, rect.top.roundToInt()),
            bottom = max(0, (panelH - rect.bottom).roundToInt()),
            left = max(0, rect.left.roundToInt()),
            right = max(0, (panelW - rect.right).roundToInt()),
        )
    }

    /**
     * libass storage size for one eye of frame-packed video: the eye's display aspect at the frame height, so a
     * script authored for a 2D picture keeps its aspect (FSBS 3840×1080 would otherwise render 2× narrow). MONO and
     * frame-sequential (MV-HEVC / MVC: the decoder already outputs one eye per frame) return null (leave the player's
     * size). [eyeAspect] is `StereoMath.eyeAspect` of the video.
     */
    fun assStorageSize(videoW: Int, videoH: Int, packing: StereoPacking, eyeAspect: Float): Pair<Int, Int>? {
        if (videoW <= 0 || videoH <= 0) return null
        if (packing == StereoPacking.MONO || packing == StereoPacking.FRAME_SEQUENTIAL) return null
        if (!eyeAspect.isFinite() || eyeAspect <= 0f) return null
        return max(2, (eyeAspect * videoH).roundToInt()) to videoH
    }
}

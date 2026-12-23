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
    data class Margins(val top: Int, val bottom: Int, val left: Int, val right: Int) {
        /** True when the handler holds other margins than these: [applied] is top, bottom, left, right; null = unknown. */
        fun differsFrom(applied: IntArray?): Boolean = applied != null && applied.size == 4 &&
            (applied[0] != top || applied[1] != bottom || applied[2] != left || applied[3] != right)
    }

    /**
     * Where the 2D window's subtitle view is drawn in the subtitle panel: fit-centre (the panel has the screen aspect,
     * the 2D window may not). Null for empty sizes.
     */
    fun fit(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Fit? {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return null
        val s = min(dstW.toFloat() / srcW, dstH.toFloat() / srcH)
        return Fit(s, (dstW - srcW * s) / 2f, (dstH - srcH * s) / 2f)
    }

    /**
     * Where native cues are laid out in the subtitle panel. Upstream already converted bitmap cues to fractions of the
     * 2D window's subtitle view ([windowW] × [windowH]), so they need a frame of that shape, fit-centred; with no laid
     * out view there is no conversion and they are fractions of the picture ([video]). Text without a view to follow
     * uses the whole panel.
     */
    fun cueRectPx(windowW: Int, windowH: Int, panelW: Int, panelH: Int, video: PxRect, bitmap: Boolean): PxRect {
        val f = fit(windowW, windowH, panelW, panelH)
        return when {
            f != null -> PxRect(f.dx, f.dy, f.dx + windowW * f.scale, f.dy + windowH * f.scale)
            bitmap && video.right > video.left && video.bottom > video.top -> video
            else -> PxRect(0f, 0f, panelW.toFloat(), panelH.toFloat())
        }
    }

    /**
     * A 1080p TV shows the 2D UI at 320 dpi, i.e. 540 dp of height; the 2D window (and the panel) is far taller
     * in dp (about 1536), so text sized in sp came out ~2.8x too small relative to the picture (HF6).
     */
    const val TV_REFERENCE_HEIGHT_DP = 540f

    /**
     * Pixel size of native subtitle text so it covers the same fraction of the frame height as on a 1080p TV:
     * `baseSp * sizePercent / 100` sp on a [TV_REFERENCE_HEIGHT_DP] dp tall screen. [frameHeightPx] is the height of
     * the view the text is drawn in. The user's size setting stays a relative multiplier.
     */
    fun tvTextSizePx(baseSp: Float, sizePercent: Int, frameHeightPx: Int): Float {
        if (frameHeightPx <= 0) return 0f
        return baseSp * (sizePercent / 100f) * frameHeightPx / TV_REFERENCE_HEIGHT_DP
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

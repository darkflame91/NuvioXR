package com.nuvio.xr.runtime.math

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * P3.1 frame-packed stereo, render side (ARCHITECTURE-render-stereo.md §3.11). Vocabulary of the test-media catalog
 * (TESTING-media.md §5.1): [MONO], [SBS_HALF], [SBS_FULL], [TB_HALF], [TB_FULL]. MV-HEVC / MVC (Phase 4) and VR
 * projections (Phase 5) are not frame-packed layouts and are not covered here.
 *
 * - SBS: left eye in the left half, right eye in the right half (LR); TB: left eye in the top half (TB / OU order).
 * - HALF: each eye is squeezed to half the width (SBS) or height (TB) and is shown stretched back to the frame's aspect
 *   (HSBS 1920x1080 → 16:9 per eye). FULL: each eye keeps its own pixels (FSBS 3840x1080 → 1920x1080 = 16:9 per eye,
 *   FTB 1920x2160 → 16:9 per eye).
 */
enum class StereoPacking {
    MONO, SBS_HALF, SBS_FULL, TB_HALF, TB_FULL,

    /**
     * P4.3 (ARCHITECTURE-render-mvstereo.md MV4): MV-HEVC / MVC rewritten to alternating eye frames. Each eye gets the
     * whole frame of its own tagged pictures ([com.nuvio.xr.runtime.XrExternalTexture.stereoFrames]); eye aspect =
     * frame aspect. `swapEyes` swaps the tagged eyes.
     */
    FRAME_SEQUENTIAL;

    val sideBySide: Boolean get() = this == SBS_HALF || this == SBS_FULL
    val topBottom: Boolean get() = this == TB_HALF || this == TB_FULL

    companion object {
        /**
         * Catalog names (`SBS_HALF`, any case) and the usual tokens: `mono`/`2d`/`off`, `hsbs`/`half-sbs`,
         * `fsbs`/`sbs`, `htb`/`hou`/`half-tb`/`half-ou`, `ftb`/`tb`/`tab`/`ou`. Null for anything else.
         */
        fun parse(value: String?): StereoPacking? {
            val v = value?.trim()?.lowercase()?.replace('-', '_') ?: return null
            entries.firstOrNull { it.name.lowercase() == v }?.let { return it }
            return when (v) {
                "mono", "2d", "off", "none" -> MONO
                "mv", "multiview", "fs", "frame_seq", "sequential" -> FRAME_SEQUENTIAL
                "hsbs", "half_sbs", "h_sbs" -> SBS_HALF
                "fsbs", "sbs", "full_sbs" -> SBS_FULL
                "htb", "hou", "h_ou", "half_tb", "half_ou", "half_tab" -> TB_HALF
                "ftb", "tb", "tab", "ou", "full_tb", "full_ou" -> TB_FULL
                else -> null
            }
        }
    }
}

/**
 * Render-side stereo layout of the screen: [packing] plus [swapEyes] (RL for SBS, BT for TB: the right eye's picture is
 * in the left / top half). Detection (P3.2) has its own result types; P3.2b maps them to this.
 */
data class StereoLayout(val packing: StereoPacking = StereoPacking.MONO, val swapEyes: Boolean = false) {
    val stereo: Boolean get() = packing != StereoPacking.MONO

    companion object {
        val MONO = StereoLayout()
    }
}

/** Per-eye source regions, display aspect and pixel size of a [StereoLayout]. Pure; JVM-tested (`StereoMathTest`). */
object StereoMath {
    private val LEFT_HALF = UvRect(0f, 0f, 0.5f, 1f)
    private val RIGHT_HALF = UvRect(0.5f, 0f, 1f, 1f)

    // Content UV space has v = 0 at the bottom of the picture (GL convention, before the SurfaceTexture transform, as
    // the copy pass samples it): the top half is v 0.5..1.
    private val TOP_HALF = UvRect(0f, 0.5f, 1f, 1f)
    private val BOTTOM_HALF = UvRect(0f, 0f, 1f, 0.5f)

    /** Source regions (content UV, v = 0 at the bottom) shown to the left and right eye. MONO: the whole frame twice. */
    fun eyeRects(layout: StereoLayout): Pair<UvRect, UvRect> {
        val (first, second) = when {
            layout.packing.sideBySide -> LEFT_HALF to RIGHT_HALF
            layout.packing.topBottom -> TOP_HALF to BOTTOM_HALF
            else -> return UvRect.FULL to UvRect.FULL
        }
        return if (layout.swapEyes) second to first else first to second
    }

    /**
     * Display aspect (width / height) of one eye's picture for a decoded frame of [frameAspect] (pixel width ×
     * pixel aspect ratio / height): HALF formats keep the frame aspect (the eye is stretched back), SBS_FULL halves it,
     * TB_FULL doubles it. 0 for an unknown (≤ 0 or not finite) frame aspect.
     */
    fun eyeAspect(frameAspect: Float, packing: StereoPacking): Float {
        if (frameAspect <= 0f || !frameAspect.isFinite()) return 0f
        return when (packing) {
            StereoPacking.SBS_FULL -> frameAspect / 2f
            StereoPacking.TB_FULL -> frameAspect * 2f
            StereoPacking.MONO, StereoPacking.SBS_HALF, StereoPacking.TB_HALF, StereoPacking.FRAME_SEQUENTIAL -> frameAspect
        }
    }

    /**
     * [eyeAspect] of a packed stereo frame of [widthPx] x [heightPx], not trusting the file's pixel aspect ratio
     * (`frameAspect` / (width / height)). Matroska writers disagree on what `DisplayWidth` x `DisplayHeight` of a
     * `StereoMode` track describe: mkvmerge the whole frame, ffmpeg one eye as stored, which gives a pixel aspect of
     * 0.5 (SBS) or 2 (TB) and would split the picture twice. Such a ratio, and any ratio that gives an implausible eye
     * where square pixels give a plausible one, is ignored. MONO, frame-sequential and unknown sizes: as [eyeAspect].
     */
    fun eyeAspect(frameAspect: Float, packing: StereoPacking, widthPx: Int, heightPx: Int): Float {
        val declared = eyeAspect(frameAspect, packing)
        val packingRatio = when {
            packing.sideBySide -> 0.5f
            packing.topBottom -> 2f
            else -> return declared
        }
        if (declared == 0f || widthPx <= 0 || heightPx <= 0) return declared
        val storedAspect = widthPx.toFloat() / heightPx
        val square = eyeAspect(storedAspect, packing)
        val oneEyeDisplaySize = abs(frameAspect / storedAspect / packingRatio - 1f) < PIXEL_RATIO_TOLERANCE
        return if (oneEyeDisplaySize || (declared !in PLAUSIBLE_EYE_ASPECT && square in PLAUSIBLE_EYE_ASPECT)) square else declared
    }

    /** Flat films, 4:3 to 2.76:1. */
    private val PLAUSIBLE_EYE_ASPECT = 1.2f..2.8f
    private const val PIXEL_RATIO_TOLERANCE = 0.05f

    /**
     * Pixel size of one eye's region of a [width] × [height] frame through [rect] (the swapchain size of a per-eye
     * layer, copied 1:1). Unknown (≤ 0) sizes stay 0. Native twin: `EyeContentSize` in `layer_math.h`.
     */
    fun eyeContentSize(width: Int, height: Int, rect: UvRect): LayerMath.Size {
        if (width <= 0 || height <= 0) return LayerMath.Size(0, 0)
        return LayerMath.Size(
            maxOf(1, (width * rect.width).roundToInt()),
            maxOf(1, (height * rect.height).roundToInt()),
        )
    }
}

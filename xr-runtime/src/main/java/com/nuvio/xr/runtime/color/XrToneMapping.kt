package com.nuvio.xr.runtime.color

/**
 * How HDR video is turned into SDR for the headset (P2.2; session-wide, [com.nuvio.xr.runtime.XrImmersiveSession.toneMapping]).
 * SDR sources are never touched by these settings (except [yuv] = [YuvSampling.YUV_TARGET], a debug override).
 *
 * The output is display-relative: [targetPeakNits] of the HDR signal lands on display white (sRGB 1.0, whatever the
 * panel's absolute brightness). The default 203 nits is the BT.2408 HDR reference ("graphics") white, i.e. the level
 * that SDR white corresponds to (also mpv/libplacebo's SDR assumption): HDR diffuse white then looks like SDR white,
 * and highlights above it are rolled off into the top of the range. Lower values (100) brighten the picture and
 * compress more; higher values (300-400) keep more highlight detail but darken mid-tones.
 */
data class XrToneMapping(
    val operator: Operator = Operator.BT2390,
    val targetPeakNits: Float = DEFAULT_TARGET_PEAK_NITS,
    val gamut: Gamut = Gamut.SOFT,
    val yuv: YuvSampling = YuvSampling.AUTO,
) {
    /** Tone curve, applied to max(R, G, B) in nits (hue and saturation kept). */
    enum class Operator(val code: Int) {
        /** No HDR handling: the PQ/HLG code values are shown as if SDR (washed out; the pre-P2.2 behaviour, A/B only). */
        OFF(0),
        /** Linearize, then clip at the target peak (hue-preserving), no roll-off. */
        CLIP(1),
        /** ITU-R BT.2390 EETF: identity up to a knee, Hermite roll-off of [knee, source peak] into [knee, target]. */
        BT2390(2),
        /** Hable (Uncharted 2) filmic curve, exposure bias 2, white = source peak. */
        HABLE(3),
    }

    /** BT.2020 -> BT.709 gamut mapping of colours outside BT.709 after the matrix. */
    enum class Gamut(val code: Int) {
        /** Per-channel clamp (hue shifts on saturated colours). */
        CLAMP(0),
        /** Desaturate toward the colour's own luminance with a soft knee (starts at 90 % of the way to the edge). */
        SOFT(1),
        /** Desaturate toward luminance just enough to fit (hard edge). */
        HARD(2),
    }

    /**
     * How the YUV video buffer becomes R'G'B'. [AUTO]: GL_EXT_YUV_target with the stream's own matrix and range for HDR
     * (the driver's implicit conversion is not guaranteed to use BT.2020 for 10-bit buffers), the implicit conversion
     * for SDR (unchanged). Falls back to implicit when the extension is missing.
     */
    enum class YuvSampling { AUTO, IMPLICIT, YUV_TARGET }

    fun describe(): String = "$operator ${targetPeakNits.toInt()} nits, gamut $gamut, yuv $yuv"

    companion object {
        const val DEFAULT_TARGET_PEAK_NITS = 203f
        val DEFAULT = XrToneMapping()

        /** Debug extra `toneMap`: `off`, `clip`, `bt2390`, `hable`; null for anything else. */
        fun parseOperator(value: String?): Operator? = when (value?.trim()?.lowercase()) {
            "off", "none" -> Operator.OFF
            "clip" -> Operator.CLIP
            "bt2390", "2390", "eetf" -> Operator.BT2390
            "hable", "filmic" -> Operator.HABLE
            else -> null
        }

        /** Debug extra `gamutMap`: `clamp`, `soft`, `hard`. */
        fun parseGamut(value: String?): Gamut? = when (value?.trim()?.lowercase()) {
            "clamp", "none", "off" -> Gamut.CLAMP
            "soft" -> Gamut.SOFT
            "hard", "clip" -> Gamut.HARD
            else -> null
        }

        /** Debug extra `yuv`: `auto`, `implicit`, `ext` (GL_EXT_YUV_target). */
        fun parseYuv(value: String?): YuvSampling? = when (value?.trim()?.lowercase()) {
            "auto" -> YuvSampling.AUTO
            "implicit", "driver" -> YuvSampling.IMPLICIT
            "ext", "yuv_target", "yuvtarget", "target" -> YuvSampling.YUV_TARGET
            else -> null
        }
    }
}

/**
 * Source colour space declared to the compositor with `XR_FB_color_space` (P2.2 A/B switch). [DEFAULT] makes no call
 * (the runtime's default, unchanged behaviour). Our output is BT.709 / sRGB, so [REC709] is the "correct" declaration;
 * whether the Quest runtime's default already treats layers as Rec.709 is a headset check (TESTING.md).
 */
enum class XrColorSpace(val nativeValue: Int) {
    DEFAULT(-1), UNMANAGED(0), REC2020(1), REC709(2), RIFT_CV1(3), RIFT_S(4), QUEST(5), P3(6), ADOBE_RGB(7);

    companion object {
        fun fromNative(value: Int): XrColorSpace? = entries.firstOrNull { it.nativeValue == value }

        /** Debug extra `colorSpace`: `default`, `rec709`, `rec2020`, `unmanaged`, `quest`, `p3`. */
        fun parse(value: String?): XrColorSpace? = when (value?.trim()?.lowercase()) {
            "default" -> DEFAULT
            "rec709", "709", "srgb" -> REC709
            "rec2020", "2020" -> REC2020
            "unmanaged", "native" -> UNMANAGED
            "quest" -> QUEST
            "p3" -> P3
            else -> null
        }
    }
}

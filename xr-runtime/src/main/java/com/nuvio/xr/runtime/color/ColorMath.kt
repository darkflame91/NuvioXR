package com.nuvio.xr.runtime.color

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * P2.2 colour pipeline: the uniform values for the copy shader ([uniforms]) and a line-by-line Kotlin twin of the GLSL
 * in `xr-runtime/src/main/cpp/color_glsl.inc` (same function names, same constants), so the per-pixel maths is
 * unit-tested on the JVM. `ColorGlslParityTest` reads the .inc file and checks every constant and function name
 * against [GLSL_CONSTANTS] / [GLSL_FUNCTIONS]; the function bodies are kept identical by hand (same order of
 * operations; GLSL `step(edge, x)` = `x >= edge`, `mix(a, b, s)` = `s ? b : a`). The GPU computes in fp32, these in
 * double: tests use tolerances well above fp32 error.
 */
object ColorMath {

    // --- Constants (twins of color_glsl.inc) ---
    const val PQ_M1 = 0.1593017578125
    const val PQ_M2 = 78.84375
    const val PQ_C1 = 0.8359375
    const val PQ_C2 = 18.8515625
    const val PQ_C3 = 18.6875
    const val PQ_MAX_NITS = 10000.0
    const val HLG_A = 0.17883277
    const val HLG_B = 0.28466892
    const val HLG_C = 0.55991073
    const val HLG_PEAK_NITS = 1000.0
    const val HLG_GAMMA = 1.2
    const val HABLE_A = 0.15
    const val HABLE_B = 0.50
    const val HABLE_C = 0.10
    const val HABLE_D = 0.20
    const val HABLE_E = 0.02
    const val HABLE_F = 0.30
    const val HABLE_EXPOSURE = 2.0
    const val GAMUT_KNEE = 0.9
    val LUMA_2020 = doubleArrayOf(0.2627, 0.6780, 0.0593)
    val LUMA_709 = doubleArrayOf(0.2126, 0.7152, 0.0722)
    /** Linear BT.2020 -> BT.709 (ITU-R BT.2087), column-major like the GLSL mat3. */
    val BT2020_TO_BT709 = doubleArrayOf(
        1.660491, -0.124550, -0.018151,
        -0.587641, 1.132900, -0.100579,
        -0.072850, -0.008349, 1.118730,
    )

    /** Every `const` of color_glsl.inc with its value (checked by ColorGlslParityTest). */
    val GLSL_CONSTANTS: Map<String, DoubleArray> = linkedMapOf(
        "PQ_M1" to doubleArrayOf(PQ_M1), "PQ_M2" to doubleArrayOf(PQ_M2), "PQ_C1" to doubleArrayOf(PQ_C1),
        "PQ_C2" to doubleArrayOf(PQ_C2), "PQ_C3" to doubleArrayOf(PQ_C3), "PQ_MAX_NITS" to doubleArrayOf(PQ_MAX_NITS),
        "HLG_A" to doubleArrayOf(HLG_A), "HLG_B" to doubleArrayOf(HLG_B), "HLG_C" to doubleArrayOf(HLG_C),
        "HLG_PEAK_NITS" to doubleArrayOf(HLG_PEAK_NITS), "HLG_GAMMA" to doubleArrayOf(HLG_GAMMA),
        "HABLE_A" to doubleArrayOf(HABLE_A), "HABLE_B" to doubleArrayOf(HABLE_B), "HABLE_C" to doubleArrayOf(HABLE_C),
        "HABLE_D" to doubleArrayOf(HABLE_D), "HABLE_E" to doubleArrayOf(HABLE_E), "HABLE_F" to doubleArrayOf(HABLE_F),
        "HABLE_EXPOSURE" to doubleArrayOf(HABLE_EXPOSURE), "GAMUT_KNEE" to doubleArrayOf(GAMUT_KNEE),
        "LUMA_2020" to LUMA_2020, "LUMA_709" to LUMA_709, "BT2020_TO_BT709" to BT2020_TO_BT709,
    )

    /** Every function of color_glsl.inc (checked by ColorGlslParityTest). */
    val GLSL_FUNCTIONS = listOf(
        "srgbToLinear", "linearToSrgb", "yuvToRgb", "pqToNits", "nitsToPq", "hlgToNits", "hable", "toneMapNits",
        "gamutMap", "hdrToSdr",
    )

    // --- Uniforms (ExternalTexture::color, quad_renderer.h) ---
    const val PARAM_COUNT = 24
    private const val MIN_TARGET_NITS = 48.0
    private const val DEFAULT_PQ_PEAK_NITS = 1000.0

    /** Mode codes as the shader reads them (uColorMode). */
    const val TRANSFER_SDR = 0
    const val TRANSFER_PQ = 1
    const val TRANSFER_HLG = 2

    /**
     * Uniform block for one texture: [0..3] mode (transfer, tone map, gamut, YUV sampling), [4..7] uTone0 (source peak
     * nits, target peak nits, source peak PQ, target peak PQ), [8..11] uTone1 (BT.2390 knee start, Hable 1/f(white),
     * convert BT.2020 -> BT.709 (also picks the HLG OOTF luma), video source 1 / 0), [12..14] uYuvOffset, [15..23] uYuvMatrix (column-major).
     */
    fun uniforms(color: XrVideoColor, toneMapping: XrToneMapping, videoSource: Boolean = true): FloatArray {
        val u = FloatArray(PARAM_COUNT)
        u[0] = when (color.transfer) {
            XrVideoColor.Transfer.SDR -> TRANSFER_SDR
            XrVideoColor.Transfer.PQ -> TRANSFER_PQ
            XrVideoColor.Transfer.HLG -> TRANSFER_HLG
        }.toFloat()
        u[1] = toneMapping.operator.code.toFloat()
        u[2] = toneMapping.gamut.code.toFloat()
        // GL_EXT_YUV_target (and the YUV diagnostic, u[11]) only for video textures: a panel is RGBA, where sampling
        // through the Y2Y sampler is invalid. The `yuv=ext` debug override therefore applies to video only.
        u[3] = if (!videoSource) 0f else when (toneMapping.yuv) {
            XrToneMapping.YuvSampling.YUV_TARGET -> 1f
            XrToneMapping.YuvSampling.IMPLICIT -> 0f
            XrToneMapping.YuvSampling.AUTO -> if (color.isHdr) 1f else 0f
        }
        u[11] = if (videoSource) 1f else 0f
        val src = sourcePeakNits(color)
        val dst = targetPeakNits(toneMapping)
        val srcPq = nitsToPq(src)
        val dstPq = nitsToPq(dst)
        u[4] = src.toFloat()
        u[5] = dst.toFloat()
        u[6] = srcPq.toFloat()
        u[7] = dstPq.toFloat()
        u[8] = max(1.5 * dstPq / srcPq - 0.5, 0.0).toFloat()
        u[9] = (1.0 / hable(HABLE_EXPOSURE * src / dst)).toFloat()
        u[10] = if (color.primaries == XrVideoColor.Primaries.BT709 || color.primaries == XrVideoColor.Primaries.BT601) 0f else 1f
        val (offset, matrix) = yuvTransform(color.primaries, color.range, color.bitDepth)
        for (i in 0..2) u[12 + i] = offset[i].toFloat()
        for (i in 0..8) u[15 + i] = matrix[i].toFloat()
        return u
    }

    /** Peak the tone curve maps from: PQ: MaxCLL, else mastering max, else 1000 nits (clamped 100..10000); HLG: 1000. */
    fun sourcePeakNits(color: XrVideoColor): Double = when (color.transfer) {
        XrVideoColor.Transfer.HLG -> HLG_PEAK_NITS
        else -> {
            val stated = when {
                color.maxCllNits > 0 -> color.maxCllNits.toDouble()
                color.masteringMaxNits > 0 -> color.masteringMaxNits.toDouble()
                else -> DEFAULT_PQ_PEAK_NITS
            }
            stated.coerceIn(100.0, PQ_MAX_NITS)
        }
    }

    fun targetPeakNits(toneMapping: XrToneMapping): Double =
        toneMapping.targetPeakNits.toDouble().coerceIn(MIN_TARGET_NITS, PQ_MAX_NITS)

    /**
     * Y'CbCr (normalized codes n = code / (2^N - 1), as GL_EXT_YUV_target returns them) -> R'G'B' = M * (n - offset).
     * Matrix from Kr/Kb of the primaries (BT.601, BT.709, BT.2020 NCL; unknown = BT.709), range scaling for the bit
     * depth folded in. Returns (offset[3], matrix[9] column-major).
     */
    fun yuvTransform(primaries: XrVideoColor.Primaries, range: XrVideoColor.Range, bitDepth: Int): Pair<DoubleArray, DoubleArray> {
        val (kr, kb) = when (primaries) {
            XrVideoColor.Primaries.BT601 -> 0.299 to 0.114
            XrVideoColor.Primaries.BT2020 -> 0.2627 to 0.0593
            else -> 0.2126 to 0.0722
        }
        val kg = 1.0 - kr - kb
        val n = bitDepth.coerceIn(8, 16)
        val maxCode = (1 shl n) - 1.0
        val unit = (1 shl (n - 8)).toDouble()
        val offset: DoubleArray
        val sy: Double
        val sc: Double
        if (range == XrVideoColor.Range.LIMITED) {
            offset = doubleArrayOf(16 * unit / maxCode, 128 * unit / maxCode, 128 * unit / maxCode)
            sy = maxCode / (219 * unit)
            sc = maxCode / (224 * unit)
        } else {
            val half = (1 shl (n - 1)) / maxCode
            offset = doubleArrayOf(0.0, half, half)
            sy = 1.0
            sc = 1.0
        }
        val matrix = doubleArrayOf(
            sy, sy, sy,                                                   // Y' column
            0.0, -2.0 * kb * (1 - kb) / kg * sc, 2.0 * (1 - kb) * sc,      // Cb column
            2.0 * (1 - kr) * sc, -2.0 * kr * (1 - kr) / kg * sc, 0.0,      // Cr column
        )
        return offset to matrix
    }

    // --- Per-pixel twins of color_glsl.inc ---

    fun srgbToLinear(c: Double): Double = if (c >= 0.04045) ((c + 0.055) / 1.055).pow(2.4) else c / 12.92

    fun linearToSrgb(x: Double): Double {
        val c = x.coerceIn(0.0, 1.0)
        return if (c >= 0.0031308) 1.055 * c.pow(1.0 / 2.4) - 0.055 else c * 12.92
    }

    fun yuvToRgb(yuv: DoubleArray, u: FloatArray): DoubleArray {
        val d = DoubleArray(3) { yuv[it] - u[12 + it] }
        return DoubleArray(3) { row ->
            (u[15 + row] * d[0] + u[18 + row] * d[1] + u[21 + row] * d[2]).coerceIn(0.0, 1.0)
        }
    }

    fun pqToNits(e: Double): Double {
        val p = e.coerceIn(0.0, 1.0).pow(1.0 / PQ_M2)
        return PQ_MAX_NITS * (max(p - PQ_C1, 0.0) / (PQ_C2 - PQ_C3 * p)).pow(1.0 / PQ_M1)
    }

    fun nitsToPq(nits: Double): Double {
        val y = (nits / PQ_MAX_NITS).coerceIn(0.0, 1.0).pow(PQ_M1)
        return ((PQ_C1 + PQ_C2 * y) / (1.0 + PQ_C3 * y)).pow(PQ_M2)
    }

    /** [bt2020]: the stream's primaries are BT.2020 (u[10] > 0.5), else BT.709 / BT.601; picks the OOTF luma coefficients. */
    fun hlgToNits(signal: DoubleArray, bt2020: Boolean = true): DoubleArray {
        val scene = DoubleArray(3) {
            val e = signal[it].coerceIn(0.0, 1.0)
            if (e >= 0.5) (exp((e - HLG_C) / HLG_A) + HLG_B) / 12.0 else e * e / 3.0
        }
        val ys = dot(if (bt2020) LUMA_2020 else LUMA_709, scene)
        val gain = HLG_PEAK_NITS * max(ys, 0.0).pow(HLG_GAMMA - 1.0)
        return DoubleArray(3) { gain * scene[it] }
    }

    fun hable(x: Double): Double =
        (x * (HABLE_A * x + HABLE_C * HABLE_B) + HABLE_D * HABLE_E) / (x * (HABLE_A * x + HABLE_B) + HABLE_D * HABLE_F) -
            HABLE_E / HABLE_F

    fun toneMapNits(m: Double, op: Int, u: FloatArray): Double {
        val dstPeak = u[5].toDouble()
        if (op == 2) {
            val ks = u[8].toDouble()
            if (ks >= 1.0) return min(m, dstPeak)
            val e1 = min(nitsToPq(m) / u[6], 1.0)
            if (e1 < ks) return m
            val t = (e1 - ks) / (1.0 - ks)
            val t2 = t * t
            val t3 = t2 * t
            val maxLum = u[7].toDouble() / u[6]
            val e2 = (2.0 * t3 - 3.0 * t2 + 1.0) * ks + (t3 - 2.0 * t2 + t) * (1.0 - ks) + (-2.0 * t3 + 3.0 * t2) * maxLum
            return min(pqToNits(e2 * u[6]), dstPeak)
        }
        if (op == 3) {
            return dstPeak * (hable(HABLE_EXPOSURE * m / dstPeak) * u[9]).coerceIn(0.0, 1.0)
        }
        return min(m, dstPeak)
    }

    fun gamutMap(c: DoubleArray, mode: Int): DoubleArray {
        if (mode == 0) return c.copyOf()
        val y = dot(LUMA_709, c)
        if (y <= 0.0) return DoubleArray(3)
        if (y >= 1.0) return DoubleArray(3) { 1.0 }
        val d = DoubleArray(3) { c[it] - y }
        val lim = DoubleArray(3) { if (d[it] <= 0.0) y / max(-d[it], 1e-6) else (1.0 - y) / max(d[it], 1e-6) }
        val tMax = min(min(lim[0], lim[1]), lim[2])
        val r = 1.0 / max(tMax, 1e-6)
        var rOut = r
        if (mode == 2) {
            rOut = min(r, 1.0)
        } else if (r > GAMUT_KNEE) {
            val over = r - GAMUT_KNEE
            rOut = GAMUT_KNEE + over / (1.0 + over / (1.0 - GAMUT_KNEE))
        }
        return DoubleArray(3) { y + d[it] * (rOut / r) }
    }

    fun hdrToSdr(rgb: DoubleArray, u: FloatArray): DoubleArray {
        val nits = if (u[0].toInt() == TRANSFER_PQ) DoubleArray(3) { pqToNits(rgb[it]) } else hlgToNits(rgb, u[10] > 0.5f)
        val m = max(max(nits[0], nits[1]), nits[2])
        val rel = if (m > 0.0) {
            val scale = toneMapNits(m, u[1].toInt(), u) / m / u[5]
            DoubleArray(3) { nits[it] * scale }
        } else {
            DoubleArray(3)
        }
        val c = if (u[10] > 0.5f) mat3(BT2020_TO_BT709, rel) else rel
        return gamutMap(c, u[2].toInt()).map { it.coerceIn(0.0, 1.0) }.toDoubleArray()
    }

    /**
     * Twin of the external fragment shader's main (quad_renderer.cpp) for an sRGB (linear-output) target and a white
     * tint: [sample] is the implicit R'G'B' sample, or the Y'CbCr codes when u[3] selects GL_EXT_YUV_target. Returns
     * the linear value written (the hardware then sRGB-encodes it).
     */
    fun shade(sample: DoubleArray, u: FloatArray): DoubleArray {
        val rgb = if (u[3] > 0.5f) yuvToRgb(sample, u) else sample
        return if (u[0].toInt() != 0 && u[1].toInt() != 0) hdrToSdr(rgb, u) else DoubleArray(3) { srgbToLinear(rgb[it]) }
    }

    /** Linear BT.2020 luminance-preserving check helper and shared vector maths. */
    fun dot(a: DoubleArray, b: DoubleArray): Double = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    /** Column-major 3x3 matrix times vector (GLSL `mat3 * vec3`). */
    fun mat3(m: DoubleArray, v: DoubleArray): DoubleArray =
        DoubleArray(3) { row -> m[row] * v[0] + m[3 + row] * v[1] + m[6 + row] * v[2] }
}

package com.nuvio.xr.runtime.color

import kotlin.math.abs

/**
 * P2.2 diagnostic: which Y'CbCr -> R'G'B' conversion does the driver apply when a YUV video buffer is sampled through
 * `samplerExternalOES`? The native copy pass samples the same 8 x 8 points of a few frames twice: through the implicit
 * conversion and as raw Y'CbCr codes through GL_EXT_YUV_target (QuadLayers::MaybeSampleYuv). Here every candidate
 * matrix (BT.601 / BT.709 / BT.2020 NCL) x range (limited / full) is applied to the raw codes and compared with what the
 * driver returned; the best match is the driver's conversion. Pure (JVM-tested).
 */
object YuvConversionCheck {

    data class Result(
        /** Best candidate, e.g. `bt2020-limited`; null when GL_EXT_YUV_target was unavailable (no raw codes). */
        val best: String?,
        /** Mean absolute R'G'B' error of each candidate (8-bit read-back: ~0.002 is a perfect match). */
        val errors: Map<String, Double>,
        /** Too little chroma in the samples, or the two best candidates too close, to tell them apart. */
        val ambiguous: Boolean,
        val samples: Int,
        /** Mean |Cb - 0.5| + |Cr - 0.5| of the samples (how colourful the frames were). */
        val chromaSpread: Double,
        /** The conversion the colour description expects (what our GL_EXT_YUV_target path uses). */
        val expected: String,
    ) {
        /** True when the driver's implicit conversion matches the stream's own matrix and range. */
        val implicitMatchesExpected: Boolean? get() = if (best == null || ambiguous) null else best == expected

        fun toMap(): Map<String, Any?> = linkedMapOf(
            "implicitConversion" to best,
            "expected" to expected,
            "implicitMatchesExpected" to implicitMatchesExpected,
            "ambiguous" to ambiguous,
            "samples" to samples,
            "chromaSpread" to "%.3f".format(chromaSpread),
            "errors" to errors.mapValues { "%.4f".format(it.value) },
        )
    }

    private const val MIN_CHROMA_SPREAD = 0.02
    private const val MIN_MARGIN = 0.003

    fun name(primaries: XrVideoColor.Primaries, range: XrVideoColor.Range): String {
        val matrix = when (primaries) {
            XrVideoColor.Primaries.BT601 -> "bt601"
            XrVideoColor.Primaries.BT2020 -> "bt2020"
            else -> "bt709"
        }
        return "$matrix-${range.name.lowercase()}"
    }

    /**
     * [samples]: QuadLayers::YuvSamples layout, 6 floats per point (implicit R', G', B', then Y', Cb, Cr codes; the
     * latter -1 without GL_EXT_YUV_target). [color]: the stream's description (bit depth, expected matrix / range).
     */
    fun classify(samples: FloatArray, color: XrVideoColor): Result {
        val expected = name(color.primaries, color.range)
        val count = samples.size / 6
        if (count == 0 || samples[3] < 0f) return Result(null, emptyMap(), true, count, 0.0, expected)
        var chroma = 0.0
        for (i in 0 until count) chroma += abs(samples[i * 6 + 4] - 0.5) + abs(samples[i * 6 + 5] - 0.5)
        chroma /= count
        val errors = LinkedHashMap<String, Double>()
        for (primaries in listOf(XrVideoColor.Primaries.BT601, XrVideoColor.Primaries.BT709, XrVideoColor.Primaries.BT2020)) {
            for (range in XrVideoColor.Range.entries) {
                val u = ColorMath.uniforms(color.copy(primaries = primaries, range = range), XrToneMapping.DEFAULT)
                var error = 0.0
                for (i in 0 until count) {
                    val base = i * 6
                    val yuv = doubleArrayOf(samples[base + 3].toDouble(), samples[base + 4].toDouble(), samples[base + 5].toDouble())
                    val rgb = ColorMath.yuvToRgb(yuv, u)
                    for (c in 0..2) error += abs(rgb[c] - samples[base + c])
                }
                errors[name(primaries, range)] = error / (count * 3)
            }
        }
        val ranked = errors.entries.sortedBy { it.value }
        val ambiguous = chroma < MIN_CHROMA_SPREAD || ranked[1].value - ranked[0].value < MIN_MARGIN
        return Result(ranked[0].key, errors, ambiguous, count, chroma, expected)
    }
}

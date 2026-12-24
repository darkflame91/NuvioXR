package com.nuvio.xr.runtime.depth

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** P3.5: an 8-bit nearness map (0 far … 255 near), row-major, row 0 = picture top. */
class DepthMap(val width: Int, val height: Int, val bytes: ByteArray) {
    init {
        require(width > 0 && height > 0 && bytes.size >= width * height) { "bad depth map $width x $height" }
    }

    fun nearness(x: Int, y: Int): Float = (bytes[y * width + x].toInt() and 0xFF) / 255f

    /** Rows flipped to GL order (row 0 = picture bottom), as the native upload expects. */
    fun bottomUpBytes(): ByteArray {
        val out = ByteArray(width * height)
        for (y in 0 until height) System.arraycopy(bytes, y * width, out, (height - 1 - y) * width, width)
        return out
    }

    /** P6.7c: the same map with its depth range scaled by [factor] around the screen plane (0 = flat, 1 = as is). */
    fun weakened(factor: Float): DepthMap {
        val middle = SynthStereo.DEFAULT_CONVERGENCE * 255f
        return DepthMap(width, height, ByteArray(width * height) {
            (middle + ((bytes[it].toInt() and 0xFF) - middle) * factor).roundToInt().coerceIn(0, 255).toByte()
        })
    }
}

/**
 * P3.5 depth post-processing (notes:ARCHITECTURE-render-zipdepth ZD-3c), pure and JVM-tested: robust
 * normalisation of the model's relative inverse depth, spatial pre-smoothing, temporal smoothing with scene-cut reset,
 * 8-bit quantisation. Not thread-safe (one worker owns it).
 */
class DepthPostProcess(
    private val alpha: Float = DEFAULT_ALPHA,
    private val cutThreshold: Float = DEFAULT_CUT_THRESHOLD,
    private val blurRadius: Int = DEFAULT_BLUR_RADIUS,
) {
    private var state: FloatArray? = null
    private var stateW = 0
    private var stateH = 0

    /** Forgets the history (new title, seek, toggle): the next map is taken as it is. */
    fun reset() {
        state = null
    }

    /**
     * One model output ([raw] = relative inverse depth, larger = nearer, row 0 = top) to the smoothed 8-bit map.
     * Non-finite values count as the far end. [cut] (P6.7c, [SceneCutDetector]): the input starts a new shot, so the
     * map is taken as it is; a depth change above the threshold does the same.
     */
    fun process(raw: FloatArray, width: Int, height: Int, cut: Boolean = false): DepthMap {
        require(width > 0 && height > 0 && raw.size >= width * height)
        val normalized = boxBlur(normalize(raw, width * height), width, height, blurRadius)
        val previous = state
        val smoothed = if (cut || previous == null || stateW != width || stateH != height ||
            meanAbsDiff(previous, normalized) > cutThreshold
        ) {
            normalized
        } else {
            FloatArray(normalized.size) { previous[it] + alpha * (normalized[it] - previous[it]) }
        }
        state = smoothed
        stateW = width
        stateH = height
        return quantize(smoothed, width, height)
    }

    companion object {
        const val DEFAULT_ALPHA = 0.35f
        /** P6.7c: the second net behind [SceneCutDetector]; at 0.25 fast pans restarted the smoothing all the time. */
        const val DEFAULT_CUT_THRESHOLD = 0.4f
        const val DEFAULT_BLUR_RADIUS = 2
        const val LOW_PERCENTILE = 0.02f
        const val HIGH_PERCENTILE = 0.98f

        /** Maps [values] to 0 … 1 between their 2nd and 98th percentiles (clamped); a flat map becomes 0.5. */
        fun normalize(values: FloatArray, count: Int = values.size): FloatArray {
            val finite = FloatArray(count) { if (values[it].isFinite()) values[it] else Float.NaN }
            var n = 0
            val sorted = FloatArray(count)
            for (v in finite) if (!v.isNaN()) sorted[n++] = v
            if (n == 0) return FloatArray(count) { 0.5f }
            java.util.Arrays.sort(sorted, 0, n)
            val lo = sorted[((n - 1) * LOW_PERCENTILE).roundToInt()]
            val hi = sorted[((n - 1) * HIGH_PERCENTILE).roundToInt()]
            val span = hi - lo
            if (span <= 1e-6f) return FloatArray(count) { 0.5f }
            return FloatArray(count) { i ->
                val v = finite[i]
                if (v.isNaN()) 0f else ((v - lo) / span).coerceIn(0f, 1f)
            }
        }

        /** Separable box blur with clamped edges (radius 0 = copy). */
        fun boxBlur(values: FloatArray, width: Int, height: Int, radius: Int): FloatArray {
            if (radius <= 0) return values.copyOf()
            val tmp = FloatArray(width * height)
            val out = FloatArray(width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    var sum = 0f
                    for (k in -radius..radius) sum += values[y * width + (x + k).coerceIn(0, width - 1)]
                    tmp[y * width + x] = sum / (2 * radius + 1)
                }
            }
            for (y in 0 until height) {
                for (x in 0 until width) {
                    var sum = 0f
                    for (k in -radius..radius) sum += tmp[(y + k).coerceIn(0, height - 1) * width + x]
                    out[y * width + x] = sum / (2 * radius + 1)
                }
            }
            return out
        }

        fun meanAbsDiff(a: FloatArray, b: FloatArray): Float {
            val n = min(a.size, b.size)
            if (n == 0) return 0f
            var sum = 0.0
            for (i in 0 until n) sum += abs(a[i] - b[i])
            return (sum / n).toFloat()
        }

        fun quantize(values: FloatArray, width: Int, height: Int): DepthMap =
            DepthMap(width, height, ByteArray(width * height) { (values[it].coerceIn(0f, 1f) * 255f).roundToInt().toByte() })

        /**
         * The no-model fallback (ZD-3): a ground-plane prior, nearer towards the bottom: z(v) = 0.15 + 0.6 · v with
         * v = 0 at the top row and 1 at the bottom row.
         */
        fun groundPlanePrior(width: Int = 64, height: Int = 36): DepthMap {
            val h = max(1, height - 1)
            return quantize(FloatArray(width * height) { 0.15f + 0.6f * ((it / width).toFloat() / h) }, width, height)
        }
    }
}

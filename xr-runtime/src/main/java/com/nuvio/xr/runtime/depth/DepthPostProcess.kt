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
 * normalisation of the model's relative inverse depth, widening of near objects and pre-smoothing (BL53), temporal smoothing with scene-cut reset,
 * 8-bit quantisation. Not thread-safe (one worker owns it).
 */
class DepthPostProcess(
    private val alpha: Float = DEFAULT_ALPHA,
    private val cutThreshold: Float = DEFAULT_CUT_THRESHOLD,
    private val blurRadius: Int = DEFAULT_BLUR_RADIUS,
    private val growX: Int = DEFAULT_GROW_X,
    private val growY: Int = DEFAULT_GROW_Y,
) {
    /** BL53 A/B: true = the smoothing used before (no widening of near objects). A change starts afresh. */
    var oldEdges: Boolean = false
        set(value) {
            if (field != value) reset()
            field = value
        }

    /** The moving average; [hasState] false = the next map is taken as it is. The other buffers are reused (BL52). */
    private var state = FloatArray(0)
    private var stateW = 0
    private var stateH = 0
    private var hasState = false
    private var work = FloatArray(0)
    private var spare = FloatArray(0)

    /** Forgets the history (new title, seek, toggle): the next map is taken as it is. */
    fun reset() {
        hasState = false
    }

    /**
     * One model output ([raw] = relative inverse depth, larger = nearer, row 0 = top) to the smoothed 8-bit map.
     * Non-finite values count as the far end. [cut] (P6.7c, [SceneCutDetector]): the input starts a new shot, so the
     * map is taken as it is; a depth change above the threshold does the same.
     */
    fun process(raw: FloatArray, width: Int, height: Int, cut: Boolean = false): DepthMap {
        val n = width * height
        require(width > 0 && height > 0 && raw.size >= n)
        if (stateW != width || stateH != height) {
            state = FloatArray(n)
            work = FloatArray(n)
            spare = FloatArray(n)
            stateW = width
            stateH = height
            hasState = false
        }
        normalize(raw, n, work, spare)
        if (!oldEdges) growNear(work, width, height, growX, growY, spare)
        boxBlur(work, width, height, blurRadius, spare)
        if (cut || !hasState || meanAbsDiff(state, work) > cutThreshold) {
            System.arraycopy(work, 0, state, 0, n)
        } else {
            for (i in 0 until n) state[i] += alpha * (work[i] - state[i])
        }
        hasState = true
        return quantize(state, width, height)
    }

    companion object {
        const val DEFAULT_ALPHA = 0.35f
        /** P6.7c: the second net behind [SceneCutDetector]; at 0.25 fast pans restarted the smoothing all the time. */
        const val DEFAULT_CUT_THRESHOLD = 0.4f
        /** With 2 the warp's fixed point has one solution even at a full-range edge at 100 % depth; with 1 it has not. */
        const val DEFAULT_BLUR_RADIUS = 2
        /**
         * BL53: near objects are widened by this many texels, so the soft edge of the map lies on the background and
         * the object's own rim (hair, shoulders) moves with it instead of being squeezed. Sideways as much as the blur
         * reaches; less up and down, where the warp moves nothing.
         */
        const val DEFAULT_GROW_X = 2
        const val DEFAULT_GROW_Y = 1
        /** The width the radii above belong to. */
        private const val REFERENCE_WIDTH = 384f

        /** BL52: the smoothing for maps [width] texels wide: the radii cover the same part of the picture everywhere. */
        fun forWidth(width: Int): DepthPostProcess {
            val scale = max(1f, width / REFERENCE_WIDTH)
            return DepthPostProcess(blurRadius = (DEFAULT_BLUR_RADIUS * scale).roundToInt(),
                growX = (DEFAULT_GROW_X * scale).roundToInt(), growY = (DEFAULT_GROW_Y * scale).roundToInt())
        }

        const val LOW_PERCENTILE = 0.02f
        const val HIGH_PERCENTILE = 0.98f

        /** Maps [values] to 0 … 1 between their 2nd and 98th percentiles (clamped); a flat map becomes 0.5. */
        fun normalize(values: FloatArray, count: Int = values.size): FloatArray =
            FloatArray(count).also { normalize(values, count, it, FloatArray(count)) }

        private fun normalize(values: FloatArray, count: Int, out: FloatArray, scratch: FloatArray) {
            var n = 0
            for (i in 0 until count) if (values[i].isFinite()) scratch[n++] = values[i]
            if (n == 0) return out.fill(0.5f, 0, count)
            val low = ((n - 1) * LOW_PERCENTILE).roundToInt()
            val high = ((n - 1) * HIGH_PERCENTILE).roundToInt()
            val lo = select(scratch, 0, n - 1, low)
            val span = select(scratch, low, n - 1, high) - lo
            if (span <= 1e-6f) return out.fill(0.5f, 0, count)
            for (i in 0 until count) {
                val v = values[i]
                out[i] = if (v.isFinite()) ((v - lo) / span).coerceIn(0f, 1f) else 0f
            }
        }

        /** The value that sorting would put at [k], looking only at [from] … [to]; smaller ones end up before it. */
        internal fun select(a: FloatArray, from: Int, to: Int, k: Int): Float {
            var lo = from
            var hi = to
            while (lo < hi) {
                val x = a[lo]
                val y = a[(lo + hi) ushr 1]
                val z = a[hi]
                val pivot = max(min(x, y), min(max(x, y), z))
                var i = lo
                var j = hi
                while (i <= j) {
                    while (a[i] < pivot) i++
                    while (a[j] > pivot) j--
                    if (i <= j) {
                        val t = a[i]
                        a[i] = a[j]
                        a[j] = t
                        i++
                        j--
                    }
                }
                if (k <= j) hi = j else if (k >= i) lo = i else return a[k]
            }
            return a[k]
        }

        /** Greatest value within [rx] columns and [ry] rows (BL53: near objects grow); 0 / 0 = copy. */
        fun growNear(values: FloatArray, width: Int, height: Int, rx: Int, ry: Int): FloatArray =
            values.copyOf().also { growNear(it, width, height, rx, ry, FloatArray(width * height)) }

        private fun growNear(values: FloatArray, width: Int, height: Int, rx: Int, ry: Int, scratch: FloatArray) {
            if (rx > 0) {
                for (y in 0 until height) {
                    val row = y * width
                    for (x in 0 until width) {
                        var m = values[row + x]
                        for (i in max(0, x - rx)..min(width - 1, x + rx)) if (values[row + i] > m) m = values[row + i]
                        scratch[row + x] = m
                    }
                }
            } else {
                System.arraycopy(values, 0, scratch, 0, width * height)
            }
            System.arraycopy(scratch, 0, values, 0, width * height)
            for (y in 0 until height) {
                val row = y * width
                for (j in max(0, y - ry)..min(height - 1, y + ry)) {
                    if (j == y) continue
                    val other = j * width
                    for (x in 0 until width) if (scratch[other + x] > values[row + x]) values[row + x] = scratch[other + x]
                }
            }
        }

        /** Separable box blur with clamped edges (radius 0 = copy). */
        fun boxBlur(values: FloatArray, width: Int, height: Int, radius: Int): FloatArray =
            values.copyOf().also { boxBlur(it, width, height, radius, FloatArray(width * height)) }

        /** Running sums, so that the cost does not grow with the radius. */
        private fun boxBlur(values: FloatArray, width: Int, height: Int, radius: Int, scratch: FloatArray) {
            if (radius <= 0) return
            val scale = 1f / (2 * radius + 1)
            for (y in 0 until height) {
                val row = y * width
                val end = row + width - 1
                var sum = 0f
                for (k in -radius..radius) sum += values[(row + k).coerceIn(row, end)]
                for (x in 0 until width) {
                    scratch[row + x] = sum * scale
                    sum += values[min(row + x + radius + 1, end)] - values[max(row + x - radius, row)]
                }
            }
            val sums = FloatArray(width)
            for (k in -radius..radius) {
                val row = k.coerceIn(0, height - 1) * width
                for (x in 0 until width) sums[x] += scratch[row + x]
            }
            for (y in 0 until height) {
                val row = y * width
                val enter = min(y + radius + 1, height - 1) * width
                val leave = max(y - radius, 0) * width
                for (x in 0 until width) {
                    values[row + x] = sums[x] * scale
                    sums[x] += scratch[enter + x] - scratch[leave + x]
                }
            }
        }

        fun meanAbsDiff(a: FloatArray, b: FloatArray): Float {
            val n = min(a.size, b.size)
            if (n == 0) return 0f
            var sum = 0.0
            for (i in 0 until n) sum += abs(a[i] - b[i])
            return (sum / n).toFloat()
        }

        fun quantize(values: FloatArray, width: Int, height: Int): DepthMap =
            DepthMap(width, height, ByteArray(width * height) { (values[it].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte() })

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

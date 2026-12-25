package com.nuvio.xr.runtime.depth

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * P6.7c (D102): scene cuts on the model's input pictures, so the depth smoothing restarts on a new shot. Compares each
 * captured picture with the previous one, which is 1/7 to 1/3 s older (a moving shot differs a lot). A cut needs all of:
 * - **structure**: the luma cells, each picture normalised by its own mean and spread (so a flash or a fade, which only
 *   changes brightness and contrast, stays low), differ by more than [MIN_STRUCTURE];
 * - **content**: the luma histogram or the chroma histogram moved ([MIN_HISTOGRAM]; a pan keeps them nearly the same);
 * - **a jump**: the structure difference is [JUMP] times that of the previous pair (a fast pan stays high all the time).
 * Luma is square-rooted first, so dark scenes keep their detail. Black bars are left out of the structure test.
 * One sample every second pixel in both directions, no allocation per call. Not thread-safe (one worker owns it).
 */
class SceneCutDetector(private val width: Int, private val height: Int) {
    /** BL52: the thresholds were tuned at [TUNED_WIDTH]; a wider picture is sampled at the same places of the scene. */
    private val step = max(1f, width / TUNED_WIDTH)
    private val columns = (width / step).toInt() / CELL_PX
    private val rows = (height / step).toInt() / CELL_PX

    private class Picture(cells: Int) {
        val luma = FloatArray(cells)
        val histogram = IntArray(LUMA_BINS)
        val chroma = IntArray(CHROMA_BINS * CHROMA_BINS)
    }

    private var previous = Picture(columns * rows)
    private var current = Picture(columns * rows)
    private var hasPrevious = false
    private var previousStructure = 0f
    private val rowUsed = BooleanArray(rows)
    private val columnUsed = BooleanArray(columns)

    init {
        require(columns > 0 && rows > 0) { "bad picture $width x $height" }
    }

    /** Forgets the previous picture: the next call returns false. */
    fun reset() {
        hasPrevious = false
        previousStructure = 0f
    }

    /** True when [rgba] (4 bytes per pixel, row-major, [width] × [height]) starts a new shot; keeps it for the next. */
    fun isCut(rgba: ByteArray): Boolean {
        require(rgba.size >= width * height * 4) { "bad picture buffer" }
        measure(rgba, current)
        var cut = false
        if (hasPrevious) {
            val structure = structureDifference(previous.luma, current.luma)
            val content = difference(previous.histogram, current.histogram) +
                CHROMA_WEIGHT * difference(previous.chroma, current.chroma)
            cut = structure > MIN_STRUCTURE && content > MIN_HISTOGRAM && structure > JUMP * previousStructure
            // After a cut the next pair is inside the new shot: nothing to compare its motion with.
            previousStructure = if (cut) 0f else structure
        }
        previous = current.also { current = previous }
        hasPrevious = true
        return cut
    }

    private fun measure(rgba: ByteArray, into: Picture) {
        into.histogram.fill(0)
        into.chroma.fill(0)
        for (row in 0 until rows) {
            for (column in 0 until columns) {
                var sum = 0
                var y = row * CELL_PX + 1
                while (y < (row + 1) * CELL_PX) {
                    val line = (y * step).toInt() * width
                    var x = column * CELL_PX + 1
                    while (x < (column + 1) * CELL_PX) {
                        val p = (line + (x * step).toInt()) * 4
                        val r = rgba[p].toInt() and 0xFF
                        val g = rgba[p + 1].toInt() and 0xFF
                        val b = rgba[p + 2].toInt() and 0xFF
                        val luma = LIFTED[(77 * r + 150 * g + 29 * b) shr 8]
                        sum += luma
                        into.histogram[luma shr 3]++
                        // Red and blue shares of the brightness (hue, roughly), 8 bins each around grey.
                        val total = r + g + b + 24
                        val red = min(max((r + 8) * 24 / total - 4, 0), CHROMA_BINS - 1)
                        val blue = min(max((b + 8) * 24 / total - 4, 0), CHROMA_BINS - 1)
                        into.chroma[red * CHROMA_BINS + blue]++
                        x += 2
                    }
                    y += 2
                }
                into.luma[row * columns + column] = sum * (1f / SAMPLES_PER_CELL)
            }
        }
    }

    /** Half the summed difference of two histograms of the same picture size, as a share of the samples (0 … 1). */
    private fun difference(a: IntArray, b: IntArray): Float {
        var sum = 0
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum / (2f * columns * rows * SAMPLES_PER_CELL)
    }

    /** Mean absolute difference of the two pictures, each as (cell − mean) / spread, outside the black bars. */
    private fun structureDifference(a: FloatArray, b: FloatArray): Float {
        rowUsed.fill(false)
        columnUsed.fill(false)
        for (row in 0 until rows) {
            for (column in 0 until columns) {
                val i = row * columns + column
                if (a[i] >= BLACK || b[i] >= BLACK) {
                    rowUsed[row] = true
                    columnUsed[column] = true
                }
            }
        }
        // A mostly black picture has no bars to speak of: use all of it.
        if (rowUsed.count { it } < rows / 2 || columnUsed.count { it } < columns / 2) {
            rowUsed.fill(true)
            columnUsed.fill(true)
        }
        var n = 0
        var sumA = 0f
        var sumB = 0f
        var squareA = 0f
        var squareB = 0f
        for (row in 0 until rows) {
            if (!rowUsed[row]) continue
            for (column in 0 until columns) {
                if (!columnUsed[column]) continue
                val i = row * columns + column
                n++
                sumA += a[i]
                sumB += b[i]
                squareA += a[i] * a[i]
                squareB += b[i] * b[i]
            }
        }
        val meanA = sumA / n
        val meanB = sumB / n
        val scaleA = 1f / max(sqrt(max(squareA / n - meanA * meanA, 0f)), MIN_SPREAD)
        val scaleB = 1f / max(sqrt(max(squareB / n - meanB * meanB, 0f)), MIN_SPREAD)
        var sum = 0f
        for (row in 0 until rows) {
            if (!rowUsed[row]) continue
            for (column in 0 until columns) {
                if (!columnUsed[column]) continue
                val i = row * columns + column
                sum += abs((a[i] - meanA) * scaleA - (b[i] - meanB) * scaleB)
            }
        }
        return sum / n
    }

    companion object {
        /** Tuned offline (D102) on film and synthetic clips sampled at 3.5 and 6 Hz. */
        const val MIN_STRUCTURE = 0.85f
        const val MIN_HISTOGRAM = 0.8f
        const val CHROMA_WEIGHT = 3f
        const val JUMP = 1.4f

        private const val TUNED_WIDTH = 384f
        private const val CELL_PX = 4
        private const val SAMPLES_PER_CELL = 4
        private const val LUMA_BINS = 32
        private const val CHROMA_BINS = 8
        /** Cell brightness (lifted scale) under which a whole row or column in both pictures is a black bar. */
        private const val BLACK = 24f
        /** Floor of the spread (lifted scale), so noise in a flat picture is not blown up into structure. */
        private const val MIN_SPREAD = 6f
        private val LIFTED = IntArray(256) { (255f * sqrt(it / 255f) + 0.5f).toInt() }
    }
}

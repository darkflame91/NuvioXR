package com.nuvio.xr.runtime.depth

/** P3.5b ZD-3b buffer conversion, pure (JVM-tested in DepthPacerTest). */
object DepthTensor {
    private val UNIT = FloatArray(256) { it / 255f }

    /**
     * RGBA8 pixels ([width] × [height], row-major, 4 bytes each; alpha ignored) to the model input: planar NCHW RGB
     * floats in 0 … 1 (no mean / std, as ZipDepth expects) written into [out] (3 × width × height).
     */
    fun rgbaToPlanarRgb(rgba: ByteArray, width: Int, height: Int, out: FloatArray) {
        val n = width * height
        require(width > 0 && height > 0 && rgba.size >= n * 4 && out.size >= n * 3) { "bad tensor buffers" }
        for (i in 0 until n) {
            val p = i * 4
            out[i] = UNIT[rgba[p].toInt() and 0xFF]
            out[n + i] = UNIT[rgba[p + 1].toInt() and 0xFF]
            out[2 * n + i] = UNIT[rgba[p + 2].toInt() and 0xFF]
        }
    }

    /** BL52: [rgba] ([width] x [height]) scaled to [toWidth] x [toHeight] (bilinear), for a model with another input. */
    fun resizeRgba(rgba: ByteArray, width: Int, height: Int, toWidth: Int, toHeight: Int, out: ByteArray) {
        require(minOf(width, height, toWidth, toHeight) > 0 && rgba.size >= width * height * 4 && out.size >= toWidth * toHeight * 4) {
            "bad picture buffers"
        }
        for (y in 0 until toHeight) {
            val sy = ((y + 0.5f) * height / toHeight - 0.5f).coerceIn(0f, height - 1f)
            val y0 = sy.toInt()
            val y1 = minOf(y0 + 1, height - 1)
            val fy = sy - y0
            for (x in 0 until toWidth) {
                val sx = ((x + 0.5f) * width / toWidth - 0.5f).coerceIn(0f, width - 1f)
                val x0 = sx.toInt()
                val x1 = minOf(x0 + 1, width - 1)
                val fx = sx - x0
                for (c in 0 until 4) {
                    fun at(px: Int, py: Int) = (rgba[(py * width + px) * 4 + c].toInt() and 0xFF).toFloat()
                    val top = at(x0, y0) + (at(x1, y0) - at(x0, y0)) * fx
                    val bottom = at(x0, y1) + (at(x1, y1) - at(x0, y1)) * fx
                    out[(y * toWidth + x) * 4 + c] = (top + (bottom - top) * fy + 0.5f).toInt().toByte()
                }
            }
        }
    }
}

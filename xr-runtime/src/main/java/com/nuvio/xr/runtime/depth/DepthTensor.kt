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
}

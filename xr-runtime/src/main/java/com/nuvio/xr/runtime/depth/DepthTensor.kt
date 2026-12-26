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

    /** BL52 b: the same for the graphics chip's model: NHWC, i.e. R, G, B of one pixel after the other. */
    fun rgbaToInterleavedRgb(rgba: ByteArray, width: Int, height: Int, out: FloatArray) {
        require(width > 0 && height > 0 && rgba.size >= width * height * 4 && out.size >= width * height * 3) { "bad tensor buffers" }
        var o = 0
        for (p in 0 until width * height * 4 step 4) {
            out[o++] = UNIT[rgba[p].toInt() and 0xFF]
            out[o++] = UNIT[rgba[p + 1].toInt() and 0xFF]
            out[o++] = UNIT[rgba[p + 2].toInt() and 0xFF]
        }
    }

    /**
     * BL52 b: a map packed as (rows / 2) x (width / 2) x 4 (the 2x2 block's upper left, upper right, lower left, lower
     * right) to rows.
     */
    fun unpack2x2(packed: FloatArray, width: Int, height: Int, out: FloatArray) {
        require(width % 2 == 0 && height % 2 == 0 && packed.size >= width * height && out.size >= width * height) { "bad map buffers" }
        var i = 0
        for (y in 0 until height step 2) {
            val upper = y * width
            val lower = upper + width
            for (x in 0 until width step 2) {
                out[upper + x] = packed[i]
                out[upper + x + 1] = packed[i + 1]
                out[lower + x] = packed[i + 2]
                out[lower + x + 1] = packed[i + 3]
                i += 4
            }
        }
    }
}

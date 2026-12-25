package com.nuvio.tv.xr.audio

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sin

/**
 * The left ear's impulse response to each ambisonic component, one set per order; the right ear is its mirror image
 * ([SphericalHarmonics.isOdd]). Made by `xr-scripts/audio/make_sh_hrir.py`, which describes the file.
 */
internal class HeadFilters(val sampleRate: Int, val taps: Int, private val byOrder: List<Array<FloatArray>>) {
    fun ofOrder(order: Int): Array<FloatArray> = byOrder[order - 1]

    /** The same filters at another sample rate (band-limited interpolation). */
    fun at(rate: Int): HeadFilters {
        if (rate == sampleRate) return this
        val step = sampleRate.toDouble() / rate
        val cut = minOf(1.0, 1 / step)
        val length = ceil(taps / step).toInt()
        fun resample(h: FloatArray) = FloatArray(length) { n ->
            var sum = 0.0
            for (k in h.indices) sum += h[k] * sinc(cut * (n * step - k))
            (sum * cut * step).toFloat()
        }
        return HeadFilters(rate, length, byOrder.map { set -> Array(set.size) { resample(set[it]) } })
    }

    private fun sinc(x: Double) = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)

    companion object {
        const val ASSET = "audio/sh_hrir.bin"
        private const val MAGIC = 0x52494853  // "SHIR"

        fun read(stream: InputStream): HeadFilters {
            val data = DataInputStream(stream).use { it.readBytes() }
            val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            require(buffer.int == MAGIC && buffer.int == 1) { "not a filter file" }
            val rate = buffer.int
            val orders = buffer.int
            val taps = buffer.int
            require(orders == SphericalHarmonics.MAX_ORDER && taps in 16..4096 && rate in 8000..192000) { "bad filter file" }
            return HeadFilters(rate, taps, (1..orders).map { n ->
                Array((n + 1) * (n + 1)) { FloatArray(taps) { buffer.float } }
            })
        }
    }
}

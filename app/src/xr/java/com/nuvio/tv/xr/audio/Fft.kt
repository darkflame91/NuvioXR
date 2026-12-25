package com.nuvio.tv.xr.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Complex FFT of a fixed power-of-two [size], in place, without garbage. */
internal class Fft(val size: Int) {
    private val cosines = FloatArray(size / 2) { cos(2 * PI * it / size).toFloat() }
    private val sines = FloatArray(size / 2) { sin(2 * PI * it / size).toFloat() }
    private val reversed = IntArray(size)

    init {
        require(size >= 2 && size and (size - 1) == 0)
        val bits = Integer.numberOfTrailingZeros(size)
        for (i in 0 until size) reversed[i] = Integer.reverse(i) ushr (32 - bits)
    }

    fun forward(re: FloatArray, im: FloatArray) {
        for (i in 0 until size) {
            val j = reversed[i]
            if (j > i) {
                val a = re[i]; re[i] = re[j]; re[j] = a
                val b = im[i]; im[i] = im[j]; im[j] = b
            }
        }
        var half = 1
        while (half < size) {
            val step = size / (2 * half)
            var start = 0
            while (start < size) {
                var t = 0
                for (a in start until start + half) {
                    val c = cosines[t]
                    val s = sines[t]
                    val b = a + half
                    val xr = re[b] * c + im[b] * s
                    val xi = im[b] * c - re[b] * s
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    t += step
                }
                start += 2 * half
            }
            half *= 2
        }
    }

    /** The inverse times [size] (the caller scales). */
    fun inverse(re: FloatArray, im: FloatArray) = forward(im, re)
}

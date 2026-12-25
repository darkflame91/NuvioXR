package com.nuvio.tv.xr.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The real spherical harmonics up to order 3 as ambisonics uses them (AmbiX: ACN order, SN3D, no Condon-Shortley phase;
 * x front, y left, z up), and how a turn of the sound field mixes the components of each order.
 */
internal object SphericalHarmonics {
    const val MAX_ORDER = AmbisonicLayout.MAX_ORDER
    const val MAX_COMPONENTS = (MAX_ORDER + 1) * (MAX_ORDER + 1)

    private val r3 = sqrt(3f)
    private val r15 = sqrt(15f)
    private val r38 = sqrt(3f / 8f)
    private val r58 = sqrt(5f / 8f)

    /** All components of the unit direction ([x], [y], [z]) into `out[at...]`. */
    fun evaluate(x: Float, y: Float, z: Float, out: FloatArray, at: Int = 0) {
        out[at] = 1f
        out[at + 1] = y
        out[at + 2] = z
        out[at + 3] = x
        out[at + 4] = r3 * x * y
        out[at + 5] = r3 * y * z
        out[at + 6] = (3 * z * z - 1) / 2
        out[at + 7] = r3 * x * z
        out[at + 8] = r3 / 2 * (x * x - y * y)
        out[at + 9] = r58 * y * (3 * x * x - y * y)
        out[at + 10] = r15 * x * y * z
        out[at + 11] = r38 * y * (5 * z * z - 1)
        out[at + 12] = z * (5 * z * z - 3) / 2
        out[at + 13] = r38 * x * (5 * z * z - 1)
        out[at + 14] = r15 / 2 * z * (x * x - y * y)
        out[at + 15] = r58 * x * (x * x - 3 * y * y)
    }

    /** Whether component [acn] changes its sign when left and right change places (m < 0). */
    fun isOdd(acn: Int): Boolean {
        val n = sqrt(acn.toFloat()).toInt()
        return acn - n * (n + 1) < 0
    }
}

/**
 * The matrices that turn a sound field, one per order ([matrices]`[n]`, row by row, size 2n+1): exact, because a turned
 * harmonic is a mix of the harmonics of its order. Found by evaluating the harmonics in [POINTS] fixed directions and
 * their turned places. No garbage in [set].
 */
internal class FieldRotation {
    val matrices = Array(SphericalHarmonics.MAX_ORDER + 1) { n -> identity(2 * n + 1) }
    private val turned = Array(POINTS) { FloatArray(SphericalHarmonics.MAX_COMPONENTS) }

    /** [m]: 3x3, row by row, takes a direction of the field (x front, y left, z up) to where it is to be heard. */
    fun set(m: FloatArray, order: Int = SphericalHarmonics.MAX_ORDER) {
        for (p in 0 until POINTS) {
            val x = points[3 * p]
            val y = points[3 * p + 1]
            val z = points[3 * p + 2]
            SphericalHarmonics.evaluate(m[0] * x + m[1] * y + m[2] * z, m[3] * x + m[4] * y + m[5] * z,
                m[6] * x + m[7] * y + m[8] * z, turned[p])
        }
        for (n in 1..order) {
            val size = 2 * n + 1
            val out = matrices[n]
            val solve = inverse[n]
            for (row in 0 until size) for (col in 0 until size) {
                var sum = 0f
                for (p in 0 until POINTS) sum += turned[p][n * n + row] * solve[p * size + col]
                out[row * size + col] = sum
            }
        }
    }

    fun copyFrom(other: FieldRotation) {
        for (n in matrices.indices) other.matrices[n].copyInto(matrices[n])
    }

    companion object {
        private const val POINTS = 16

        private fun identity(size: Int) = FloatArray(size * size) { if (it % (size + 1) == 0) 1f else 0f }

        /** Evenly spread directions (Fibonacci lattice). */
        private val points = FloatArray(3 * POINTS).also {
            for (i in 0 until POINTS) {
                val z = 1 - (2 * i + 1) / POINTS.toDouble()
                val angle = PI * (1 + sqrt(5.0)) * (i + 0.5)
                it[3 * i] = (sqrt(1 - z * z) * cos(angle)).toFloat()
                it[3 * i + 1] = (sqrt(1 - z * z) * sin(angle)).toFloat()
                it[3 * i + 2] = z.toFloat()
            }
        }

        /** Per order: Yt (Y Yt)^-1 for the harmonics Y of [points], [POINTS] rows of 2n+1. */
        private val inverse = Array(SphericalHarmonics.MAX_ORDER + 1) { n ->
            val size = 2 * n + 1
            val y = Array(POINTS) { p ->
                FloatArray(SphericalHarmonics.MAX_COMPONENTS)
                    .also { SphericalHarmonics.evaluate(points[3 * p], points[3 * p + 1], points[3 * p + 2], it) }
                    .copyOfRange(n * n, n * n + size)
            }
            // [Y Yt | I] to [I | (Y Yt)^-1].
            val a = Array(size) { r ->
                DoubleArray(2 * size) { c -> if (c < size) y.sumOf { it[r].toDouble() * it[c] } else if (c - size == r) 1.0 else 0.0 }
            }
            for (i in 0 until size) {
                val pivot = a[i][i]  // positive definite: no exchange of rows needed
                for (c in a[i].indices) a[i][c] /= pivot
                for (r in 0 until size) if (r != i) {
                    val f = a[r][i]
                    for (c in a[r].indices) a[r][c] -= f * a[i][c]
                }
            }
            FloatArray(POINTS * size) { i ->
                (0 until size).sumOf { y[i / size][it] * a[it][size + i % size] }.toFloat()
            }
        }
    }
}

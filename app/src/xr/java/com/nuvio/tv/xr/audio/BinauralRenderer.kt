package com.nuvio.tv.xr.audio

import kotlin.math.abs

/**
 * P5.4: a sound field to two ears. Per piece of up to [maxFrames] frames: the field is turned (the matrices move in a
 * straight line from the last piece's to this one's, so nothing clicks), each component is convolved with its filter
 * (overlap-add in the frequency domain, two components per FFT), and the stereo that belongs to the head is added.
 *
 * As many frames come out as went in, without a delay beyond the filters' own millisecond. The left and right ear need
 * only one convolution per component: the even ones add to both, the odd ones to the left and off the right.
 * One thread; no garbage after the constructor.
 */
internal class BinauralRenderer(val layout: AmbisonicLayout, val sampleRate: Int, filters: HeadFilters) {
    private val components = layout.components.size
    private val order = layout.order
    private val responses = filters.at(sampleRate)
    private val fft: Fft
    val maxFrames: Int

    init {
        var size = 256
        while (size < 2 * responses.taps) size *= 2
        fft = Fft(size)
        maxFrames = size / 2
    }

    private val bins = fft.size / 2 + 1
    private val filterRe = Array(components) { FloatArray(fft.size) }
    private val filterIm = Array(components) { FloatArray(fft.size) }
    private val odd = BooleanArray(components) { SphericalHarmonics.isOdd(it) }

    /** The input of the next [render]: the components in ACN order, and left and right of the head's stereo. */
    val field = Array(components) { FloatArray(maxFrames) }
    val stereo = Array(layout.stereo.size) { FloatArray(maxFrames) }

    private val turned = Array(components + components % 2) { FloatArray(maxFrames) }
    private var last = FieldRotation()
    private var next = FieldRotation()
    private var started = false

    private val re = FloatArray(fft.size)
    private val im = FloatArray(fft.size)
    private val evenRe = FloatArray(bins)
    private val evenIm = FloatArray(bins)
    private val oddRe = FloatArray(bins)
    private val oddIm = FloatArray(bins)
    private val tailLeft = FloatArray(fft.size)
    private val tailRight = FloatArray(fft.size)
    private var gain = 1f

    init {
        val ears = responses.ofOrder(order)
        for (c in 0 until components) {
            ears[c].copyInto(filterRe[c])
            fft.forward(filterRe[c], filterIm[c])
            for (k in 0 until fft.size) {  // the scale of the inverse FFT is in here
                filterRe[c][k] /= fft.size
                filterIm[c][k] /= fft.size
            }
        }
    }

    /** Forgets the sound before a seek. */
    fun reset() {
        started = false
        gain = 1f
        tailLeft.fill(0f)
        tailRight.fill(0f)
    }

    /** Turns [frames] frames of [field] and [stereo] into `out[0, 2 * frames)`; [turn]: [FieldRotation.set] at their end. */
    fun render(frames: Int, turn: FloatArray, out: FloatArray) {
        require(frames in 1..maxFrames)
        val swap = last
        last = next
        next = swap
        next.set(turn, order)
        if (!started) last.copyFrom(next)
        started = true
        for (n in 0..order) turnOrder(n, frames)
        convolve(frames)
        mix(frames, out)
    }

    private fun turnOrder(n: Int, frames: Int) {
        val first = n * n
        if (n == 0) {
            field[0].copyInto(turned[0], 0, 0, frames)
            return
        }
        val size = 2 * n + 1
        val from = last.matrices[n]
        val to = next.matrices[n]
        for (row in 0 until size) {
            val target = turned[first + row]
            target.fill(0f, 0, frames)
            for (col in 0 until size) {
                val source = field[first + col]
                var factor = from[row * size + col]
                val step = (to[row * size + col] - factor) / frames
                for (i in 0 until frames) {
                    factor += step
                    target[i] += factor * source[i]
                }
            }
        }
    }

    private fun convolve(frames: Int) {
        evenRe.fill(0f)
        evenIm.fill(0f)
        oddRe.fill(0f)
        oddIm.fill(0f)
        val mask = fft.size - 1
        for (pair in 0 until (components + 1) / 2) {  // not `step 2`: that makes an object each time
            val a = 2 * pair
            val b = a + 1
            turned[a].copyInto(re, 0, 0, frames)
            re.fill(0f, frames, fft.size)
            if (b < components) turned[b].copyInto(im, 0, 0, frames) else im.fill(0f, 0, frames)
            im.fill(0f, frames, fft.size)
            fft.forward(re, im)
            // Two real signals in one transform: a is the part symmetric about 0, b the rest.
            val aSumRe = if (odd[a]) oddRe else evenRe
            val aSumIm = if (odd[a]) oddIm else evenIm
            val aRe = filterRe[a]
            val aIm = filterIm[a]
            for (k in 0 until bins) {
                val m = (fft.size - k) and mask
                val xr = (re[k] + re[m]) / 2
                val xi = (im[k] - im[m]) / 2
                aSumRe[k] += xr * aRe[k] - xi * aIm[k]
                aSumIm[k] += xr * aIm[k] + xi * aRe[k]
            }
            if (b >= components) continue
            val bSumRe = if (odd[b]) oddRe else evenRe
            val bSumIm = if (odd[b]) oddIm else evenIm
            val bRe = filterRe[b]
            val bIm = filterIm[b]
            for (k in 0 until bins) {
                val m = (fft.size - k) and mask
                val xr = (im[k] + im[m]) / 2
                val xi = (re[m] - re[k]) / 2
                bSumRe[k] += xr * bRe[k] - xi * bIm[k]
                bSumIm[k] += xr * bIm[k] + xi * bRe[k]
            }
        }
        // Both ears in one inverse transform: left + i * right.
        for (k in 0 until bins) {
            val lr = evenRe[k] + oddRe[k]
            val li = evenIm[k] + oddIm[k]
            val rr = evenRe[k] - oddRe[k]
            val ri = evenIm[k] - oddIm[k]
            re[k] = lr - ri
            im[k] = li + rr
            if (k != 0 && k != fft.size / 2) {
                re[fft.size - k] = lr + ri
                im[fft.size - k] = rr - li
            }
        }
        fft.inverse(re, im)
    }

    private fun mix(frames: Int, out: FloatArray) {
        var peak = 0f
        for (i in 0 until frames) {
            var left = re[i] + tailLeft[i]
            var right = im[i] + tailRight[i]
            if (stereo.size == 2) {
                left += stereo[0][i]
                right += stereo[1][i]
            }
            out[2 * i] = left
            out[2 * i + 1] = right
            peak = maxOf(peak, abs(left), abs(right))
        }
        val rest = fft.size - frames
        for (i in 0 until rest) {
            tailLeft[i] = re[frames + i] + tailLeft[frames + i]
            tailRight[i] = im[frames + i] + tailRight[frames + i]
        }
        tailLeft.fill(0f, rest, fft.size)
        tailRight.fill(0f, rest, fft.size)
        limit(frames, peak, out)
    }

    /** Loud passages of many components can pass full scale: turned down at once, up again within about a second. */
    private fun limit(frames: Int, peak: Float, out: FloatArray) {
        val released = minOf(1f, gain + frames.toFloat() / sampleRate)
        val target = if (peak * released > CEILING) CEILING / peak else released
        if (gain == 1f && target == 1f) return
        val ramp = if (target < gain) minOf(frames, ATTACK_FRAMES) else frames
        val step = (target - gain) / ramp
        for (i in 0 until frames) {
            val g = if (i < ramp) gain + step * (i + 1) else target
            out[2 * i] = (out[2 * i] * g).coerceIn(-1f, 1f)
            out[2 * i + 1] = (out[2 * i + 1] * g).coerceIn(-1f, 1f)
        }
        gain = target
    }

    private companion object {
        const val CEILING = 0.98f
        const val ATTACK_FRAMES = 32
    }
}

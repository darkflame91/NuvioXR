package com.nuvio.xr.bitstream

/**
 * NAL unit payload <-> RBSP (H.265 §7.3.1.1 / §7.4.2, H.264 §7.3.1): emulation_prevention_three_byte removal and
 * insertion. Works on the whole NAL unit including its header bytes (the header can never contain 0x000003).
 */
object Rbsp {
    /** Removes every emulation_prevention_three_byte (the 0x03 of each 0x00 0x00 0x03) from [nal]`[from, to)`. */
    fun unescape(nal: ByteArray, from: Int = 0, to: Int = nal.size): ByteArray {
        val out = ByteArray(to - from)
        var n = 0
        var copied = from // nal[from, copied) is in out
        var i = nextZeroPair(nal, from, to)
        while (i >= 0) {
            // nal[i], nal[i + 1] are zero. Any 0x03 after them is an emulation_prevention_three_byte; the next byte must
            // be 0x00..0x03 (or the NAL ends).
            var j = i + 2
            while (j < to && nal[j].toInt() == 0) j++
            if (j < to && nal[j].toInt() == 0x03) {
                System.arraycopy(nal, copied, out, n, j - copied)
                n += j - copied
                copied = j + 1
            }
            i = nextZeroPair(nal, minOf(j + 1, to), to)
        }
        System.arraycopy(nal, copied, out, n, to - copied)
        n += to - copied
        return if (n == out.size) out else out.copyOf(n)
    }

    /** Index of the next 0x00 0x00 in [b]`[from, to)`, or -1. */
    private fun nextZeroPair(b: ByteArray, from: Int, to: Int): Int {
        var i = from + 1
        while (i < to) {
            // Two bytes at a time: a pair must have a zero at i or at i + 1.
            if (b[i].toInt() == 0) {
                if (b[i - 1].toInt() == 0) return i - 1
                i++
            } else {
                i += 2
            }
        }
        return -1
    }

    /**
     * Inserts emulation_prevention_three_byte where needed: after every 0x00 0x00 that is followed by 0x00..0x03, and
     * after a final 0x00 0x00 (cabac_zero_words at the end of a slice NAL unit, §7.4.2).
     */
    fun escape(rbsp: ByteArray, from: Int = 0, to: Int = rbsp.size): ByteArray = escape(EMPTY, rbsp, from, to)

    /** [prefix] (a NAL unit header, copied as it is) followed by [escape] of [rbsp]`[from, to)`, in one array. */
    fun escape(prefix: ByteArray, rbsp: ByteArray, from: Int = 0, to: Int = rbsp.size): ByteArray {
        // Growth is rare: real slice data has far fewer than one emulation prevention byte in 256.
        var out = ByteArray(prefix.size + (to - from) + (to - from) / 256 + 8)
        System.arraycopy(prefix, 0, out, 0, prefix.size)
        var n = prefix.size
        var copied = from
        var i = nextZeroPair(rbsp, from, to)
        while (i >= 0) {
            val next = i + 2
            if (next < to && (rbsp[next].toInt() and 0xFF) > 0x03) {
                i = nextZeroPair(rbsp, next + 1, to)
                continue
            }
            // 0x00 0x00 followed by 0x00..0x03 or by the end: a 0x03 goes between; the zero count starts again.
            val chunk = next - copied
            if (n + chunk + 1 + (to - next) > out.size) out = out.copyOf(maxOf(out.size + out.size / 4, n + chunk + 1 + (to - next) + 64))
            System.arraycopy(rbsp, copied, out, n, chunk)
            n += chunk
            out[n++] = 0x03
            copied = next
            i = nextZeroPair(rbsp, next, to)
        }
        val tail = to - copied
        if (n + tail > out.size) out = out.copyOf(n + tail)
        System.arraycopy(rbsp, copied, out, n, tail)
        n += tail
        return if (n == out.size) out else out.copyOf(n)
    }

    private val EMPTY = ByteArray(0)

    /** Number of emulation prevention bytes in [nal]`[from, to)` (what [unescape] removes). */
    fun countEmulationPreventionBytes(nal: ByteArray, from: Int = 0, to: Int = nal.size): Int =
        (to - from) - unescape(nal, from, to).size
}

/** Splitting and joining NAL unit streams: Annex B byte streams and length-prefixed (MP4 / hvcC / lhvC) samples. */
object NalFraming {
    /**
     * Splits an Annex B byte stream into NAL units (without start codes). Leading zero bytes, zero_byte and
     * trailing_zero_8bits are dropped; a NAL unit never ends in 0x00, so stripping trailing zeros is lossless.
     * Only the first [size] bytes of [stream] are read (a reused buffer may be longer than its content).
     */
    fun splitAnnexB(stream: ByteArray, size: Int = stream.size): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var start = findStartCode(stream, 0, size)
        if (start < 0) return out
        var payload = start + 3
        while (payload <= size) {
            val next = findStartCode(stream, payload, size)
            var end = if (next < 0) size else next
            while (end > payload && stream[end - 1].toInt() == 0) end--
            if (end > payload) out += stream.copyOfRange(payload, end)
            if (next < 0) break
            start = next
            payload = start + 3
        }
        return out
    }

    /** Index of the next 0x00 0x00 0x01 at or after [from], or -1. */
    private fun findStartCode(b: ByteArray, from: Int, size: Int): Int {
        var i = from
        while (i + 2 < size) {
            if ((b[i + 2].toInt() and 0xFF) > 1) {
                i += 3
                continue
            }
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) return i
            i++
        }
        return -1
    }

    /** Joins NAL units into an Annex B stream with 4-byte start codes (0x00000001). */
    fun joinAnnexB(nals: List<ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream(nals.sumOf { it.size + 4 })
        for (n in nals) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(n)
        }
        return out.toByteArray()
    }

    /**
     * Splits a length-prefixed sample (ISO/IEC 14496-15: each NAL unit preceded by its size in [lengthSize] bytes,
     * big endian; lengthSize = lengthSizeMinusOne + 1 from hvcC / lhvC / avcC).
     */
    fun splitLengthPrefixed(sample: ByteArray, lengthSize: Int, from: Int = 0, to: Int = sample.size): List<ByteArray> {
        require(lengthSize in setOf(1, 2, 4)) { "lengthSize $lengthSize" }
        val out = ArrayList<ByteArray>()
        var p = from
        while (p < to) {
            if (p + lengthSize > to) malformed("truncated NAL length at offset $p")
            var len = 0L
            for (k in 0 until lengthSize) len = (len shl 8) or (sample[p + k].toLong() and 0xFF)
            p += lengthSize
            if (len > to - p) malformed("NAL length $len past the end of the sample at offset $p")
            out += sample.copyOfRange(p, p + len.toInt())
            p += len.toInt()
        }
        return out
    }

    /** Joins NAL units into one length-prefixed sample. */
    fun joinLengthPrefixed(nals: List<ByteArray>, lengthSize: Int): ByteArray {
        require(lengthSize in setOf(1, 2, 4)) { "lengthSize $lengthSize" }
        val out = java.io.ByteArrayOutputStream(nals.sumOf { it.size + lengthSize })
        for (n in nals) {
            require(lengthSize == 4 || n.size < (1 shl (8 * lengthSize))) { "NAL of ${n.size} bytes for lengthSize $lengthSize" }
            for (k in lengthSize - 1 downTo 0) out.write((n.size ushr (8 * k)) and 0xFF)
            out.write(n)
        }
        return out.toByteArray()
    }
}

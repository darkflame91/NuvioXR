package com.nuvio.xr.bitstream

/** Malformed input: the bits do not follow the syntax (overrun, bad exp-Golomb code, trailing-bit mismatch). */
class BitstreamException(message: String) : RuntimeException(message)

/** Valid syntax this library does not handle (yet); callers fall back (for MV-HEVC: play the base view in 2D). */
class UnsupportedBitstreamException(message: String) : RuntimeException(message)

internal fun malformed(message: String): Nothing = throw BitstreamException(message)
internal fun unsupported(message: String): Nothing = throw UnsupportedBitstreamException(message)

/** Result of a top-level parse: the value, or why it could not be parsed. Parsers never return a half-parsed value. */
sealed interface ParseResult<out T> {
    data class Ok<out T>(val value: T) : ParseResult<T>
    /** Well-formed as far as read, but uses syntax this library does not support. */
    data class Unsupported(val reason: String) : ParseResult<Nothing>
    /** The bits violate the syntax. */
    data class Malformed(val reason: String) : ParseResult<Nothing>

    fun getOrNull(): T? = (this as? Ok<T>)?.value

    fun getOrThrow(): T = when (this) {
        is Ok -> value
        is Unsupported -> throw UnsupportedBitstreamException(reason)
        is Malformed -> throw BitstreamException(reason)
    }

    companion object {
        inline fun <T> catching(block: () -> T): ParseResult<T> = try {
            Ok(block())
        } catch (e: UnsupportedBitstreamException) {
            Unsupported(e.message ?: "unsupported")
        } catch (e: BitstreamException) {
            Malformed(e.message ?: "malformed")
        } catch (e: RuntimeException) {
            // A value no check foresaw. Callers know how to go on without this structure, not without a result.
            Malformed("internal check failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}

/** Ceil(Log2(x)) as used for u(v) lengths in H.265 (0 for x <= 1). */
fun ceilLog2(x: Int): Int {
    var n = 0
    while ((1L shl n) < x) n++
    return n
}

/** An immutable sequence of [bitLength] bits, MSB first. Used to carry syntax this library copies verbatim. */
class BitString(bytes: ByteArray, val bitLength: Int) {
    private val data: ByteArray = bytes.copyOf((bitLength + 7) / 8).also { b ->
        // Zero the unused low bits of the last byte so equality is by content.
        val rem = bitLength % 8
        if (rem != 0) b[b.size - 1] = (b[b.size - 1].toInt() and (0xFF shl (8 - rem))).toByte()
    }

    fun bytes(): ByteArray = data.copyOf()
    fun reader(): BitReader = BitReader(data, bitLength = bitLength)
    fun bit(index: Int): Int = (data[index ushr 3].toInt() ushr (7 - (index and 7))) and 1

    override fun equals(other: Any?): Boolean =
        other is BitString && other.bitLength == bitLength && other.data.contentEquals(data)

    override fun hashCode(): Int = 31 * bitLength + data.contentHashCode()
    override fun toString(): String =
        if (bitLength <= 64) "BitString(" + (0 until bitLength).joinToString("") { bit(it).toString() } + ")"
        else "BitString($bitLength bits)"

    companion object {
        val EMPTY = BitString(ByteArray(0), 0)
    }
}

/**
 * Reads bits MSB first from [data] (an RBSP, i.e. emulation prevention already removed; see [Rbsp]).
 * Implements the H.265 §7.2 / H.264 §7.2 reading functions: u(n), ue(v), se(v), byte_aligned(), more_rbsp_data().
 */
class BitReader(private val data: ByteArray, startBit: Int = 0, bitLength: Int = data.size * 8) {
    private val end: Int = bitLength
    /** Current position in bits from the start of [data]. */
    var position: Int = startBit
        private set

    init {
        require(bitLength in 0..data.size * 8) { "bitLength $bitLength out of range" }
        require(startBit in 0..bitLength) { "startBit $startBit out of range" }
    }

    val bitsLeft: Int get() = end - position
    val byteAligned: Boolean get() = position % 8 == 0
    val bitEnd: Int get() = end

    fun seek(bitPosition: Int) {
        require(bitPosition in 0..end) { "seek $bitPosition out of range" }
        position = bitPosition
    }

    fun skip(bits: Int) {
        if (bits < 0 || bits > bitsLeft) malformed("skip of $bits bits past the end (left $bitsLeft)")
        position += bits
    }

    fun readBit(): Int {
        if (position >= end) malformed("read past the end at bit $position")
        val b = (data[position ushr 3].toInt() ushr (7 - (position and 7))) and 1
        position++
        return b
    }

    fun readFlag(): Boolean = readBit() == 1

    /** u(n) for n in 0..64 as an unsigned value (n = 64 wraps into the sign bit). */
    fun readBitsLong(n: Int): Long {
        require(n in 0..64) { "u($n)" }
        if (n > bitsLeft) malformed("u($n) past the end at bit $position (left $bitsLeft)")
        var v = 0L
        var left = n
        while (left > 0) {
            val bitInByte = position and 7
            val take = minOf(8 - bitInByte, left)
            val byte = data[position ushr 3].toInt() and 0xFF
            val chunk = (byte ushr (8 - bitInByte - take)) and ((1 shl take) - 1)
            v = (v shl take) or chunk.toLong()
            position += take
            left -= take
        }
        return v
    }

    /** u(n) for n in 0..31. */
    fun readBits(n: Int): Int {
        require(n in 0..31) { "readBits($n): use readBitsLong for n > 31" }
        return readBitsLong(n).toInt()
    }

    /** ue(v), up to 2^32 - 2 (32 leading zeros or more is malformed). */
    fun readUeLong(): Long {
        var zeros = 0
        while (readBit() == 0) {
            zeros++
            if (zeros > 31) malformed("ue(v) with more than 31 leading zeros at bit $position")
        }
        return (1L shl zeros) - 1 + readBitsLong(zeros)
    }

    /** ue(v) that must fit an Int. */
    fun readUe(): Int {
        val v = readUeLong()
        if (v > Int.MAX_VALUE) malformed("ue(v) value $v too large")
        return v.toInt()
    }

    /** se(v): k = ue; (-1)^(k+1) * Ceil(k / 2). */
    fun readSe(): Int {
        val k = readUeLong()
        val mag = (k + 1) / 2
        val v = if (k % 2 == 1L) mag else -mag
        if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) malformed("se(v) value $v out of range")
        return v.toInt()
    }

    fun readBitString(n: Int): BitString {
        if (n > bitsLeft) malformed("$n raw bits past the end (left $bitsLeft)")
        val w = BitWriter()
        var left = n
        while (left > 0) {
            val take = minOf(left, 32)
            w.writeBits(readBitsLong(take), take)
            left -= take
        }
        return w.toBitString()
    }

    /** The bits from [fromBit] to the current position (does not move the position). */
    fun bitsSince(fromBit: Int): BitString {
        val here = position
        seek(fromBit)
        val s = readBitString(here - fromBit)
        check(position == here)
        return s
    }

    /** Bit index of the rbsp_stop_one_bit: the last 1 bit of the data, or -1 if there is none. */
    fun stopBitPosition(): Int {
        var i = end - 1
        while (i >= 0) {
            if ((data[i ushr 3].toInt() ushr (7 - (i and 7))) and 1 == 1) return i
            i--
        }
        return -1
    }

    /** more_rbsp_data(): true when there is data before the rbsp_stop_one_bit. */
    fun moreRbspData(): Boolean {
        val stop = stopBitPosition()
        return stop >= 0 && position < stop
    }

    /**
     * Reads rbsp_trailing_bits() and checks that nothing but zero bytes follows them (strict: a parse that ends early is
     * malformed). Zero bytes are tolerated: they are Annex B trailing_zero_8bits that some muxers leave inside a NAL unit
     * of an hvcC / lhvC record.
     */
    fun readRbspTrailingBits() {
        if (readBit() != 1) malformed("rbsp_stop_one_bit is 0 at bit ${position - 1}")
        while (!byteAligned) if (readBit() != 0) malformed("rbsp_alignment_zero_bit is 1 at bit ${position - 1}")
        val from = position ushr 3
        val to = end ushr 3
        if ((from until to).any { data[it].toInt() != 0 }) {
            val tail = (from until minOf(to, from + 8)).joinToString(" ") { "%02x".format(data[it].toInt() and 0xFF) }
            malformed("${to - from} bytes after rbsp_trailing_bits() ($tail)")
        }
        position = end
    }

    /**
     * [readRbspTrailingBits] for HEVC parameter sets: data after a complete parse is skipped, as decoders do, and
     * described in the result (null when the end was clean). Real files have parameter sets with one more 0x80 byte
     * after rbsp_trailing_bits(). A wrong parse is still caught later: slice headers must end in byte_alignment(), and
     * the views' SPS fields are compared.
     */
    fun skipRbspTrailingBits(): String? = try {
        readRbspTrailingBits()
        null
    } catch (e: BitstreamException) {
        position = end
        e.message
    }
}

/** Writes bits MSB first; the inverse of [BitReader]. */
class BitWriter(initialCapacity: Int = 64) {
    private var buf = ByteArray(maxOf(1, initialCapacity))
    /** Number of bits written. */
    var bitLength: Int = 0
        private set

    val byteAligned: Boolean get() = bitLength % 8 == 0

    private fun ensure(bits: Int) {
        val needBytes = (bitLength + bits + 7) / 8
        if (needBytes > buf.size) buf = buf.copyOf(maxOf(needBytes, buf.size * 2))
    }

    fun writeBit(bit: Int) {
        ensure(1)
        if (bit and 1 == 1) {
            val i = bitLength ushr 3
            buf[i] = (buf[i].toInt() or (0x80 ushr (bitLength and 7))).toByte()
        }
        bitLength++
    }

    fun writeFlag(flag: Boolean) = writeBit(if (flag) 1 else 0)

    /** u(n) for n in 0..64; [value] must fit in n bits (unsigned). */
    fun writeBits(value: Long, n: Int) {
        require(n in 0..64) { "u($n)" }
        require(n == 64 || (value ushr n) == 0L) { "value $value does not fit in $n bits" }
        ensure(n)
        for (i in n - 1 downTo 0) {
            if ((value ushr i) and 1L == 1L) {
                val idx = bitLength ushr 3
                buf[idx] = (buf[idx].toInt() or (0x80 ushr (bitLength and 7))).toByte()
            }
            bitLength++
        }
    }

    fun writeBits(value: Int, n: Int) {
        require(value >= 0) { "negative value $value for u($n)" }
        writeBits(value.toLong(), n)
    }

    fun writeUe(value: Long) {
        require(value in 0..0xFFFFFFFEL) { "ue(v) value $value out of range" }
        val v1 = value + 1
        val len = 63 - java.lang.Long.numberOfLeadingZeros(v1) // floor(log2(v1))
        writeBits(0L, len)
        writeBits(v1, len + 1)
    }

    fun writeUe(value: Int) = writeUe(value.toLong())

    fun writeSe(value: Int) {
        val k = if (value > 0) 2L * value - 1 else -2L * value
        writeUe(k)
    }

    fun writeBitString(bits: BitString) {
        val r = bits.reader()
        var left = bits.bitLength
        while (left > 0) {
            val take = minOf(left, 32)
            writeBits(r.readBitsLong(take), take)
            left -= take
        }
    }

    fun writeBytes(bytes: ByteArray, from: Int = 0, to: Int = bytes.size) {
        if (byteAligned) {
            ensure((to - from) * 8)
            System.arraycopy(bytes, from, buf, bitLength ushr 3, to - from)
            bitLength += (to - from) * 8
        } else {
            for (i in from until to) writeBits((bytes[i].toInt() and 0xFF).toLong(), 8)
        }
    }

    /** rbsp_trailing_bits(): a 1 bit, then 0 bits to the byte boundary. */
    fun writeRbspTrailingBits() {
        writeBit(1)
        while (!byteAligned) writeBit(0)
    }

    fun toByteArray(): ByteArray = buf.copyOf((bitLength + 7) / 8)
    fun toBitString(): BitString = BitString(buf, bitLength)
}

package com.nuvio.xr.bitstream

/**
 * One syntax description, two directions. Every syntax structure in this library is written once as a function over
 * a [SyntaxIo]: `field = io.ue(field)`. Reading ([SyntaxReader]) ignores the passed value and returns the parsed one;
 * writing ([SyntaxWriter]) writes the passed value and returns it. Because parse and serialize share the same code
 * (same conditions, same bit widths), parse -> write gives the identical bits for unmodified syntax, and a changed
 * field is written with the conditions of the (possibly changed) context.
 */
abstract class SyntaxIo {
    abstract val reading: Boolean
    abstract val position: Int

    /** u(n), n in 0..64. */
    abstract fun bits(n: Int, value: Long): Long
    abstract fun ueLong(value: Long): Long
    abstract fun se(value: Int): Int
    /** Bits copied verbatim; when reading, [skip] advances the reader over the structure (it may decode it). */
    abstract fun raw(value: BitString?, skip: (BitReader) -> Unit): BitString
    /** All bits up to (not including) the rbsp_stop_one_bit: `while (more_rbsp_data()) x_extension_data_flag`. */
    abstract fun rawToRbspEnd(value: BitString?): BitString
    abstract fun rbspTrailingBits()
    /** H.265 byte_alignment(): alignment_bit_equal_to_one, then zero bits to the byte boundary. */
    abstract fun byteAlignment()
    abstract val byteAligned: Boolean
    /** What is left to read; no limit when writing. */
    abstract val bitsLeft: Int

    fun u(n: Int, value: Int): Int {
        require(n in 0..31) { "u($n): use bits() for n > 31" }
        return bits(n, value.toLong()).toInt()
    }

    fun flag(value: Boolean): Boolean = bits(1, if (value) 1L else 0L) != 0L

    fun ue(value: Int): Int {
        val v = ueLong(value.toLong())
        if (v > Int.MAX_VALUE) malformed("ue(v) value $v too large")
        return v.toInt()
    }

    /** A list of [n] elements, each through [element] (index, current value or default when reading). */
    inline fun <T> list(value: List<T>?, n: Int, default: T, element: (Int, T) -> T): List<T> {
        if (!reading) require(value != null && value.size >= n) { "list of ${value?.size} elements, syntax needs $n" }
        return List(n) { i -> element(i, if (reading) default else value!![i]) }
    }
}

class SyntaxReader(val reader: BitReader, private val lenientTail: Boolean = false) : SyntaxIo() {
    /** With lenientTail: what followed the syntax instead of a clean rbsp_trailing_bits(), or null. */
    var tailNote: String? = null
        private set

    override val reading get() = true
    override val position get() = reader.position
    override val byteAligned get() = reader.byteAligned
    override val bitsLeft get() = reader.bitsLeft
    override fun bits(n: Int, value: Long) = reader.readBitsLong(n)
    override fun ueLong(value: Long) = reader.readUeLong()
    override fun se(value: Int) = reader.readSe()
    override fun raw(value: BitString?, skip: (BitReader) -> Unit): BitString {
        val start = reader.position
        skip(reader)
        return reader.bitsSince(start)
    }

    override fun rawToRbspEnd(value: BitString?): BitString {
        val stop = reader.stopBitPosition()
        if (stop < reader.position) malformed("no rbsp_stop_one_bit after bit ${reader.position}")
        return reader.readBitString(stop - reader.position)
    }

    override fun rbspTrailingBits() {
        if (lenientTail) tailNote = reader.skipRbspTrailingBits() else reader.readRbspTrailingBits()
    }

    override fun byteAlignment() {
        if (reader.readBit() != 1) malformed("alignment_bit_equal_to_one is 0 at bit ${reader.position - 1}")
        while (!reader.byteAligned) if (reader.readBit() != 0) malformed("alignment_bit_equal_to_zero is 1 at bit ${reader.position - 1}")
    }
}

class SyntaxWriter(val writer: BitWriter = BitWriter()) : SyntaxIo() {
    override val reading get() = false
    override val position get() = writer.bitLength
    override val byteAligned get() = writer.byteAligned
    override val bitsLeft get() = Int.MAX_VALUE
    override fun bits(n: Int, value: Long): Long {
        writer.writeBits(value, n)
        return value
    }

    override fun ueLong(value: Long): Long {
        writer.writeUe(value)
        return value
    }

    override fun se(value: Int): Int {
        writer.writeSe(value)
        return value
    }

    override fun raw(value: BitString?, skip: (BitReader) -> Unit): BitString {
        requireNotNull(value) { "raw syntax value missing" }
        writer.writeBitString(value)
        return value
    }

    override fun rawToRbspEnd(value: BitString?): BitString = raw(value) {}
    override fun rbspTrailingBits() = writer.writeRbspTrailingBits()
    override fun byteAlignment() {
        writer.writeBit(1)
        while (!writer.byteAligned) writer.writeBit(0)
    }
}

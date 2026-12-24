package com.nuvio.xr.bitstream.h264

import com.nuvio.xr.bitstream.Rbsp

/** Builds the SEI with a 3D Blu-ray's subtitle depth values (P4.5h). */
object TestOffsets {
    const val NONE = 0x80
    private val UUID = "17ee8c60f84d11d98cd60800200c9a66".chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** [values]: a byte per picture for each sequence. [nesting]: the header of the MVC nesting SEI; null = not nested. */
    fun nal(
        values: List<List<Int>>, pts: Long = 0, rate: Int = 1, name: String = "OFMD",
        nesting: ByteArray? = byteArrayOf(0x40), before: ByteArray = ByteArray(0)
    ): ByteArray {
        val frames = values.firstOrNull()?.size ?: 0
        val user = UUID + name.toByteArray() + byteArrayOf(
            (0x80 or rate).toByte(), (pts shr 30).toByte(), (0x80 or ((pts shr 23).toInt() and 0x7F)).toByte(), (pts shr 15).toByte(),
            (0x80 or ((pts shr 8).toInt() and 0x7F)).toByte(), pts.toByte(), (0x80 or values.size).toByte(), frames.toByte(), 0x80.toByte(), 0
        ) + values.flatten().map(Int::toByte).toByteArray()
        val message = message(5, user)
        val payload = before + if (nesting == null) message else message(37, nesting + message)
        return Rbsp.escape(byteArrayOf(6), payload + 0x80.toByte())
    }

    fun message(type: Int, data: ByteArray): ByteArray =
        byteArrayOf(type.toByte()) + ByteArray(data.size / 255) { -1 } + (data.size % 255).toByte() + data
}

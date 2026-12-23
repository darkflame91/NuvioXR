package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.extractor.DefaultExtractorInput
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Synthetic `stri` boxes; no media files needed. */
class MvHevcStriPatchTest {
    private fun stri(flags: Int, version: Int = 0) =
        byteArrayOf(0, 0, 0, 13, 's'.code.toByte(), 't'.code.toByte(), 'r'.code.toByte(), 'i'.code.toByte(), version.toByte(), 0, 0, 0, flags.toByte())

    private fun wrapped(vararg parts: ByteArray) = byteArrayOf(1, 2, 3) + parts.fold(ByteArray(0)) { a, b -> a + b } + byteArrayOf(9, 9)

    @Test
    fun missingEyeBitsAreSet() {
        for (flags in intArrayOf(0x00, 0x01, 0x02)) {
            val data = wrapped(stri(flags))
            assertEquals(1, MvHevcStriPatch.patch(data, 0, data.size))
            assertContentEquals(wrapped(stri(0x03)), data)
        }
    }

    @Test
    fun reversedBitIsClearedAndOtherBitsKept() {
        val data = wrapped(stri(0x0B))
        assertEquals(1, MvHevcStriPatch.patch(data, 0, data.size))
        assertContentEquals(wrapped(stri(0x03)), data)
        val extra = wrapped(stri(0x04))
        MvHevcStriPatch.patch(extra, 0, extra.size)
        assertContentEquals(wrapped(stri(0x07)), extra)
    }

    /** BL28: the patch clears the reversed bit for the parser but says that it was set. */
    @Test
    fun reversedFlagIsReportedAndSwapsTheBaseEye() {
        fun reversed(data: ByteArray): Boolean {
            var seen = false
            MvHevcStriPatch.patch(data, 0, data.size) { seen = true }
            return seen
        }
        for ((data, expected) in listOf(
            wrapped(stri(0x0B)) to true,
            wrapped(stri(0x08)) to true,
            wrapped(stri(0x03)) to false,
            wrapped(stri(0x01)) to false,
            wrapped(ByteArray(20)) to false,  // no stri box
        )) {
            val flag = reversed(data)
            assertEquals(expected, flag)
            assertEquals(!expected, MvStereoInfo.resolveBaseIsLeft(null, Format.NO_VALUE, flag))
        }
        // The bitstream's own signalling still wins, and a right-primary container stays right.
        assertEquals(true, MvStereoInfo.resolveBaseIsLeft(true, Format.NO_VALUE, eyeViewsReversed = true))
        assertEquals(false, MvStereoInfo.resolveBaseIsLeft(false, Format.NO_VALUE, eyeViewsReversed = true))
        assertEquals(false, MvStereoInfo.resolveBaseIsLeft(null, C.STEREO_MODE_INTERLEAVED_RIGHT_PRIMARY))
    }

    @Test
    fun validBoxAndUnrelatedBytesAreUntouched() {
        val ok = wrapped(stri(0x03))
        assertEquals(0, MvHevcStriPatch.patch(ok, 0, ok.size))
        assertContentEquals(wrapped(stri(0x03)), ok)
        val other = wrapped(stri(0x00, version = 1))
        assertEquals(0, MvHevcStriPatch.patch(other, 0, other.size))
        assertEquals(0, MvHevcStriPatch.patch(ByteArray(5), 0, 5))
    }

    @Test
    fun patchRespectsOffsetAndLength() {
        val data = wrapped(stri(0x01))
        assertEquals(0, MvHevcStriPatch.patch(data, 0, 8))
        assertEquals(0, MvHevcStriPatch.patch(data, 4, data.size - 4))
        assertEquals(1, MvHevcStriPatch.patch(data, 3, 13))
    }

    @Test
    fun wrapperPatchesReadFullyOnly() {
        val src = wrapped(stri(0x01))
        val reader = object : DataReader {
            var pos = 0
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val n = minOf(length, src.size - pos)
                System.arraycopy(src, pos, buffer, offset, n)
                pos += n
                return n
            }
        }
        var reversed = 0
        val input = StriPatchingExtractorInput(DefaultExtractorInput(reader, 0, src.size.toLong())) { reversed++ }
        val out = ByteArray(src.size)
        input.readFully(out, 0, out.size)
        assertContentEquals(wrapped(stri(0x03)), out)
        assertEquals(src.size.toLong(), input.position)
        assertEquals(0, reversed)
    }
}

package com.nuvio.tv.xr.mvstereo

import com.nuvio.tv.xr.mvstereo.VirtualMp4.Kind
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** HF23: the place of the video, from the boxes as `Mp4Extractor` reads them. */
class VideoChunksTest {
    private val chunks = VideoChunks()

    /** One leaf box: its header is in the array already, the payload was just read. */
    private fun box(type: String, vararg ints: Int) {
        val b = ByteBuffer.allocate(8 + 4 * ints.size).putInt(8 + 4 * ints.size).put(type.toByteArray())
        ints.forEach { b.putInt(it) }
        chunks.onRead(b.array(), 8, 4 * ints.size)
    }

    private val vide = 0x76696465
    private val soun = 0x736f756e

    @Test
    fun chunksOfSeveralSamples() {
        box("tkhd", 0, 0)
        box("hdlr", 0, 0, vide, 0)
        box("hdlr", 0, 0x64686c72, 0x75726c20, 0)  // QuickTime's data handler
        box("stsc", 0, 2, 1, 2, 1, 3, 1, 1)  // chunks 1 and 2: two samples, then one each
        box("stsz", 0, 0, 6, 10, 20, 30, 40, 50, 60)
        box("stco", 0, 4, 1000, 1030, 2000, 3000)
        // Another track's boxes change nothing.
        box("tkhd", 0, 0)
        box("hdlr", 0, 0, soun, 0)
        box("stsc", 0, 1, 1, 1, 1)
        box("stsz", 0, 5, 9)
        box("stco", 0, 9, 1, 2, 3, 4, 5, 6, 7, 8, 9)

        assertTrue(chunks.isVideo(1000) && chunks.isVideo(1099))  // two chunks without a gap
        assertFalse(chunks.isVideo(999) || chunks.isVideo(1100))
        assertNull(chunks.gapAt(1050))
        assertEquals(0L until 1000L, chunks.gapAt(5))
        assertEquals(1100L until 2000L, chunks.gapAt(1100))
        assertTrue(chunks.noneIn(1100, 2000))
        assertFalse(chunks.noneIn(1100, 2001) || chunks.noneIn(1099, 1500))
        assertEquals(2050L until 3000L, chunks.gapAt(2999))
        assertEquals(3060L until Long.MAX_VALUE, chunks.gapAt(5000))
    }

    @Test
    fun theFilmNotTheCoverPicture() {
        for (n in listOf(3, 1)) {
            box("tkhd", 0, 0)
            box("hdlr", 0, 0, vide, 0)
            box("stco", 0, n, *IntArray(n) { 100 * (it + 1) })  // the order of the boxes is free
            box("stsz", 0, 10, n)
            box("stsc", 0, 1, 1, 1, 1)
        }
        assertTrue(chunks.isVideo(300))
    }

    @Test
    fun damagedBoxesAreIgnored() {
        box("tkhd", 0, 0)
        box("hdlr", 0, 0, vide, 0)
        box("stsc", 0, 1, 1, 1, 1)
        box("stsz", 0, 0, 5, 10)
        box("stco", 0, 5, 1, 2, 3, 4, 5)
        box("stco", 0, 1 shl 30)
        chunks.onRead(ByteArray(4), 0, 4)
        assertNull(chunks.gapAt(3))
        assertFalse(chunks.isVideo(3))
    }
}

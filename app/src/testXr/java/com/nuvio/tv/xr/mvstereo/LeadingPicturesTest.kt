package com.nuvio.tv.xr.mvstereo

import kotlin.test.Test
import kotlin.test.assertEquals

/** BL18: MV-HEVC pictures left out after a seek. CRA = 21, RASL = 8 / 9, RADL = 6 / 7, trailing = 0 / 1. */
class LeadingPicturesTest {
    private fun kept(pictures: LeadingPictures, vararg types: Int) = types.filterNot { pictures.drops(it) }

    @Test
    fun nothingIsDroppedWithoutASeek() {
        assertEquals(listOf(21, 9, 8, 1, 21, 9), kept(LeadingPictures(), 21, 9, 8, 1, 21, 9))
    }

    @Test
    fun leadingPicturesOfTheFirstKeyPictureAreDropped() {
        val pictures = LeadingPictures().apply { restart() }
        assertEquals(listOf(21, 7, 1, 0, 21, 9, 8, 1), kept(pictures, 21, 9, 8, 7, 9, 1, 0, 21, 9, 8, 1))
        pictures.restart()
        assertEquals(listOf(21, 1), kept(pictures, 21, 9, 1))
    }

    /** Groups with no trailing pictures at all: only the first one's leading pictures are undecodable. */
    @Test
    fun theNextKeyPictureEndsTheDropping() {
        val pictures = LeadingPictures().apply { restart() }
        assertEquals(listOf(21, 21, 9, 8, 21, 9, 8), kept(pictures, 21, 9, 8, 21, 9, 8, 21, 9, 8))
    }

    @Test
    fun afterDamageNothingIsKeptBeforeTheNextKeyPicture() {
        val pictures = LeadingPictures().apply { restart(awaitKey = true) }
        assertEquals(listOf(21, 1, 21, 9), kept(pictures, 1, 9, 0, 21, 9, 8, 1, 21, 9))
    }
}

package com.nuvio.xr.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EyeTagRingTest {
    @Test
    fun looksUpTaggedTimestamps() {
        val ring = EyeTagRing(capacity = 4)
        assertFalse(ring.hasTags)
        assertEquals(EyeTagRing.NONE, ring.eyeOf(100))
        ring.put(100, EyeTagRing.LEFT)
        ring.put(116, EyeTagRing.RIGHT)
        assertTrue(ring.hasTags)
        assertEquals(EyeTagRing.LEFT, ring.eyeOf(100))
        assertEquals(EyeTagRing.RIGHT, ring.eyeOf(116))
        assertEquals(EyeTagRing.NONE, ring.eyeOf(101))
    }

    @Test
    fun forgetsTheOldestAndPrefersTheNewest() {
        val ring = EyeTagRing(capacity = 3)
        ring.put(1, EyeTagRing.LEFT)
        ring.put(2, EyeTagRing.RIGHT)
        ring.put(3, EyeTagRing.LEFT)
        ring.put(4, EyeTagRing.RIGHT)
        assertEquals(EyeTagRing.NONE, ring.eyeOf(1))
        assertEquals(EyeTagRing.RIGHT, ring.eyeOf(4))
        ring.put(3, EyeTagRing.RIGHT)  // same timestamp again: the newest tag wins
        assertEquals(EyeTagRing.RIGHT, ring.eyeOf(3))
    }

    @Test
    fun ignoresInvalidEyesAndClears() {
        val ring = EyeTagRing()
        ring.put(5, 7)
        assertFalse(ring.hasTags)
        ring.put(5, EyeTagRing.LEFT)
        ring.clear()
        assertFalse(ring.hasTags)
        assertEquals(EyeTagRing.NONE, ring.eyeOf(5))
    }

    @Test
    fun tagsCarryTheSourcePictureAndTheReleaseOrder() {
        val ring = EyeTagRing(3)
        ring.put(10, EyeTagRing.LEFT, 7)
        ring.put(20, EyeTagRing.RIGHT, 7)
        ring.put(30, EyeTagRing.LEFT, 8)
        assertEquals(EyeTagRing.Tag(20, EyeTagRing.RIGHT, 7), ring.tagAfter(10))
        assertEquals(null, ring.tagAfter(30))
        ring.put(40, EyeTagRing.RIGHT, 8)  // wraps: 10 is gone
        assertEquals(null, ring.tagOf(10))
        assertEquals(EyeTagRing.Tag(40, EyeTagRing.RIGHT, 8), ring.tagAfter(30))
        assertEquals(null, ring.tagAfter(40))
    }
}

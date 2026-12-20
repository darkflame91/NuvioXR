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
}

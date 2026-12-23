package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.Format
import androidx.media3.common.Metadata
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** HF17: base view only for a decoder that is measured to be too slow. */
class MvBaseOnlyTest {
    private fun format(codec: MvCodec, baseIsLeft: Boolean = true) =
        Format.Builder().setMetadata(Metadata(MvStereoInfo(codec, 24f, baseIsLeft))).build()

    /** (time, key frame) of the samples of [n] film pictures: base, copy, second view. */
    private fun samples(n: Int, baseIsLeft: Boolean = true) = (0 until n).flatMap { i ->
        val (base, second) = MvStereoTiming.times(i * 41_708L, baseIsLeft, 20_833)
        listOf(base to (i % 4 == 0), base to false, second to false)
    }

    @AfterTest
    fun tearDown() {
        MvBaseOnly.active = false
    }

    @Test
    fun everythingPassesWhileOff() {
        val filter = MvBaseOnly.InputFilter()
        assertTrue(samples(6).none { (t, key) -> filter.discards(format(MvCodec.MV_HEVC), t, key) })
    }

    @Test
    fun onlyBasePicturesPassWhileOn() {
        for (baseIsLeft in listOf(true, false)) {
            val filter = MvBaseOnly.InputFilter()
            MvBaseOnly.active = true
            val kept = samples(8, baseIsLeft).map { (t, key) -> !filter.discards(format(MvCodec.MV_HEVC, baseIsLeft), t, key) }
            assertEquals(List(8) { listOf(true, false, false) }.flatten(), kept)
        }
    }

    @Test
    fun switchedOnAtAnyPictureAndOffAtAKeyFrame() {
        val filter = MvBaseOnly.InputFilter()
        val f = format(MvCodec.MV_HEVC)
        val s = samples(12)
        val kept = s.mapIndexed { i, (t, key) ->
            if (i == 4) MvBaseOnly.active = true  // the copy picture of film picture 1
            if (i == 17) MvBaseOnly.active = false  // the second view of film picture 5
            !filter.discards(f, t, key)
        }
        assertEquals(List(4) { true }, kept.subList(0, 4))
        // Film picture 1's copy passes once more or not at all; either way every base picture is there.
        assertTrue((0 until 12).all { kept[it * 3] })
        assertTrue((2..7).none { kept[it * 3 + 2] || it > 1 && kept[it * 3 + 1] }, "no second view before the next key frame")
        assertTrue(kept.subList(24, 36).all { it })
    }

    @Test
    fun mvcIsLeftAlone() {
        MvBaseOnly.active = true
        val filter = MvBaseOnly.InputFilter()
        assertTrue(samples(4).none { (t, key) -> filter.discards(format(MvCodec.MVC), t, key) })
    }

    @Test
    fun overloadNeedsManyBadSecondsWithTheFilmLoaded() {
        val o = DecoderOverload()
        repeat(60) { assertFalse(o.add(true, 500, 20f, 48f), "starved for data, not overloaded") }
        repeat(60) { assertFalse(o.add(true, 9_000, 40f, 48f), "a few drops are not overload") }
        repeat(100) { i -> assertFalse(o.add(true, 9_000, if (i % 3 == 0) 48f else 20f, 48f), "not sustained") }
        o.reset()
        repeat(11) { assertFalse(o.add(true, 9_000, 30f, 48f)) }
        assertTrue(o.add(true, 9_000, 30f, 48f))
        repeat(30) { assertFalse(o.add(true, 9_000, 30f, 48f), "told once") }
    }

    @Test
    fun bufferingWhileLoadingCountsNeitherWay() {
        val o = DecoderOverload()
        repeat(60) { assertFalse(o.add(true, 9_000, 0f, 48f, fetching = true), "a slow network is not a slow decoder") }
        repeat(11) { assertFalse(o.add(true, 9_000, 30f, 48f)) }
        // Neither good seconds (they would push the bad ones out) nor a restart of the count.
        repeat(30) { assertFalse(o.add(true, 9_000, 48f, 48f, fetching = true)) }
        assertTrue(o.add(true, 9_000, 30f, 48f))
    }

    @Test
    fun theBaseViewIsTaggedLeftWhileOn() {
        for (base in listOf(MvStereoTiming.LEFT, MvStereoTiming.RIGHT)) {
            val other = 1 - base
            MvBaseOnly.active = false
            assertEquals(base, MvBaseOnly.tagFor(base, base))
            assertEquals(other, MvBaseOnly.tagFor(other, base))
            MvBaseOnly.active = true
            assertEquals(MvStereoTiming.LEFT, MvBaseOnly.tagFor(base, base))
            assertEquals(MvStereoTiming.RIGHT, MvBaseOnly.tagFor(other, base))
        }
    }

    @Test
    fun aPauseStartsTheCountAgain() {
        val o = DecoderOverload()
        repeat(11) { o.add(true, 9_000, 10f, 48f) }
        assertFalse(o.add(false, 9_000, 0f, 48f))
        repeat(11) { assertFalse(o.add(true, 9_000, 10f, 48f)) }
        assertTrue(o.add(true, 9_000, 10f, 48f))
    }
}

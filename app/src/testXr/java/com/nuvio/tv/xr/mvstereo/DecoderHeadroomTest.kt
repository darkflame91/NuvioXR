package com.nuvio.tv.xr.mvstereo

import kotlin.test.Test
import kotlin.test.assertEquals

/** HF17: the picture rate the decoder is told for 3D streams. */
class DecoderHeadroomTest {
    @Test
    fun picturesPerSecondOfEachCodec() {
        assertEquals(72f, DecoderHeadroom.decodedPerS(MvCodec.MV_HEVC, 24f))
        assertEquals(48f, DecoderHeadroom.decodedPerS(MvCodec.MVC, 24f))
        assertEquals(0f, DecoderHeadroom.decodedPerS(MvCodec.MVC, -1f))
    }

    @Test
    fun twiceTheRateWithinTheDecodersReach() {
        assertEquals(96f, DecoderHeadroom.operatingRate(48f, 1920, 1080))
        assertEquals(144f, DecoderHeadroom.operatingRate(72f, 1920, 1080))
        assertEquals(120f, DecoderHeadroom.operatingRate(72f, 3840, 2160))
        assertEquals(150f, DecoderHeadroom.operatingRate(150f, 3840, 2160), "never less than needed")
        assertEquals(48f, DecoderHeadroom.operatingRate(48f, -1, -1))
    }
}

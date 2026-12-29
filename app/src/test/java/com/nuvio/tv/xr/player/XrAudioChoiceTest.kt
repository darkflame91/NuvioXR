package com.nuvio.tv.xr.player

import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XrAudioChoiceTest {
    private fun channelLimit(isXr: Boolean): Boolean = XrAudioChoice
        .parameters(DefaultTrackSelector.Parameters.DEFAULT_WITHOUT_CONTEXT.buildUpon(), isXr)
        .build()
        .constrainAudioChannelCountToDeviceCapabilities

    @Test
    fun `xr does not rank surround tracks below stereo`() {
        assertFalse(channelLimit(isXr = true))
    }

    @Test
    fun `other builds keep Media3's limit`() {
        assertTrue(channelLimit(isXr = false))
    }
}

package com.nuvio.tv.xr.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.nuvio.tv.BuildConfig

/**
 * Hook H88: the audio track the player picks by itself. On a device that is no TV and has no spatializer, Media3 ranks
 * a track with more than two channels that isn't Dolby Digital (DTS, TrueHD, LPCM, AAC 5.1) below any stereo track of
 * the same language, a commentary included. Headsets mix such a track down to stereo, so xr drops that limit.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object XrAudioChoice {
    fun parameters(
        builder: DefaultTrackSelector.Parameters.Builder,
        isXr: Boolean = BuildConfig.IS_XR_BUILD
    ): DefaultTrackSelector.Parameters.Builder =
        if (isXr) builder.setConstrainAudioChannelCountToDeviceCapabilities(false) else builder
}

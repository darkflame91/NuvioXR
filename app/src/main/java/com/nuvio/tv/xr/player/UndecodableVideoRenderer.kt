package com.nuvio.tv.xr.player

import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.RendererCapabilities
import com.nuvio.tv.BuildConfig
import java.io.IOException

/**
 * Takes the video tracks that no decoder on this device can play and fails with a message that says so. Without it such
 * a film is sound on a black screen, or a decoder's own error. The player then does what it does after any final error:
 * the next source, else the message.
 *
 * Except for AV1 ([claim]), a track it takes counts as beyond the device's capabilities, so a second video track that
 * can be decoded wins.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class UndecodableVideoRenderer(private val platform: RendererCapabilities) : BaseRenderer(C.TRACK_TYPE_VIDEO) {
    override fun getName() = "UndecodableVideo"
    override fun isReady() = false
    override fun isEnded() = false

    override fun supportsFormat(format: Format): Int =
        RendererCapabilities.create(
            // Debug builds leave AV1 to the player's own software decoders, to try them.
            claim(RendererCapabilities.getFormatSupport(platform.supportsFormat(format)), format, softwareAv1 = BuildConfig.DEBUG)
        )

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val format = streamFormats.firstOrNull() ?: return
        // As an error of the source, whose text reaches the user without the technical details of a renderer's.
        throw ExoPlaybackException.createForSource(
            IOException(message?.invoke(nameOf(format)) ?: "No decoder for ${format.sampleMimeType}"),
            PlaybackException.ERROR_CODE_NOT_SUPPORTED, // Not tried again.
        )
    }

    companion object {
        /** The text for the user, from the format's name, or null when it has none. Set once by the xr flavor. */
        @Volatile
        var message: ((String?) -> String)? = null

        /**
         * [platformSupport]: what the platform's decoders say to [format]. A track that isn't taken gets the lowest answer:
         * the player gives each track to the first of the renderers with the best one.
         */
        @VisibleForTesting
        fun claim(platformSupport: Int, format: Format, softwareAv1: Boolean = false): Int = when {
            platformSupport != C.FORMAT_UNSUPPORTED_SUBTYPE -> C.FORMAT_UNSUPPORTED_TYPE
            softwareAv1 && format.sampleMimeType == MimeTypes.VIDEO_AV1 -> C.FORMAT_UNSUPPORTED_TYPE
            // The software decoder for AV1, which follows this renderer, says yes to every track, but its arm64 library
            // never starts: as high as it, and ahead of it.
            format.sampleMimeType == MimeTypes.VIDEO_AV1 -> C.FORMAT_HANDLED
            else -> C.FORMAT_EXCEEDS_CAPABILITIES
        }

        @VisibleForTesting
        fun nameOf(format: Format): String? = when (val mimeType = format.sampleMimeType) {
            // Upstream's error handling knows it by this name.
            MimeTypes.VIDEO_VC1 -> "VC-1"
            MimeTypes.VIDEO_DOLBY_VISION ->
                if (format.codecs?.startsWith("dav1") == true) "Dolby Vision AV1" else "Dolby Vision"
            else -> com.nuvio.tv.ui.screens.player.CustomDefaultTrackNameProvider.formatNameFromMime(mimeType)
        }
    }
}

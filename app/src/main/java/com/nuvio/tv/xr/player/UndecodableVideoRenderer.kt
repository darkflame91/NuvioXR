package com.nuvio.tv.xr.player

import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.RendererCapabilities
import java.io.IOException

/**
 * Takes the video tracks that no decoder on this device can play and fails with a message that says so. Without it such
 * a film is sound on a black screen, or a decoder's own error. The player then does what it does after any final error:
 * the next source, else the message.
 *
 * A track it takes counts as beyond the device's capabilities, so a second video track that can be decoded wins.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class UndecodableVideoRenderer(private val platform: RendererCapabilities) : BaseRenderer(C.TRACK_TYPE_VIDEO) {
    override fun getName() = "UndecodableVideo"
    override fun isReady() = false
    override fun isEnded() = false

    override fun supportsFormat(format: Format): Int =
        RendererCapabilities.create(claim(RendererCapabilities.getFormatSupport(platform.supportsFormat(format)), format))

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
        fun claim(platformSupport: Int, format: Format): Int = when {
            platformSupport != C.FORMAT_UNSUPPORTED_SUBTYPE -> C.FORMAT_UNSUPPORTED_TYPE
            format.sampleMimeType != MimeTypes.VIDEO_AV1 -> C.FORMAT_EXCEEDS_CAPABILITIES
            // The software decoder for AV1 says yes to every track, but draws only 8-bit pictures on a surface.
            isHighBitDepth(format) -> C.FORMAT_HANDLED
            else -> C.FORMAT_UNSUPPORTED_TYPE
        }

        /** What the file says, in its color description, codec string (`av01.0.08M.10`) or `av1C` box; false when it says nothing. */
        private fun isHighBitDepth(format: Format): Boolean {
            val depth = format.colorInfo?.lumaBitdepth ?: Format.NO_VALUE
            if (depth != Format.NO_VALUE) return depth > 8
            if (ColorInfo.isTransferHdr(format.colorInfo)) return true
            format.codecs?.split('.')?.getOrNull(3)?.toIntOrNull()?.let { return it > 8 }
            val config = format.initializationData.firstOrNull() ?: return false
            return config.size >= 4 && config[0] == 0x81.toByte() && config[2].toInt() and 0x40 != 0
        }

        @VisibleForTesting
        fun nameOf(format: Format): String? {
            val isAv1 = format.sampleMimeType == MimeTypes.VIDEO_AV1 || format.codecs?.startsWith("dav1") == true
            return when (val mimeType = format.sampleMimeType) {
                MimeTypes.VIDEO_AV1 -> "10-bit AV1"
                // Upstream's error handling knows it by this name.
                MimeTypes.VIDEO_VC1 -> "VC-1"
                MimeTypes.VIDEO_DOLBY_VISION -> if (isAv1) "Dolby Vision AV1" else "Dolby Vision"
                else -> com.nuvio.tv.ui.screens.player.CustomDefaultTrackNameProvider.formatNameFromMime(mimeType)
            }
        }
    }
}

package com.nuvio.tv.xr.player

import android.media.MediaFormat
import android.view.Surface
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter

/**
 * NuvioXR hook H28 (HF10): an optional picture stage between the video decoder and the player's output surface, one per
 * video renderer. The xr build uses it for Dolby Vision whose base layer is not a normal picture (profiles 5 and 20).
 * All calls come on the playback thread. While the stage is off, the renderer works as upstream wrote it.
 */
@androidx.annotation.OptIn(UnstableApi::class)
interface XrVideoStage {
    /** The codec's configuration, before the codec is made. */
    fun onConfigure(mediaFormat: MediaFormat, format: Format)

    /** An input buffer about to be queued to [codec], whose output now goes to [output] (null: none). May switch the stage on. */
    fun onQueueInput(codec: MediaCodecAdapter, buffer: DecoderInputBuffer, output: Surface?)

    /** HF17 (hook H28): true to throw this input away instead of queueing it (asked before [onQueueInput]). */
    fun discardsInput(buffer: DecoderInputBuffer): Boolean = false

    /** The surface the codec must draw to instead of the player's output; null while the stage is off. */
    val codecSurface: Surface?

    /** Points a stage that is on at [output] (null: nowhere). Returns after the old surface is let go. */
    fun setOutput(output: Surface?)

    /** The decoded picture of [timeUs] is about to be released with [releaseTimeNs]. */
    fun onRelease(timeUs: Long, releaseTimeNs: Long)

    fun release()
}

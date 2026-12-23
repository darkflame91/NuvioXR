package com.nuvio.tv.xr.mvstereo

import android.media.MediaFormat
import android.os.Bundle
import androidx.media3.common.Format
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import com.nuvio.xr.runtime.XrLog

/**
 * HF17: the decoder sets its clocks by the picture rate it is told. Told exactly the rate of a frame-sequential film it has
 * little left to catch up with after a hiccup (a scene cut, the switch to the theater), so 3D streams ask for twice the
 * rate they need, as far as [MAX_PIXELS_PER_S] (4K at 120 pictures/s, the most the Quest 2's video hardware is made for).
 * Not `low-latency`: with 4K MV-HEVC it left the Quest 2's decoder stopped for good where it otherwise only slowed down.
 * Playback thread.
 */
@androidx.media3.common.util.UnstableApi
class DecoderHeadroom {
    private var set = false

    fun onConfigure(mediaFormat: MediaFormat, format: Format) {
        set = false
        val mv = MvStereoInfo.from(format) ?: return
        val decoded = decodedPerS(mv.codec, mv.inputFrameRate)
        if (decoded <= 0f) return
        mediaFormat.setFloat(MediaFormat.KEY_FRAME_RATE, decoded)
        mediaFormat.setFloat(MediaFormat.KEY_OPERATING_RATE, operatingRate(decoded, format.width, format.height))
        set = true
    }

    /** A file whose frames alternate the eyes by themselves is only recognised while it plays ([NativeFrameSequential]). */
    fun onInput(codec: MediaCodecAdapter, format: Format?) {
        if (set || !NativeFrameSequential.active || format == null || format.frameRate <= 0f) return
        set = true
        val rate = operatingRate(format.frameRate, format.width, format.height)
        val done = runCatching { codec.setParameters(Bundle().apply { putFloat(MediaFormat.KEY_OPERATING_RATE, rate) }) }
        XrLog.i("mvstereo", "decoder rate raised", "fps" to format.frameRate, "operatingRate" to rate, "ok" to done.isSuccess)
    }

    companion object {
        const val MAX_PIXELS_PER_S = 3840L * 2160 * 120

        /** Pictures the decoder handles per second: MV-HEVC adds a copy picture to the two views (D80). */
        fun decodedPerS(codec: MvCodec, inputFrameRate: Float): Float =
            if (inputFrameRate > 0f) inputFrameRate * (if (codec == MvCodec.MV_HEVC) 3 else 2) else 0f

        /** Twice [neededPerS], less if that is more than the decoder can take, never less than needed. */
        fun operatingRate(neededPerS: Float, width: Int, height: Int): Float {
            if (width <= 0 || height <= 0) return neededPerS
            val limit = MAX_PIXELS_PER_S.toFloat() / (width.toLong() * height)
            return minOf(neededPerS * 2f, limit).coerceAtLeast(neededPerS)
        }
    }
}

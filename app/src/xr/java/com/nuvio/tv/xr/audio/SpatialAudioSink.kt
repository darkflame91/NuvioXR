package com.nuvio.tv.xr.audio

import android.content.Context
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.nuvio.xr.runtime.XrLog
import java.nio.ByteBuffer

/**
 * P5.4 (off, D105; hook H79, switched on only by the debug build's test switch): the player's audio sink with a [SpatialAudioProcessor] in front of upstream's processors. Everything
 * but a track tagged as ambisonic passes through untouched, with the processor inactive and the default buffer.
 *
 * For a sound field the buffer is short ([BUFFER_S]): what is in it was turned for a head that has moved since.
 */
@UnstableApi
internal class SpatialAudioSink(
    sink: AudioSink,
    private val processor: SpatialAudioProcessor,
    private val clock: () -> Long = System::nanoTime,
) : ForwardingAudioSink(sink) {
    private var layout: AmbisonicLayout? = null
    private var speed = 1f
    private var measuredAtNs = 0L

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val tag = if (inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW) AmbisonicTag.of(inputFormat) else null
        layout = tag?.layout?.takeIf { it.channelCount == inputFormat.channelCount }
        processor.nextLayout = layout
        if (tag != null) {
            XrLog.i(COMPONENT, "sound field", "head tracked" to (layout != null), "order" to tag.layout.order,
                "stereo" to tag.layout.stereo.isNotEmpty(), "source" to tag.source, "decoded channels" to inputFormat.channelCount,
                "rate" to inputFormat.sampleRate)
        }
        super.configure(inputFormat, specifiedBufferSize, if (layout != null) null else outputChannels)
        running = layout != null && processor.isActive
        corePct = Float.NaN
    }

    override fun reset() {
        running = false
        super.reset()
    }

    override fun release() {
        running = false
        super.release()
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (layout != null) {
            // Media time between what is heard now and this buffer; both ends come from the sink itself.
            val heardUs = getCurrentPositionUs(false)
            val aheadUs = if (heardUs == AudioSink.CURRENT_POSITION_NOT_SET) DEFAULT_LATENCY_US
            else ((presentationTimeUs - heardUs) / speed).toLong().coerceIn(0, MAX_LATENCY_US)
            processor.latencyNs = aheadUs * 1000
            val now = clock()
            if (now - measuredAtNs > LOG_EVERY_NS) {
                measuredAtNs = now
                processor.takeLoad()?.let {
                    corePct = it
                    XrLog.i(COMPONENT, "running", "heard after ms" to aheadUs / 1000, "core percent" to it)
                }
            }
        }
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        speed = playbackParameters.speed.takeIf { it > 0f } ?: 1f
        super.setPlaybackParameters(playbackParameters)
    }

    companion object {
        private const val COMPONENT = "spatial"
        private const val BUFFER_S = 0.1
        private const val DEFAULT_LATENCY_US = 130_000L
        private const val MAX_LATENCY_US = 1_000_000L
        private const val LOG_EVERY_NS = 30_000_000_000L

        @Volatile private var filters: HeadFilters? = null

        /** For the stats overlay: a sound field is being turned into head-tracked stereo. */
        @Volatile var running = false
            private set
        /** Its last measured share of one core; NaN = not yet. */
        @Volatile var corePct = Float.NaN
            private set

        /** For [com.nuvio.tv.xr.player.XrMediaHooks.audioSinkFactory]: sets up the builder, returns the wrapper of its sink. */
        fun factory(context: Context): (DefaultAudioSink.Builder, Array<AudioProcessor>) -> (AudioSink) -> AudioSink = { builder, processors ->
            val spatial = SpatialAudioProcessor(filters = {
                filters ?: context.assets.open(HeadFilters.ASSET).use(HeadFilters::read).also { filters = it }
            })
            builder
                .setAudioProcessors(arrayOf(spatial, *processors))
                .setAudioTrackBufferSizeProvider(bufferSize(spatial))
            val wrap: (AudioSink) -> AudioSink = { SpatialAudioSink(it, spatial) }
            wrap
        }

        /** Asked after the processors were configured, so an active [processor] means this format is a sound field. */
        fun bufferSize(processor: SpatialAudioProcessor) = DefaultAudioSink.AudioTrackBufferSizeProvider {
                minBytes, encoding, outputMode, frameBytes, sampleRate, bitrate, maxSpeed ->
            if (processor.isActive && outputMode == DefaultAudioSink.OUTPUT_MODE_PCM && frameBytes > 0) {
                maxOf(minBytes, (sampleRate * BUFFER_S * maxSpeed).toInt() * frameBytes)
            } else {
                DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT
                    .getBufferSizeInBytes(minBytes, encoding, outputMode, frameBytes, sampleRate, bitrate, maxSpeed)
            }
        }
    }
}

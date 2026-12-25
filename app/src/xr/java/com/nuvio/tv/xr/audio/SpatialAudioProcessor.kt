package com.nuvio.tv.xr.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.nuvio.xr.runtime.XrLog
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * P5.4: turns a sound field into head-tracked stereo ([BinauralRenderer]). Inactive, so not in the audio path at all,
 * unless [nextLayout] names one for the format being configured. First in the chain: upstream's gain and night mode then
 * work on the two ears, and the speed change comes after the turn. Playback thread only.
 */
@UnstableApi
internal class SpatialAudioProcessor(
    private val filters: () -> HeadFilters,
    private val turnAt: (timeNs: Long, nowNs: Long, out: FloatArray) -> Unit = SpatialScene::turnAt,
    private val clock: () -> Long = System::nanoTime,
) : BaseAudioProcessor() {

    /** The layout of the next format; set by [SpatialAudioSink] right before the sink configures its processors. */
    var nextLayout: AmbisonicLayout? = null

    /** How long after now the next frame given to [queueInput] is heard. */
    var latencyNs = 0L

    /** Time spent rendering and sound rendered since the last [takeLoad]. */
    private var busyNs = 0L
    private var renderedUs = 0L

    private var pending: BinauralRenderer? = null
    private var renderer: BinauralRenderer? = null
    private val turn = FloatArray(9)
    private var mixed = FloatArray(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val layout = nextLayout
        val encoding = inputAudioFormat.encoding
        if (layout == null || layout.channelCount != inputAudioFormat.channelCount ||
            (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT)
        ) {
            pending = null
            return AudioFormat.NOT_SET
        }
        val same = listOf(renderer, pending).firstOrNull { it?.layout == layout && it.sampleRate == inputAudioFormat.sampleRate }
        pending = same ?: try {
            BinauralRenderer(layout, inputAudioFormat.sampleRate, filters())
        } catch (e: Exception) {
            XrLog.e("spatial", "no filters, played as plain surround", throwable = e)
            null
        }
        if (pending == null) return AudioFormat.NOT_SET
        return AudioFormat(inputAudioFormat.sampleRate, 2, encoding)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val renderer = renderer ?: return
        val started = clock()
        val channels = inputAudioFormat.channelCount
        val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val sampleBytes = if (isFloat) 4 else 2
        val frameBytes = channels * sampleBytes
        val total = inputBuffer.remaining() / frameBytes
        if (total == 0) return
        inputBuffer.order(ByteOrder.nativeOrder())
        val output = replaceOutputBuffer(total * 2 * sampleBytes)
        val layout = renderer.layout
        var done = 0
        while (done < total) {
            val frames = minOf(renderer.maxFrames, total - done)
            val base = inputBuffer.position() + done * frameBytes
            for (c in renderer.field.indices) {
                read(inputBuffer, base + layout.components[c] * sampleBytes, frameBytes, isFloat, renderer.field[c], frames)
            }
            for (c in renderer.stereo.indices) {
                read(inputBuffer, base + layout.stereo[c] * sampleBytes, frameBytes, isFloat, renderer.stereo[c], frames)
            }
            done += frames
            turnAt(started + latencyNs + done * 1_000_000_000L / renderer.sampleRate, started, turn)
            renderer.render(frames, turn, mixed)
            for (i in 0 until 2 * frames) {
                if (isFloat) output.putFloat(mixed[i])
                else output.putShort(Math.round(mixed[i] * 32767f).coerceIn(-32768, 32767).toShort())
            }
        }
        inputBuffer.position(inputBuffer.position() + total * frameBytes)
        output.flip()
        busyNs += clock() - started
        renderedUs += total * 1_000_000L / renderer.sampleRate
    }

    private fun read(from: ByteBuffer, start: Int, step: Int, isFloat: Boolean, to: FloatArray, frames: Int) {
        var at = start
        for (i in 0 until frames) {
            to[i] = if (isFloat) from.getFloat(at) else from.getShort(at) / 32768f
            at += step
        }
    }

    /** Percent of one core since the last call, null when too little was played to say. */
    fun takeLoad(): Float? {
        val load = if (renderedUs < 1_000_000) null else busyNs / 10f / renderedUs
        busyNs = 0
        renderedUs = 0
        return load
    }

    override fun onFlush() {
        renderer = pending
        renderer?.let {
            it.reset()
            if (mixed.size < 2 * it.maxFrames) mixed = FloatArray(2 * it.maxFrames)
        }
    }

    override fun onReset() {
        renderer = null
        pending = null
        nextLayout = null
    }
}

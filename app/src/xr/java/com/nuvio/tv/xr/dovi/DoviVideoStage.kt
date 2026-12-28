package com.nuvio.tv.xr.dovi

import android.media.MediaFormat
import android.view.Surface
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import com.nuvio.tv.xr.mvstereo.DecoderHeadroom
import com.nuvio.tv.xr.mvstereo.MvBaseOnly
import com.nuvio.tv.xr.player.XrVideoStage
import com.nuvio.xr.bitstream.dovi.DoviRpu
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrRuntime
import java.util.concurrent.atomic.AtomicInteger

/**
 * HF10 (hook H28, D86): Dolby Vision without a compatible base layer (profiles 5 and 20) as SDR. The first access units
 * are searched for an RPU; when it says the picture is IPT-PQ-c2, the decoder's output goes to a [DoviGlStage], which
 * applies each picture's own RPU and draws SDR BT.709 to the player's surface with the same release time. So the 2D window
 * and the theater both get a normal SDR picture, and the theater's eye tags (keyed by release time) keep working.
 * Any other stream (also profiles 7 and 8, whose base layer is HDR10 or HLG) never switches the stage on. Playback thread.
 */
@UnstableApi
class DoviVideoStage : XrVideoStage {
    private var gl: DoviGlStage? = null
    private var parser = DoviRpu.Parser()
    private val tail = ByteArray(DoviRpuFinder.TAIL_BYTES)
    private val byTime = LinkedHashMap<Long, DoviRpu>()

    /** Inputs still to search while the stage is off; 0 once decided. */
    private var searchLeft = SEARCH_INPUTS
    private var missing = 0
    private var badRpus = 0L
    private var lastNal: ByteArray? = null
    private var lastRpu: DoviRpu? = null
    private val headroom = DecoderHeadroom()  // HF17
    private val baseOnly = MvBaseOnly.InputFilter()  // HF17
    private var inputFormat: Format? = null

    override val codecSurface: Surface? get() = gl?.input

    override fun onConfigure(mediaFormat: MediaFormat, format: Format) {
        searchLeft = SEARCH_INPUTS
        inputFormat = format
        headroom.onConfigure(mediaFormat, format)
    }

    override fun discardsInput(buffer: DecoderInputBuffer): Boolean =
        baseOnly.discards(inputFormat, buffer.timeUs, buffer.isKeyFrame)

    override fun onQueueInput(codec: MediaCodecAdapter, buffer: DecoderInputBuffer, output: Surface?) {
        headroom.onInput(codec, inputFormat)
        if (gl == null && searchLeft <= 0) return
        val rpu = readRpu(buffer)
        val stage = gl
        if (stage == null) {
            searchLeft--
            if (rpu == null) return
            searchLeft = 0
            XrLog.i(COMPONENT, "first RPU", "rpu" to rpu.describe(), "path" to if (rpu.isIpt) "IPT to SDR stage" else "base layer")
            if (rpu.isIpt) start(codec, output)
        } else if (rpu == null) {
            // The copy picture of a rewritten MV-HEVC stream has none; a long run means another kind of stream.
            if (++missing > MAX_MISSING) return stop(codec, output)
        } else {
            missing = 0
        }
        if (rpu != null && gl != null) {
            byTime[buffer.timeUs] = rpu
            if (byTime.size > MAX_PENDING) byTime.remove(byTime.keys.first())
        }
    }

    override fun setOutput(output: Surface?) {
        gl?.setOutput(output)
    }

    override fun onRelease(timeUs: Long, releaseTimeNs: Long) {
        val stage = gl ?: return
        byTime.remove(timeUs)?.let { stage.putRpu(releaseTimeNs, it) }
    }

    override fun release() {
        gl?.let {
            it.release()
            active.decrementAndGet()
        }
        gl = null
        parser = DoviRpu.Parser()
        lastRpu = null
        lastNal = null
        byTime.clear()
        searchLeft = SEARCH_INPUTS
        missing = 0
    }

    private fun start(codec: MediaCodecAdapter, output: Surface?) {
        val stage = DoviGlStage.create()
        if (stage == null) {
            XrLog.w(COMPONENT, "no IPT to SDR stage; colours stay wrong")
            return
        }
        // Each surface takes one producer: the codec leaves the player's surface before GL connects to it.
        val moved = runCatching { codec.setOutputSurface(stage.input) }
        if (moved.isFailure) {
            XrLog.w(COMPONENT, "decoder refused the stage surface; colours stay wrong", throwable = moved.exceptionOrNull())
            stage.release()
            return
        }
        gl = stage
        missing = 0
        active.incrementAndGet()
        stage.setOutput(output)
        XrLog.i(COMPONENT, "IPT to SDR stage on")
    }

    private fun stop(codec: MediaCodecAdapter, output: Surface?) {
        XrLog.i(COMPONENT, "IPT to SDR stage off: no RPU any more")
        gl?.setOutput(null)
        if (output != null) runCatching { codec.setOutputSurface(output) }
        // D128: after the connect, as in DoviGlStage.setOutput; the decoder is back on the theater's queue.
        if (output != null && output === DoviGlStage.theaterSurface && !XrRuntime.keepQueuedFrames(output)) {
            XrLog.w(COMPONENT, "the theater may lose pictures: no dequeue timeout")
        }
        release()
    }

    private fun readRpu(buffer: DecoderInputBuffer): DoviRpu? {
        val data = buffer.data ?: return null
        if (buffer.isEncrypted) return null
        val n = minOf(tail.size, data.limit())
        val view = data.duplicate()
        view.position(data.limit() - n)
        view.get(tail, 0, n)
        val nal = DoviRpuFinder.find(tail, n) ?: return null
        // Both eyes and most pictures of a scene repeat the RPU: the same object spares the stage a new colour table.
        lastRpu?.takeIf { nal.contentEquals(lastNal) }?.let { return it }
        return runCatching { parser.parse(nal).also { lastRpu = it; lastNal = nal } }.getOrElse {
            if (badRpus++ % 100 == 0L) XrLog.w(COMPONENT, "RPU not readable", "reason" to it.message, "count" to badRpus)
            null
        }
    }

    companion object {
        private const val COMPONENT = "dovi"
        private const val SEARCH_INPUTS = 30
        private const val MAX_MISSING = 120
        private const val MAX_PENDING = 64
        private val active = AtomicInteger(0)

        /** True while a stage draws SDR to the player's surface: its colour info (PQ) then no longer describes the picture. */
        val converting: Boolean get() = active.get() > 0
    }
}

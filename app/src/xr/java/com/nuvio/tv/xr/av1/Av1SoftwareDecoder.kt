package com.nuvio.tv.xr.av1

import android.os.Process
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.DecoderOutputBuffer
import androidx.media3.decoder.VideoDecoderOutputBuffer
import com.nuvio.xr.runtime.av1.Av1Native

/** A decoded frame: [decoderPrivate] is the native one, freed by [release] (any thread, once). */
@UnstableApi
internal class Av1Frame(owner: DecoderOutputBuffer.Owner<VideoDecoderOutputBuffer>) : VideoDecoderOutputBuffer(owner) {
    var bits = 8
    /** 4:2:0 or without colour. */
    var subsampled = false
    var codes = Av1Stream.Codes(2, 2, 2, false)
}

/**
 * dav1d as a Media3 decoder. It has a thread of its own that decodes in advance: a frame comes out some packets after
 * its own, which Media3's SimpleDecoder (one out per one in) does not allow. Frames are not copied.
 */
@UnstableApi
internal class Av1SoftwareDecoder(threads: Int) : Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> {
    private val lock = Object()

    // All guarded by [lock].
    private val freeInputs = ArrayDeque<DecoderInputBuffer>()
    private val queuedInputs = ArrayDeque<DecoderInputBuffer>()
    private val ready = ArrayDeque<Av1Frame>()
    private var dequeuedInput: DecoderInputBuffer? = null
    private var liveFrames = 0
    private var maxFrames = 4
    private var generation = 0
    private var flushing = false
    private var released = false
    private var startTimeUs = C.TIME_UNSET
    private var failure: DecoderException? = null

    // Only the decoder thread.
    private val info = LongArray(Av1Native.INFO_SIZE)
    private var initializationData: List<ByteArray>? = null
    private var headerDue = true
    private var skipped = 0
    private var anyOutput = false
    private var lastSkipped: Av1Frame? = null
    private var errors = 0

    private val thread = Thread({ run(threads) }, "NuvioXR:Av1")

    init {
        repeat(INPUTS) { freeInputs.add(DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)) }
        thread.start()
    }

    /** Decoded frames that wait to be taken. */
    val readyFrames: Int get() = synchronized(lock) { ready.count { !it.isEndOfStream } }

    override fun getName() = "libdav1d"

    override fun setOutputStartTimeUs(outputStartTimeUs: Long) = synchronized(lock) { startTimeUs = outputStartTimeUs }

    override fun dequeueInputBuffer(): DecoderInputBuffer? = synchronized(lock) {
        failure?.let { throw it }
        check(dequeuedInput == null)
        freeInputs.removeFirstOrNull().also { dequeuedInput = it }
    }

    override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) = synchronized(lock) {
        failure?.let { throw it }
        check(inputBuffer === dequeuedInput)
        dequeuedInput = null
        queuedInputs.add(inputBuffer)
        lock.notifyAll()
    }

    override fun dequeueOutputBuffer(): VideoDecoderOutputBuffer? = synchronized(lock) {
        failure?.let { throw it }
        ready.removeFirstOrNull()
    }

    override fun flush() {
        val stale = synchronized(lock) {
            generation++
            flushing = true
            dequeuedInput?.let(::recycle)
            dequeuedInput = null
            queuedInputs.forEach(::recycle)
            queuedInputs.clear()
            lock.notifyAll()
            ready.toList().also { ready.clear() }
        }
        stale.forEach { it.release() }
    }

    override fun release() {
        val stale = synchronized(lock) {
            released = true
            lock.notifyAll()
            ready.toList().also { ready.clear() }
        }
        stale.forEach { it.release() }
        // The thread closes the native decoder itself; frames that are still shown stay valid.
    }

    private fun recycle(input: DecoderInputBuffer) {
        input.clear()
        freeInputs.add(input)
    }

    private fun newFrame() = Av1Frame { frame ->
        val native = frame.decoderPrivate
        frame.decoderPrivate = 0
        if (native != 0L) {
            Av1Native.freeFrame(native)
            synchronized(lock) {
                liveFrames--
                lock.notifyAll()
            }
        }
    }

    private fun run(threads: Int) {
        // dav1d's workers inherit it: below the threads that render the theater and the sound.
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        val decoder = Av1Native.open(threads)
        if (decoder == 0L) return fail("dav1d did not start")
        try {
            while (step(decoder)) Unit
        } catch (error: RuntimeException) {
            fail("dav1d", error)
        } finally {
            lastSkipped?.release()
            Av1Native.close(decoder)
        }
    }

    private fun fail(message: String, cause: Throwable? = null) = synchronized(lock) {
        failure = DecoderException(message, cause)
    }

    private fun step(decoder: Long): Boolean {
        var input: DecoderInputBuffer? = null
        val current = synchronized(lock) {
            while (!released && !flushing && (queuedInputs.isEmpty() || liveFrames >= maxFrames)) lock.wait()
            if (released) return false
            if (flushing) flushing = false else input = queuedInputs.removeFirst()
            generation
        }
        val next = input
        if (next == null) {
            restart(decoder)
            return true
        }
        val end = next.isEndOfStream
        val fine = if (end) finish(decoder, current) else decode(decoder, next, current)
        synchronized(lock) { recycle(next) }
        return fine
    }

    /** For packets that don't follow the ones before. */
    private fun restart(decoder: Long) {
        Av1Native.flush(decoder)
        headerDue = true
        anyOutput = false
        skipped = 0
        errors = 0
        lastSkipped?.release()
        lastSkipped = null
    }

    private fun decode(decoder: Long, input: DecoderInputBuffer, current: Int): Boolean {
        input.format?.initializationData?.let {
            if (it != initializationData) headerDue = true
            initializationData = it
        }
        val header = if (headerDue) Av1Stream.sequenceHeader(initializationData.orEmpty()) else null
        headerDue = false
        val data = input.data ?: return true
        val size = data.limit()
        if (size == 0) return true
        var result = Av1Native.send(decoder, header, data, size, input.timeUs)
        if (result == Av1Native.AGAIN) {
            receiveAll(decoder, current)
            result = Av1Native.send(decoder, header, data, size, input.timeUs)
        }
        // A damaged packet costs its pictures, a stream of them ends the playback.
        if (result != Av1Native.OK) errors++
        if (receiveAll(decoder, current) == Av1Native.ERROR) errors++
        if (errors < MAX_ERRORS) return true
        fail("dav1d can't decode this stream")
        return false
    }

    private fun finish(decoder: Long, current: Int): Boolean {
        Av1Native.send(decoder, null, null, 0, 0)
        var rounds = 0
        while (receiveAll(decoder, current) == Av1Native.ERROR && ++rounds < MAX_ERRORS) Unit
        // A seek behind the last picture shows that one.
        lastSkipped?.let {
            lastSkipped = null
            if (anyOutput) it.release() else {
                skipped--
                deliver(it, current)
            }
        }
        val end = newFrame()
        end.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
        deliver(end, current)
        restart(decoder)
        return true
    }

    /** Takes every frame that is done; how it ended: [Av1Native.AGAIN], [Av1Native.END] or [Av1Native.ERROR]. */
    private fun receiveAll(decoder: Long, current: Int): Int {
        while (true) {
            val result = Av1Native.receive(decoder, info)
            if (result != Av1Native.OK) return result
            errors = 0
            val frame = newFrame()
            frame.init(info[Av1Native.PTS], C.VIDEO_OUTPUT_MODE_SURFACE_YUV, null)
            frame.decoderPrivate = info[Av1Native.FRAME]
            frame.width = info[Av1Native.WIDTH].toInt()
            frame.height = info[Av1Native.HEIGHT].toInt()
            frame.bits = info[Av1Native.BITS].toInt()
            frame.subsampled = info[Av1Native.SUBSAMPLED] != 0L
            frame.codes = Av1Stream.Codes(info[Av1Native.PRIMARIES].toInt(), info[Av1Native.TRANSFER].toInt(),
                info[Av1Native.MATRIX].toInt(), info[Av1Native.FULL_RANGE] != 0L)
            val early = synchronized(lock) {
                liveFrames++
                maxFrames = Av1Stream.framesAhead(frame.width, frame.height, frame.bits)
                startTimeUs != C.TIME_UNSET && frame.timeUs < startTimeUs
            }
            if (early) {
                skipped++
                lastSkipped?.release()
                lastSkipped = frame
            } else {
                anyOutput = true
                deliver(frame, current)
            }
        }
    }

    private fun deliver(frame: Av1Frame, current: Int) {
        val wanted = synchronized(lock) {
            (current == generation && !released).also {
                if (it) {
                    frame.skippedOutputBufferCount = skipped
                    ready.add(frame)
                }
            }
        }
        if (wanted) skipped = 0 else frame.release()
    }

    private companion object {
        const val INPUTS = 8
        const val MAX_ERRORS = 60
    }
}

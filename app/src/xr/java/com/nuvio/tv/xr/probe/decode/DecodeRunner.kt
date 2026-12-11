package com.nuvio.tv.xr.probe.decode

import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * One MediaCodec decode pass over a local file, no display: output goes to an [ImageReader] (PRIVATE format, images
 * closed as soon as they arrive, i.e. a consumer that is never the bottleneck), or to ByteBuffers if that fails.
 *
 * - [PassMode.UNPACED]: input fed and output released as fast as the decoder goes → raw throughput.
 * - [PassMode.PACED]: like a player's renderer: output frame i is due at `firstOutput + i / targetFps`; frames that
 *   arrive more than one frame interval late are dropped (released with render=false), the rest are held until due.
 *
 * Short files loop (seek to 0, timestamps offset) until the frame/time budget is used. Synchronous codec API on the
 * calling (worker) thread.
 */
class DecodeRunner(private val cancelled: AtomicBoolean) {

    data class Config(
        val file: File,
        val codecName: String,
        val hardware: Boolean,
        val mode: PassMode,
        val targetFps: Double?,
        val purpose: String,
        val maxFrames: Int,
        val minFrames: Int,
        val maxMs: Long,
    )

    fun run(cfg: Config): PassResult {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var reader: ImageReader? = null
        var readerThread: HandlerThread? = null
        val outputs = LongArray(cfg.maxFrames + 16)
        var outCount = 0
        var framesIn = 0
        var rendered = 0
        var dropped = 0
        var maxLateNs = 0L
        var loops = 0
        var stopReason = "eos"
        var error: String? = null
        var createMs: Double? = null
        var outputName = "imagereader"
        val outputFormat = LinkedHashMap<String, String>()
        var startNs = SystemClock.elapsedRealtimeNanos()
        var endNs = startNs
        try {
            extractor.setDataSource(cfg.file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return failed(cfg, "no video track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            val frameUs = format.frameDurationUs()

            val t0 = SystemClock.elapsedRealtimeNanos()
            val c = MediaCodec.createByCodecName(cfg.codecName)
            codec = c
            val surface = runCatching {
                val thread = HandlerThread("probe-g-reader").also { it.start() }
                readerThread = thread
                val r = ImageReader.newInstance(width, height, ImageFormat.PRIVATE, 6)
                r.setOnImageAvailableListener({ rd -> runCatching { rd.acquireNextImage()?.close() } }, Handler(thread.looper))
                reader = r
                r.surface
            }.getOrNull()
            if (surface == null) outputName = "bytebuffer"
            try {
                c.configure(format, surface, null, 0)
            } catch (e: Exception) {
                if (surface == null) throw e
                // Some decoders refuse a PRIVATE ImageReader surface: retry with ByteBuffer output.
                c.reset()
                outputName = "bytebuffer"
                c.configure(format, null, null, 0)
            }
            c.start()
            createMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
            startNs = SystemClock.elapsedRealtimeNanos()
            val deadlineNs = startNs + cfg.maxMs * 1_000_000
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var ptsOffsetUs = 0L
            var lastPtsUs = 0L
            var firstOutNs = 0L
            var lastProgressNs = startNs
            val frameNs = cfg.targetFps?.let { (1e9 / it).toLong() } ?: 0L
            val outputTarget = cfg.maxFrames

            loop@ while (true) {
                if (cancelled.get()) { stopReason = "cancelled"; break }
                val now = SystemClock.elapsedRealtimeNanos()
                if (now > deadlineNs) { stopReason = "time"; break }
                if (now - lastProgressNs > STALL_NS) { stopReason = "stall"; error = "no output for ${STALL_NS / 1_000_000} ms"; break }

                if (!inputDone) {
                    val inIndex = c.dequeueInputBuffer(0)
                    if (inIndex >= 0) {
                        val buf = c.getInputBuffer(inIndex)!!
                        var size = extractor.readSampleData(buf, 0)
                        if (size < 0 && outCount < cfg.minFrames && framesIn > 0) {
                            // Short file: loop from the start; keep timestamps increasing.
                            loops++
                            ptsOffsetUs = lastPtsUs + frameUs
                            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            size = extractor.readSampleData(buf, 0)
                        }
                        if (size < 0) {
                            c.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime + ptsOffsetUs
                            lastPtsUs = maxOf(lastPtsUs, pts)
                            val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            c.queueInputBuffer(inIndex, 0, size, pts, flags)
                            framesIn++
                            extractor.advance()
                        }
                    }
                }

                val outIndex = c.dequeueOutputBuffer(info, if (inputDone) 5_000 else 1_000)
                when {
                    outIndex >= 0 -> {
                        val t = SystemClock.elapsedRealtimeNanos()
                        lastProgressNs = t
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size > 0 || (outputName == "imagereader" && !eos)) {
                            if (outCount == 0) firstOutNs = t
                            var render = true
                            if (cfg.mode == PassMode.PACED && frameNs > 0) {
                                val due = firstOutNs + outCount * frameNs
                                val late = t - due
                                if (late > frameNs) {
                                    render = false
                                    dropped++
                                    maxLateNs = maxOf(maxLateNs, late)
                                } else {
                                    if (late > 0) maxLateNs = maxOf(maxLateNs, late)
                                    sleepUntil(due)
                                }
                            }
                            c.releaseOutputBuffer(outIndex, render && outputName == "imagereader")
                            if (render) rendered++
                            if (outCount < outputs.size) outputs[outCount] = SystemClock.elapsedRealtimeNanos()
                            outCount++
                            if (outCount >= outputTarget) { stopReason = "frames"; break@loop }
                        } else {
                            c.releaseOutputBuffer(outIndex, false)
                        }
                        if (eos) { stopReason = "eos"; break@loop }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        lastProgressNs = SystemClock.elapsedRealtimeNanos()
                        outputFormat.clear()
                        outputFormat.putAll(describe(c.outputFormat))
                    }
                }
            }
            endNs = SystemClock.elapsedRealtimeNanos()
        } catch (e: MediaCodec.CodecException) {
            endNs = SystemClock.elapsedRealtimeNanos()
            stopReason = "error"
            error = "CodecException ${e.diagnosticInfo} transient=${e.isTransient} recoverable=${e.isRecoverable}: ${e.message}"
        } catch (e: Throwable) {
            endNs = SystemClock.elapsedRealtimeNanos()
            stopReason = "error"
            error = "${e.javaClass.simpleName}: ${e.message}"
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { reader?.close() }
            runCatching { readerThread?.quitSafely() }
            runCatching { extractor.release() }
        }
        val times = outputs.copyOf(minOf(outCount, outputs.size))
        return PassResult(
            codec = cfg.codecName,
            hardware = cfg.hardware,
            mode = cfg.mode,
            targetFps = cfg.targetFps,
            purpose = cfg.purpose,
            output = outputName,
            createMs = createMs,
            framesIn = framesIn,
            framesOut = outCount,
            rendered = rendered,
            dropped = dropped,
            maxLateMs = if (cfg.mode == PassMode.PACED) maxLateNs / 1e6 else null,
            loops = loops,
            stopReason = stopReason,
            stats = ThroughputStats.compute(startNs, times, endNs),
            outputFormat = outputFormat,
            error = error,
        )
    }

    private fun failed(cfg: Config, message: String) = PassResult(
        cfg.codecName, cfg.hardware, cfg.mode, cfg.targetFps, cfg.purpose, "none", null, 0, 0, 0, 0, null, 0, "error",
        null, error = message,
    )

    private fun sleepUntil(deadlineNs: Long) {
        while (true) {
            val remaining = deadlineNs - SystemClock.elapsedRealtimeNanos()
            if (remaining <= 0 || cancelled.get()) return
            LockSupport.parkNanos(remaining)
        }
    }

    companion object {
        private const val STALL_NS = 5_000_000_000L

        fun MediaFormat.frameDurationUs(): Long {
            val fps = runCatching { if (containsKey(MediaFormat.KEY_FRAME_RATE)) getNumber(MediaFormat.KEY_FRAME_RATE) else null }
                .getOrNull()?.toDouble()
            return if (fps != null && fps > 0) (1e6 / fps).toLong() else 33_333L
        }

        private fun MediaFormat.getNumber(key: String): Number? =
            runCatching { getInteger(key) as Number }.recoverCatching { getFloat(key) }.getOrNull()

        /** The interesting keys of a MediaFormat as strings (width, height, color, crop, HDR, ...). */
        fun describe(format: MediaFormat): Map<String, String> {
            val keys = listOf(
                MediaFormat.KEY_MIME, MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT, "stride", "slice-height",
                MediaFormat.KEY_COLOR_FORMAT, MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_TRANSFER,
                MediaFormat.KEY_COLOR_RANGE, "crop-left", "crop-top", "crop-right", "crop-bottom",
                MediaFormat.KEY_FRAME_RATE, MediaFormat.KEY_PROFILE, MediaFormat.KEY_LEVEL, "hdr-static-info",
            )
            val out = LinkedHashMap<String, String>()
            for (key in keys) {
                if (!format.containsKey(key)) continue
                val value = runCatching { format.getInteger(key).toString() }
                    .recoverCatching { format.getFloat(key).toString() }
                    .recoverCatching { format.getLong(key).toString() }
                    .recoverCatching { format.getString(key) ?: "" }
                    .recoverCatching { format.getByteBuffer(key)?.let { "bytes:${it.remaining()}" } ?: "" }
                    .getOrNull()
                if (value != null) out[key] = value
            }
            return out
        }
    }
}

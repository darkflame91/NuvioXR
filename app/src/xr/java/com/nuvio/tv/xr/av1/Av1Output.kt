package com.nuvio.tv.xr.av1

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import androidx.media3.common.util.UnstableApi
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.av1.Av1Native
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Turns decoded frames into R'G'B' buffers of the player's surface, on a thread of its own, and sends each with its
 * release time, as MediaCodec does. R'G'B' because Android has no way to tell the GPU the matrix and range of a YUV
 * buffer written by the CPU; ten bits per colour keep HDR (for the theater still PQ or HLG) without banding.
 */
@UnstableApi
internal class Av1Output {
    private class Job(val frame: Av1Frame, val surface: Surface, val releaseNs: Long, val colour: Av1Stream.Colour, inWindow: Boolean) {
        // The Quest draws the window with 720 lines, so above 1440p half the picture is still more than enough.
        private val part = if (inWindow && frame.subsampled && frame.width > 2560) 2 else 1
        val width = frame.width / part
        val height = frame.height / part
    }

    private val thread = HandlerThread("NuvioXR:Av1Out", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val jobs = ArrayDeque<Job>()

    // Only the output thread.
    private var window = 0L
    private var target: Surface? = null
    private var width = 0
    private var height = 0
    private var dataSpace = 0
    private var tenBit = true
    private var drewOnce = false
    private var failures = 0

    // Statistics since the last take; guarded by [jobs].
    private var lost = 0
    private var drawn = 0
    private var drawNs = 0L

    /** Takes over [frame]. When the surface takes no buffers in time, the oldest waiting frame is dropped. */
    fun show(frame: Av1Frame, surface: Surface, releaseNs: Long, colour: Av1Stream.Colour, inWindow: Boolean) {
        val dropped = synchronized(jobs) {
            jobs.add(Job(frame, surface, releaseNs, colour, inWindow))
            if (jobs.size > MAX_WAITING) jobs.removeFirst().also { lost++ } else null
        }
        dropped?.frame?.release()
        handler.post(::drawNext)
    }

    /** After this returns the surface is free for another producer (unless it blocks its buffers for too long). */
    fun detach() {
        dropWaiting()
        val done = CountDownLatch(1)
        if (handler.post { close(); done.countDown() }) done.await(DETACH_MS, TimeUnit.MILLISECONDS)
    }

    fun release() {
        detach()
        thread.quitSafely()
    }

    fun dropWaiting() {
        val waiting = synchronized(jobs) { jobs.toList().also { jobs.clear() } }
        waiting.forEach { it.frame.release() }
    }

    class Counts(val lost: Int, val drawn: Int, val drawNs: Long)

    fun takeCounts(): Counts = synchronized(jobs) {
        Counts(lost, drawn, drawNs).also { lost = 0; drawn = 0; drawNs = 0 }
    }

    private fun drawNext() {
        val job = synchronized(jobs) { jobs.removeFirstOrNull() } ?: return
        var ns = System.nanoTime()
        val result = draw(job)
        ns = System.nanoTime() - ns
        job.frame.release()
        synchronized(jobs) {
            if (result == Av1Native.OK) {
                drawn++
                drawNs += ns
            } else {
                lost++
            }
        }
        // A surface that is gone, or whose buffers all wait to be shown.
        if (result != Av1Native.OK && failures++ % LOG_EVERY == 0) XrLog.w("av1", "frame not shown", "result" to result, "failures" to failures)
    }

    private fun draw(job: Job): Int {
        if (!open(job)) return Av1Native.NO_BUFFER
        val result = Av1Native.draw(window, job.frame.decoderPrivate, job.colour.matrix, job.frame.codes.fullRange, job.colour.tone, job.releaseNs)
        if (result == Av1Native.OK || !tenBit || drewOnce) {
            drewOnce = drewOnce || result == Av1Native.OK
            return result
        }
        // For devices that don't take ten bits per colour.
        XrLog.w("av1", "output with 8 bits", "result" to result)
        tenBit = false
        close()
        return draw(job)
    }

    private fun open(job: Job): Boolean {
        if (window != 0L && target === job.surface && width == job.width && height == job.height && dataSpace == job.colour.dataSpace) return true
        close()
        if (!job.surface.isValid) return false
        width = job.width
        height = job.height
        dataSpace = job.colour.dataSpace
        target = job.surface
        window = try {
            Av1Native.openWindow(job.surface, width, height, tenBit, dataSpace)
        } catch (error: IllegalArgumentException) { // released in between
            0L
        }
        XrLog.i("av1", "output", "size" to "${width}x$height", "tenBit" to tenBit, "dataSpace" to "0x%08x".format(dataSpace),
            "matrix" to job.colour.matrix, "open" to (window != 0L))
        return window != 0L
    }

    private fun close() {
        if (window != 0L) Av1Native.closeWindow(window)
        window = 0L
        target = null
    }

    private companion object {
        const val MAX_WAITING = 6
        const val DETACH_MS = 500L
        const val LOG_EVERY = 100
    }
}

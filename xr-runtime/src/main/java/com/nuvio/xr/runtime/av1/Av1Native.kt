package com.nuvio.xr.runtime.av1

import android.view.Surface
import com.nuvio.xr.runtime.XrLog
import java.nio.ByteBuffer

/**
 * dav1d out of the `libavcodec.so` that the app ships for mpv, loaded at run time by `libnuvio_av1.so`. Handles are
 * native pointers; the caller frees them once.
 */
object Av1Native {
    const val OK = 0
    /** Send: take the decoded frames first. Receive: more input is needed. */
    const val AGAIN = 1
    const val END = 2
    const val ERROR = 3

    /** Fields of [receive]'s array. */
    const val FRAME = 0
    const val PTS = 1
    const val WIDTH = 2
    const val HEIGHT = 3
    const val BITS = 4
    const val PRIMARIES = 5
    const val TRANSFER = 6
    const val MATRIX = 7
    const val FULL_RANGE = 8
    /** 4:2:0 or without colour. */
    const val SUBSAMPLED = 9
    const val INFO_SIZE = 10

    /** Loads the libraries at the first use. False when they are missing or of another version than this code knows. */
    val available: Boolean by lazy {
        val reason = try {
            System.loadLibrary("nuvio_av1")
            nativeUnavailable()
        } catch (error: LinkageError) {
            error.javaClass.simpleName
        }
        if (reason == null) XrLog.i("av1", "software decoder ready") else XrLog.w("av1", "no software decoder", "reason" to reason)
        reason == null
    }

    /** 0 on failure. The worker threads inherit the calling thread's priority. */
    fun open(threads: Int): Long = nativeOpen(threads)
    fun close(decoder: Long) = nativeClose(decoder)
    fun flush(decoder: Long) = nativeFlush(decoder)

    /** [data]: a direct buffer read from 0 to [size], null at the end of the stream. [header]: put in front of it. */
    fun send(decoder: Long, header: ByteArray?, data: ByteBuffer?, size: Int, pts: Long): Int =
        nativeSend(decoder, header, data, size, pts)

    fun receive(decoder: Long, info: LongArray): Int = nativeReceive(decoder, info)
    fun freeFrame(frame: Long) = nativeFreeFrame(frame)

    /** Results of [draw]. */
    const val NO_BUFFER = 1
    const val WRONG_BUFFER = 2

    const val TONE_KEEP = 0
    const val TONE_PQ = 1
    const val TONE_HLG = 2

    /** [surface] as a target for frames of one size (theirs, or half of it for 4:2:0 frames), 0 on failure; [closeWindow] leaves it to another producer. */
    fun openWindow(surface: Surface, width: Int, height: Int, tenBit: Boolean, dataSpace: Int): Long =
        nativeOpenWindow(surface, width, height, tenBit, dataSpace)
    fun closeWindow(window: Long) = nativeCloseWindow(window)

    /**
     * Shows [frame] at [timestampNs]; waits for a free buffer. [matrix]: H.273 matrix coefficients. [tone]: [TONE_KEEP], or
     * what HDR is converted from to sRGB. [OK], [NO_BUFFER] or [WRONG_BUFFER].
     */
    fun draw(window: Long, frame: Long, matrix: Int, fullRange: Boolean, tone: Int, timestampNs: Long): Int =
        nativeDraw(window, frame, matrix, fullRange, tone, timestampNs)

    @JvmStatic private external fun nativeUnavailable(): String?
    @JvmStatic private external fun nativeOpen(threads: Int): Long
    @JvmStatic private external fun nativeClose(decoder: Long)
    @JvmStatic private external fun nativeFlush(decoder: Long)
    @JvmStatic private external fun nativeSend(decoder: Long, prefix: ByteArray?, data: ByteBuffer?, size: Int, pts: Long): Int
    @JvmStatic private external fun nativeReceive(decoder: Long, info: LongArray): Int
    @JvmStatic private external fun nativeFreeFrame(frame: Long)
    @JvmStatic private external fun nativeOpenWindow(surface: Surface, width: Int, height: Int, tenBit: Boolean, dataSpace: Int): Long
    @JvmStatic private external fun nativeCloseWindow(window: Long)
    @JvmStatic private external fun nativeDraw(window: Long, frame: Long, matrix: Int, fullRange: Boolean, tone: Int, timestampNs: Long): Int
}

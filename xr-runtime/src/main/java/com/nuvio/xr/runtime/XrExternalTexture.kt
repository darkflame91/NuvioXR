package com.nuvio.xr.runtime

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.util.concurrent.atomic.AtomicInteger

/**
 * A `GL_TEXTURE_EXTERNAL_OES` texture owned by the render thread, exposed as a [Surface] that any producer can draw
 * into: MediaCodec/ExoPlayer video, mpv, or a VirtualDisplay hosting a UI panel. Created with
 * [XrImmersiveSession.createExternalTexture]; show it with an [XrQuad] of [XrQuad.Content.EXTERNAL_TEXTURE].
 *
 * Frame flow: the producer queues a buffer → [onFrameAvailable] fires on the shared "NuvioXR-tex" thread → the render
 * thread latches the newest buffer at the start of its next frame (`updateTexImage`) and reports it as a [Latch] in
 * [XrImmersiveSession.FrameListener]. A SurfaceTexture holds one current image, so buffers that arrive faster than
 * the render loop latches them are consumed and only the newest is shown ([Latch.framesConsumed] > 1).
 *
 * Released on the render thread when the session ends: producers must detach (e.g. `player.clearVideoSurface`)
 * before the session closes.
 */
class XrExternalTexture internal constructor(val id: Int, glName: Int, width: Int, height: Int) {

    /** A frame latched on the render thread. Times are System.nanoTime() / CLOCK_MONOTONIC. */
    data class Latch(
        val textureId: Int,
        /** SurfaceTexture timestamp of the latched buffer (for MediaCodec: the release time ExoPlayer scheduled). */
        val timestampNs: Long,
        /** When the producer's newest buffer arrived (onFrameAvailable). */
        val arrivalNs: Long,
        val latchNs: Long,
        /** Predicted display time of the XR frame that will show it. */
        val displayNs: Long,
        val framesConsumed: Int,
    )

    val surfaceTexture: SurfaceTexture = SurfaceTexture(glName)
    val surface: Surface
    private val pending = AtomicInteger(0)
    @Volatile private var lastArrivalNs = 0L
    @Volatile var released: Boolean = false
        private set

    /** Optional: called on the "NuvioXR-tex" thread whenever the producer queues a buffer. */
    @Volatile var onFrameAvailable: ((arrivalNs: Long) -> Unit)? = null

    /** Total buffers consumed by the render thread. */
    @Volatile var framesLatched: Long = 0
        private set

    private val transform = FloatArray(16)

    init {
        if (width > 0 && height > 0) surfaceTexture.setDefaultBufferSize(width, height)
        surfaceTexture.setOnFrameAvailableListener({
            val now = System.nanoTime()
            lastArrivalNs = now
            pending.incrementAndGet()
            onFrameAvailable?.invoke(now)
        }, frameHandler)
        surface = Surface(surfaceTexture)
    }

    /** Render thread: consumes queued buffers (keeping the newest) and returns what was latched, or null. */
    internal fun latch(displayNs: Long, apply: (transform: FloatArray, timestampNs: Long) -> Unit): Latch? {
        if (released) return null
        val count = pending.getAndSet(0)
        if (count <= 0) return null
        try {
            repeat(count) { surfaceTexture.updateTexImage() }
        } catch (error: RuntimeException) {
            XrLog.w("texture", "updateTexImage failed", "id" to id, throwable = error)
            return null
        }
        surfaceTexture.getTransformMatrix(transform)
        val timestamp = surfaceTexture.timestamp
        apply(transform, timestamp)
        framesLatched += count
        return Latch(id, timestamp, lastArrivalNs, System.nanoTime(), displayNs, count)
    }

    /** Render thread, at session end. */
    internal fun release() {
        if (released) return
        released = true
        surfaceTexture.setOnFrameAvailableListener(null)
        surface.release()
        surfaceTexture.release()
    }

    private companion object {
        /** Frame-available callbacks on their own thread: precise arrival times, independent of a busy main thread. */
        val frameHandler: Handler by lazy {
            val thread = HandlerThread("NuvioXR-tex").apply { start() }
            Handler(thread.looper)
        }
    }
}

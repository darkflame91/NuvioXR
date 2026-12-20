package com.nuvio.xr.runtime

/**
 * P4.3 (ARCHITECTURE-render-mvstereo.md MV3): eye tags of recent video frames by the timestamp the producer gives the
 * buffer (for MediaCodec: the release time ExoPlayer passes to `releaseOutputBuffer`, which `SurfaceTexture` reports).
 * The player glue writes a tag right before each frame is released (playback thread); the render thread looks the
 * latched buffer up. Pure and JVM-tested; small and synchronized (one write and a few reads per frame).
 */
class EyeTagRing(private val capacity: Int = DEFAULT_CAPACITY) {
    private val times = LongArray(capacity)
    private val eyes = IntArray(capacity) { NONE }
    private var next = 0
    private var size = 0

    /** True once any frame was tagged (until [clear]). */
    @Volatile var hasTags: Boolean = false
        private set

    /** Remembers that the buffer with [timestampNs] shows [eye] ([LEFT] or [RIGHT]; anything else is ignored). */
    @Synchronized
    fun put(timestampNs: Long, eye: Int) {
        if (eye != LEFT && eye != RIGHT) return
        times[next] = timestampNs
        eyes[next] = eye
        next = (next + 1) % capacity
        if (size < capacity) size++
        hasTags = true
    }

    /** The eye of the buffer with [timestampNs] (newest match first), or [NONE] when it was not tagged. */
    @Synchronized
    fun eyeOf(timestampNs: Long): Int {
        var i = next
        repeat(size) {
            i = (i - 1 + capacity) % capacity
            if (times[i] == timestampNs) return eyes[i]
        }
        return NONE
    }

    @Synchronized
    fun clear() {
        size = 0
        next = 0
        hasTags = false
    }

    companion object {
        const val NONE = -1
        const val LEFT = 0
        const val RIGHT = 1
        const val DEFAULT_CAPACITY = 64
    }
}

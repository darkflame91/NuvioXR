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
    private val pairs = LongArray(capacity) { NO_PAIR }
    private var next = 0
    private var size = 0

    /** True once any frame was tagged (until [clear]). */
    @Volatile var hasTags: Boolean = false
        private set

    /** One released frame: the [pair] (source picture, [EyePairTagger]) is the same for both of its eyes. */
    data class Tag(val timestampNs: Long, val eye: Int, val pair: Long)

    /** Remembers that the buffer with [timestampNs] shows [eye] ([LEFT] or [RIGHT]; anything else is ignored). */
    @Synchronized
    fun put(timestampNs: Long, eye: Int, pair: Long = NO_PAIR) {
        if (eye != LEFT && eye != RIGHT) return
        times[next] = timestampNs
        pairs[next] = pair
        eyes[next] = eye
        next = (next + 1) % capacity
        if (size < capacity) size++
        hasTags = true
    }

    /** BL18: the player seeked, so the last frame's other eye does not come any more ([tagAfter] answers [BROKEN]). */
    @Synchronized
    fun breakPair() {
        if (size == 0 || pairs[(next - 1 + capacity) % capacity] == BROKEN) return
        put(Long.MIN_VALUE, LEFT, BROKEN)
    }

    /** The eye of the buffer with [timestampNs] (newest match first), or [NONE] when it was not tagged. */
    @Synchronized
    fun eyeOf(timestampNs: Long): Int = indexOf(timestampNs).let { if (it >= 0) eyes[it] else NONE }

    /** The tag of the buffer with [timestampNs] (newest match first), or null when it was not tagged. */
    @Synchronized
    fun tagOf(timestampNs: Long): Tag? = indexOf(timestampNs).let { if (it >= 0) tagAt(it) else null }

    /** The tag of the frame released right after the one with [timestampNs]; null if unknown or none yet. */
    @Synchronized
    fun tagAfter(timestampNs: Long): Tag? {
        val i = indexOf(timestampNs)
        if (i < 0) return null
        val after = (i + 1) % capacity
        return if (after == next) null else tagAt(after)
    }

    private fun tagAt(i: Int) = Tag(times[i], eyes[i], pairs[i])

    private fun indexOf(timestampNs: Long): Int {
        var i = next
        repeat(size) {
            i = (i - 1 + capacity) % capacity
            if (times[i] == timestampNs) return i
        }
        return -1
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
        const val NO_PAIR = -1L
        /** The [Tag.pair] of a seek's mark; no buffer has it. */
        const val BROKEN = -2L
        const val DEFAULT_CAPACITY = 64
    }
}

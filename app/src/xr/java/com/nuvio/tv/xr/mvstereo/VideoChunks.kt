package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi

/**
 * HF23: where the samples of an MP4's video track lie, taken from the boxes on their way into `Mp4Extractor` (it reads
 * each one with a single `readFully` behind the box's 8-byte header). [ScatteredReads] uses it to fetch the other
 * tracks' bytes without the video between them. Empty when the boxes came another way: nothing depends on it.
 */
@UnstableApi
internal class VideoChunks {
    /** Stretches of video, ascending; chunks that follow each other are one. */
    private var starts = LongArray(0)
    private var ends = LongArray(0)

    private var video = false
    private var chunkCount = 0
    private var offsets: LongArray? = null
    private var perChunk: ParsableByteArray? = null
    private var sizes: ParsableByteArray? = null

    /** `data[offset, offset + length)` was just read into an array that may start with the box header. */
    fun onRead(data: ByteArray, offset: Int, length: Int) {
        if (offset != HEADER || length < 8) return
        val type = ParsableByteArray(data, HEADER).run { setPosition(4); readInt() }
        val box = { ParsableByteArray(data.copyOfRange(offset + 4, offset + length)) }  // without version and flags
        when (type) {
            TKHD -> {  // the next track
                video = false
                forget()
            }
            // Other `hdlr` boxes may follow in the same track (QuickTime data handler, metadata).
            HDLR -> if (length >= 12 && box().run { skipBytes(4); readInt() } == VIDE) video = true
            STSC -> if (video) perChunk = box()
            STSZ -> if (video) sizes = box()
            STCO, CO64 -> if (video) offsets = box().run {
                val size = if (type == STCO) 4 else 8
                val n = readInt()
                if (n in 0..bytesLeft() / size) LongArray(n) { if (type == STCO) readUnsignedInt() else readLong() } else null
            }
        }
        val o = offsets ?: return
        val c = perChunk ?: return
        val s = sizes ?: return
        forget()
        // A cover picture is a video track too: the longest one is the film.
        if (o.size > chunkCount) runCatching { build(o, c, s) }
    }

    private fun forget() {
        offsets = null
        perChunk = null
        sizes = null
    }

    private fun build(offsets: LongArray, perChunk: ParsableByteArray, sizes: ParsableByteArray) {
        val fixed = sizes.readInt()
        var samples = sizes.readInt()
        val lengths = LongArray(offsets.size)
        var entries = perChunk.readInt()
        var count = 0
        var next = 1  // the chunk (from 1) from which the next entry counts
        var following = 0
        fun entry() {
            count = following
            if (entries-- > 0) {
                next = perChunk.readInt()
                following = perChunk.readInt()
                perChunk.skipBytes(4)
            } else {
                next = Int.MAX_VALUE
            }
        }
        entry()
        for (chunk in offsets.indices) {
            while (chunk + 1 >= next) entry()
            var n = minOf(count, samples)
            samples -= n
            while (n-- > 0) lengths[chunk] += if (fixed != 0) fixed.toLong() else sizes.readInt().toLong()
        }
        val ascending = (1 until offsets.size).all { offsets[it - 1] <= offsets[it] }
        val order = if (ascending) offsets.indices else offsets.indices.sortedBy { offsets[it] }
        val from = LongArray(offsets.size)
        val to = LongArray(offsets.size)
        var last = -1
        for (i in order) {
            if (last >= 0 && offsets[i] <= to[last]) {
                to[last] = maxOf(to[last], offsets[i] + lengths[i])
            } else {
                last++
                from[last] = offsets[i]
                to[last] = offsets[i] + lengths[i]
            }
        }
        chunkCount = offsets.size
        starts = from.copyOf(last + 1)
        ends = to.copyOf(last + 1)
    }

    /** The last stretch that starts at or before [position]; -1 = none. */
    private fun before(position: Long) = starts.binarySearch(position).let { if (it < 0) -it - 2 else it }

    fun isVideo(position: Long) = before(position).let { it >= 0 && position < ends[it] }

    /** The bytes around [position] that are not video, with its open ends at 0 and `Long.MAX_VALUE`; null = unknown, or video. */
    fun gapAt(position: Long): LongRange? {
        if (starts.isEmpty() || isVideo(position)) return null
        val i = before(position)
        return (if (i < 0) 0 else ends[i]) until (starts.getOrNull(i + 1) ?: Long.MAX_VALUE)
    }

    /** Whether it is known that there is no video from [from] up to [to]. */
    fun noneIn(from: Long, to: Long) = gapAt(from)?.let { it.last >= to - 1 } == true

    private companion object {
        const val HEADER = 8
        const val TKHD = 0x746b6864
        const val HDLR = 0x68646c72
        const val VIDE = 0x76696465
        const val STSC = 0x73747363
        const val STSZ = 0x7374737a
        const val STCO = 0x7374636f
        const val CO64 = 0x636f3634
    }
}

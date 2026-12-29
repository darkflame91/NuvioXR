package com.nuvio.xr.bitstream.disc

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

/** Opens byte ranges of a disc image. Every call is one request when the image is on a server. */
interface RangeOpener {
    /** Size of the image in bytes, or -1 while it is unknown. May become known after the first [open]. */
    val imageSize: Long

    /** The [length] bytes of the image from [offset]; the stream may end early only at the end of the image. */
    @Throws(IOException::class)
    fun open(offset: Long, length: Long): InputStream
}

/** Random access to a disc image. */
interface ImageReader {
    val imageSize: Long

    /** Fills [length] bytes or throws: [EOFException] past the end of the image. */
    @Throws(IOException::class)
    fun read(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int)
}

/**
 * Block cache over a [RangeOpener] for the parts of a disc image that are small and scattered: volume structures,
 * directories, playlists and clip information. It exists to keep the number of requests low: a miss reads the
 * [missBlocks] blocks around it, and [prefetch] reads known ranges with as few requests as possible. Memory is bounded
 * by [maxBlocks]. Thread-safe; [readCached] never waits for the network.
 */
class BlockCache(
    private val opener: RangeOpener,
    private val blockSize: Int = 128 * 1024,
    private val maxBlocks: Int = 96,
    private val missBlocks: Int = 8,
) : ImageReader {
    init {
        require(blockSize > 0 && missBlocks > 0 && maxBlocks >= 2 * missBlocks)
    }

    private val blocks = object : LinkedHashMap<Long, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>): Boolean = size > maxBlocks
    }
    private val fetchLock = Any()

    /** The requests the current thread may still make, while it is inside [limited]. */
    private val allowance = ThreadLocal<IntArray?>()

    @Volatile
    private var endOfImage = -1L

    override val imageSize: Long get() = opener.imageSize.takeIf { it >= 0 } ?: endOfImage

    /** Bytes [prefetch] may ask for at once without pushing its own first blocks out of the cache. */
    val prefetchLimit: Long get() = maxBlocks.toLong() / 2 * blockSize

    /**
     * Reads the first [length] bytes of the image with one request, but stops after the first block when [accept]
     * refuses it, so probing something that is not a disc image stays cheap. Returns whether it was accepted.
     */
    @Throws(IOException::class)
    fun readHead(length: Int, accept: (ByteArray) -> Boolean): Boolean = synchronized(fetchLock) {
        val count = ((length + blockSize - 1L) / blockSize).coerceIn(1L, maxBlocks.toLong())
        var accepted = false
        fetch(0, count) { index, block ->
            if (index == 0L) accepted = accept(block)
            accepted
        }
        accepted
    }

    override fun read(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int) {
        if (offset < 0 || length < 0) throw IOException("Invalid image position $offset")
        // Cached blocks never wait, so a long walk through a damaged image would not notice that nobody wants it any more.
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        var done = 0
        while (done < length) {
            val position = offset + done
            var copied = readCached(position, buffer, bufferOffset + done, length - done)
            if (copied == 0) {
                fetchMissing(position / blockSize)
                copied = readCached(position, buffer, bufferOffset + done, length - done)
                if (copied == 0) throw EOFException("Position $position is past the end of the image")
            }
            done += copied
        }
    }

    /**
     * Runs [action] with reads on this thread allowed [requests] requests; a read that needs more throws [IOException].
     * For work that is only worth that much, such as something to log. An inner limit replaces the outer one while it
     * runs.
     */
    fun <T> limited(requests: Int, action: () -> T): T {
        val outer = allowance.get()
        allowance.set(intArrayOf(requests))
        try {
            return action()
        } finally {
            allowance.set(outer)
        }
    }

    /** Copies what the cache holds at [offset], up to the end of that block. 0 when it holds nothing there. */
    fun readCached(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        if (offset < 0 || length <= 0) return 0
        val block = synchronized(blocks) { blocks[offset / blockSize] } ?: return 0
        val at = (offset % blockSize).toInt()
        val count = minOf(length, block.size - at)
        if (count <= 0) return 0
        System.arraycopy(block, at, buffer, bufferOffset, count)
        return count
    }

    /**
     * Loads [ranges] (offset to length) that are not cached yet. Neighbours at most [mergeGap] bytes apart share one
     * request. Ask for at most [prefetchLimit] bytes; anything beyond the cache's size is left for later reads.
     */
    @Throws(IOException::class)
    fun prefetch(ranges: List<Pair<Long, Long>>, mergeGap: Long = 1L shl 20) = synchronized(fetchLock) {
        val wanted = sortedSetOf<Long>()
        for ((offset, length) in ranges) {
            if (offset < 0 || length <= 0) continue
            val last = (offset + minOf(length, maxBlocks.toLong() * blockSize) - 1) / blockSize
            for (index in offset / blockSize..last) if (!isCached(index)) wanted += index
            if (wanted.size >= maxBlocks) break
        }
        var start = -1L
        var end = -1L
        var budget = maxBlocks.toLong()
        fun flush() {
            val count = minOf(end - start + 1, budget)
            if (start >= 0 && count > 0) fetch(start, count) { _, _ -> true }
            budget -= maxOf(count, 0)
        }
        for (index in wanted) {
            if (start >= 0 && (index - end - 1) * blockSize <= mergeGap) {
                end = index
            } else {
                flush()
                start = index
                end = index
            }
        }
        flush()
    }

    private fun isCached(index: Long) = synchronized(blocks) { blocks.containsKey(index) }

    private fun fetchMissing(index: Long) = synchronized(fetchLock) {
        // Another thread may have loaded it while this one waited for the lock.
        if (!isCached(index)) {
            allowance.get()?.let { if (it[0]-- <= 0) throw IOException("No request left for block $index") }
            // The whole aligned group around it: directories are read in no particular direction.
            val group = index - index % missBlocks
            var first = index
            while (first > group && !isCached(first - 1)) first--
            var end = index + 1
            while (end < group + missBlocks && !isCached(end)) end++
            fetch(first, end - first) { _, _ -> true }
        }
    }

    /** One request for [count] blocks from block [first]; [keepGoing] sees each block and may stop early. */
    private fun fetch(first: Long, count: Long, keepGoing: (Long, ByteArray) -> Boolean) {
        val offset = first * blockSize
        val size = imageSize
        if (size in 0..offset) return
        val length = if (size >= 0) minOf(count * blockSize, size - offset) else count * blockSize
        opener.open(offset, length).use { input ->
            var done = 0L
            var index = first
            while (done < length) {
                val want = minOf(blockSize.toLong(), length - done).toInt()
                var block = ByteArray(want)
                var got = 0
                while (got < want) {
                    val n = input.read(block, got, want - got)
                    if (n < 0) break
                    got += n
                }
                if (got < want) {
                    // A server that ends early must not look like a shorter image, which would be cached as the truth.
                    // The first answer may have told the size, and this may be all there is.
                    if (imageSize > offset + done + got) throw EOFException("The image ended early at ${offset + done + got}")
                    endOfImage = offset + done + got
                    block = block.copyOf(got)
                }
                if (block.isNotEmpty()) synchronized(blocks) { blocks[index] = block }
                if (!keepGoing(index, block) || got < want) return
                done += got
                index++
            }
        }
    }
}

package com.nuvio.xr.bitstream.disc

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Reads [file] from [position] for [length] bytes, straight from the image (P4.5b, notes:ARCHITECTURE-iso I7).
 *
 * A film on a disc is one run of the image, or many runs with something else between them: on a 3D disc the two views
 * alternate every few megabytes. One request covers as many runs as it can: a gap of at most [maxGap] bytes is read and
 * thrown away, or kept in [skipped] when that wants it, which is quicker than a new request. No request is made for
 * bytes that [cache] holds.
 */
class UdfFileStream(
    private val file: UdfFile,
    private val cache: BlockCache?,
    private val opener: RangeOpener,
    private var position: Long,
    length: Long,
    private val maxGap: Long = 8L shl 20,
    private val skipped: SkippedData? = null,
) : Closeable {
    private val end: Long
    private var extent = 0

    private var request: InputStream? = null
    private var requestPosition = 0L
    private var requestEnd = 0L

    init {
        require(position in 0..file.length && length >= 0)
        end = position + minOf(length, file.length - position)
        if (position < file.length && file.inline == null) extent = file.extentAt(position)
    }

    val remaining: Long get() = end - position

    /** At least one byte, or -1 at the end. */
    @Throws(IOException::class)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= end) return -1
        val wanted = minOf(length.toLong(), end - position).toInt()
        val inline = file.inline
        val count = if (inline != null) {
            System.arraycopy(inline, position.toInt(), buffer, offset, wanted)
            wanted
        } else {
            readExtent(buffer, offset, wanted)
        }
        position += count
        return count
    }

    private fun readExtent(buffer: ByteArray, offset: Int, wanted: Int): Int {
        while (position >= file.extentStart(extent) + file.extents[extent].length) extent++
        val current = file.extents[extent]
        val into = position - file.extentStart(extent)
        val count = minOf(wanted.toLong(), current.length - into).toInt()
        if (current.imageOffset == UdfExtent.ZEROS) {
            buffer.fill(0, offset, offset + count)
            return count
        }
        val imageOffset = current.imageOffset + into
        val input = openedAt(imageOffset) ?: run {
            val cached = cache?.readCached(imageOffset, buffer, offset, count) ?: 0
            if (cached > 0) return cached
            openAt(imageOffset, current.length - into)
        }
        val read = input.read(buffer, offset, minOf(count.toLong(), requestEnd - requestPosition).toInt())
        if (read < 0) throw EOFException("The image ended early at $requestPosition")
        moveTo(requestPosition + read)
        return read
    }

    private fun moveTo(imageOffset: Long) {
        requestPosition = imageOffset
        skipped?.reading(this, imageOffset, requestEnd)
    }

    /** The open request, moved on to [imageOffset], or null when it cannot reach it. */
    private fun openedAt(imageOffset: Long): InputStream? {
        val input = request ?: return null
        val gap = imageOffset - requestPosition
        if (gap !in 0..maxGap || imageOffset >= requestEnd) {
            close()
            return null
        }
        if (gap == 0L) return input
        val keep = skipped?.takeIf { it.wanted }
        var piece = ByteArray(minOf(gap, SKIP_BUFFER_BYTES).toInt())
        while (requestPosition < imageOffset) {
            val size = minOf(imageOffset - requestPosition, SKIP_BUFFER_BYTES).toInt()
            if (piece.size != size) piece = ByteArray(size)
            var done = 0
            while (done < size) {
                val read = input.read(piece, done, size - done)
                if (read < 0) throw EOFException("The image ended early at ${requestPosition + done}")
                done += read
            }
            if (keep != null) {
                keep.put(requestPosition, piece)
                piece = ByteArray(size)
            }
            moveTo(requestPosition + size)
        }
        return input
    }

    /** One request from [imageOffset], where [available] bytes of the current extent start, over all runs in reach. */
    private fun openAt(imageOffset: Long, available: Long): InputStream {
        var left = end - position - available
        var until = imageOffset + available + minOf(left, 0L)
        var next = extent + 1
        while (left > 0) {
            val run = file.extents[next++]
            if (run.imageOffset != UdfExtent.ZEROS) {
                if (run.imageOffset - until !in 0..maxGap) break
                until = run.imageOffset + minOf(run.length, left)
            }
            left -= run.length
        }
        val input = opener.open(imageOffset, until - imageOffset)
        request = input
        requestEnd = until
        moveTo(imageOffset)
        return input
    }

    override fun close() {
        val input = request
        request = null
        skipped?.stopped(this)
        input?.close()
    }

    private companion object {
        const val SKIP_BUFFER_BYTES = 64L * 1024
    }
}

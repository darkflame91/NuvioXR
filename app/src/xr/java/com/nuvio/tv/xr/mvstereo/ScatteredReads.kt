package com.nuvio.tv.xr.mvstereo

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.PositionHolder
import com.nuvio.tv.xr.disc.interrupted
import com.nuvio.xr.runtime.XrLog
import java.io.IOException

/**
 * HF17: keeps the video's connection open while a stereo MP4 reads its other tracks.
 *
 * `Mp4Extractor` reads the samples of every track, wanted or not, in file order; when the next one is more than 256 KB
 * away it returns RESULT_SEEK, and the player drops its HTTP request and opens a new one there. A film with a few dozen
 * audio and subtitle tracks that are not well interleaved jumps many times per second of film, each jump costing a
 * redirect, a handshake and a slow start. Here a jump is answered from a short range request of its own (kept in
 * memory, 1 MB, enough for many seconds of an audio track) while the main request stays where it is, at the video. A
 * request of a known length ends by itself, so its connection is used again for the next one.
 *
 * If the video itself goes on somewhere else, the main request moves there (a normal RESULT_SEEK). When a range request
 * fails, everything goes back to the player's own way of reading.
 *
 * Loader thread only, like the extractor.
 */
@UnstableApi
internal class ScatteredReads(private val ranges: RangeSource, private val stats: LoaderStats) {

    /** Reads up to [length] bytes at [position]; fewer only at the end of the file. */
    fun interface RangeSource {
        @Throws(IOException::class)
        fun fetch(position: Long, length: Int): ByteArray
    }

    private class Segment(val position: Long, val data: ByteArray, var lastUse: Long) {
        val end: Long get() = position + data.size
    }

    private val segments = ArrayList<Segment>()
    private var cachedBytes = 0
    private var uses = 0L
    private var side: SideInput? = null
    private var off = false

    /** The extractor reads somewhere else than the main request. */
    val away: Boolean get() = side != null

    /** One [Extractor.read] of [delegate]; [main] is the player's input. [videoBytes]: the video bytes read so far. */
    fun read(delegate: Extractor, main: ExtractorInput, holder: PositionHolder, videoBytes: () -> Long): Int {
        val s = side ?: return delegate.read(main, holder).let { if (it == Extractor.RESULT_SEEK) jump(main, holder) else it }
        s.main = main
        val before = videoBytes()
        val result = try {
            delegate.read(s.input, holder)
        } catch (e: IOException) {
            if (interrupted(e)) throw e  // the load was cancelled
            XrLog.w(COMPONENT, "scattered reads off", "requests" to stats.rangeRequests, "error" to e.javaClass.simpleName)
            off = true
            return moveMain(s.input.position, holder)
        }
        if (result == Extractor.RESULT_SEEK) return jump(main, holder)
        if (result != Extractor.RESULT_CONTINUE) return result
        val at = s.input.position
        when {
            at == main.position -> side = null
            // The video itself continues here and the main request will not come by: it moves.
            videoBytes() != before && !reaches(at, main.position) -> return moveMain(at, holder)
        }
        return Extractor.RESULT_CONTINUE
    }

    /** The player seeked: its next input starts elsewhere. What is in memory stays (positions in the file do not change). */
    fun onSeek() {
        side = null
        off = false  // a range that failed before may work from here
    }

    fun release() {
        side = null
        segments.clear()
        cachedBytes = 0
    }

    private fun moveMain(position: Long, holder: PositionHolder): Int {
        side = null
        holder.position = position
        stats.reopens++
        return Extractor.RESULT_SEEK
    }

    private fun jump(main: ExtractorInput, holder: PositionHolder): Int {
        val target = holder.position
        if (off) return moveMain(target, holder)
        val gap = target - main.position
        side = null
        when {
            gap == 0L -> {}
            segmentAt(target) != null -> side = SideInput(target, main)
            // A short way ahead: read over it, and keep it, because another track's samples may lie there.
            gap in 1..MAX_READ_OVER -> {
                val data = ByteArray(gap.toInt())
                val start = main.position
                main.readFully(data, 0, data.size)
                keep(start, data)
            }
            else -> side = SideInput(target, main)
        }
        return Extractor.RESULT_CONTINUE
    }

    private fun segmentAt(position: Long): Segment? =
        segments.firstOrNull { position >= it.position && position < it.end }?.also { it.lastUse = ++uses }

    /** Whether everything from [from] up to [to] is in memory. */
    private fun reaches(from: Long, to: Long): Boolean {
        var at = from
        while (at < to) at = segments.firstOrNull { at >= it.position && at < it.end }?.end ?: return false
        return at == to
    }

    private fun keep(position: Long, data: ByteArray): Segment {
        val added = Segment(position, data, ++uses)
        segments += added
        cachedBytes += data.size
        while (cachedBytes > MAX_CACHED_BYTES && segments.size > 1) {
            val oldest = segments.filter { it !== added }.minByOrNull { it.lastUse } ?: break
            segments -= oldest
            cachedBytes -= oldest.data.size
        }
        return added
    }

    /** The extractor's input away from the main request: bytes in memory, else the main request where they meet, else a range. */
    private inner class SideInput(position: Long, var main: ExtractorInput) : DataReader {
        private var at = position
        val input: ExtractorInput = DefaultExtractorInput(this, position, main.length)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (main.length != C.LENGTH_UNSET.toLong() && at >= main.length) return C.RESULT_END_OF_INPUT
            var segment = segmentAt(at)
            if (segment == null) {
                val ahead = main.position - at
                if (ahead == 0L) {
                    return main.read(buffer, offset, length).also { if (it > 0) at += it }
                }
                val started = System.nanoTime()
                val data = ranges.fetch(at, if (ahead in 1 until RANGE_BYTES) ahead.toInt() else RANGE_BYTES)
                stats.rangeRequests++
                stats.rangeBytes += data.size
                stats.rangeNs += System.nanoTime() - started
                if (data.isEmpty()) return C.RESULT_END_OF_INPUT
                segment = keep(at, data)
            }
            val from = (at - segment.position).toInt()
            val n = minOf(length, segment.data.size - from)
            System.arraycopy(segment.data, from, buffer, offset, n)
            at += n
            return n
        }
    }

    /** Ranges of the playing stream through the player's own data source; the address after redirects is used again. */
    class Http(private val factory: DataSource.Factory, private val uri: Uri) : RangeSource {
        private var resolved: Uri? = null

        override fun fetch(position: Long, length: Int): ByteArray {
            val known = resolved ?: return fetch(uri, position, length)
            return try {
                fetch(known, position, length)
            } catch (e: IOException) {
                if (interrupted(e)) throw e
                resolved = null  // a link that ran out: ask the addon again
                fetch(uri, position, length)
            }
        }

        private fun fetch(from: Uri, position: Long, length: Int): ByteArray {
            val source = factory.createDataSource()
            try {
                source.open(DataSpec.Builder().setUri(from).setPosition(position).setLength(length.toLong()).build())
                source.uri?.let { resolved = it }
                val data = ByteArray(length)
                var n = 0
                while (n < length) {
                    val read = source.read(data, n, length - n)
                    if (read == C.RESULT_END_OF_INPUT) break
                    n += read
                }
                return if (n == length) data else data.copyOf(n)
            } finally {
                source.close()
            }
        }
    }

    companion object {
        private const val COMPONENT = "mvstereo"
        const val RANGE_BYTES = 1 shl 20
        const val MAX_READ_OVER = 1L shl 20
        const val MAX_CACHED_BYTES = 40 shl 20
    }
}

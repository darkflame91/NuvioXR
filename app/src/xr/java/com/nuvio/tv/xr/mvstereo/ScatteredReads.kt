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
 * memory) while the main request stays where it is, at the video. A request of a known length ends by itself, so its
 * connection is used again for the next one.
 *
 * HF23, how much one request asks for: only what will be read, or the film is downloaded several times over.
 * - No video ([VideoChunks]), and nothing that is in memory.
 * - Each place that is read on from (a [Lane], mostly one track) starts small and then gets what it needs for
 *   [HORIZON] video bytes, at the rate it was read so far, within its share of the memory.
 * - A short stretch between two pieces of video holds one moment of all tracks and is fetched in large pieces.
 * - What was read through is thrown away first.
 *
 * If the video itself goes on somewhere else, the main request moves there (a normal RESULT_SEEK). When a range request
 * fails, everything goes back to the player's own way of reading, and ranges are tried again [RETRY_AFTER] video bytes
 * later (or after a seek); after [MAX_FAILURES] failures in a row, never again.
 *
 * Loader thread only, like the extractor.
 */
@UnstableApi
internal class ScatteredReads(
    private val ranges: RangeSource,
    private val stats: LoaderStats,
    private val chunks: VideoChunks = VideoChunks(),
) {

    /** Reads up to [length] bytes at [position]; fewer only at the end of the file. */
    fun interface RangeSource {
        @Throws(IOException::class)
        fun fetch(position: Long, length: Int): ByteArray
    }

    /** A place that is read on from: since [born] (video bytes read by then) it gave [used] bytes. */
    private class Lane(val born: Long) {
        var used = 0L
        var asked = 0L
    }

    /**
     * [readTo]: how far it was read. [lane]: null for bytes that came with the main request. [shared]: the samples of
     * many tracks, read by turns, so having been read to its end says nothing about the rest.
     */
    private class Segment(val position: Long, val data: ByteArray, var lastUse: Long, val lane: Lane?, val shared: Boolean) {
        var usedAt = 0L  // on the [clock]
        val end: Long get() = position + data.size
        var readTo = position
        val done: Boolean get() = readTo == end && !shared
    }

    /** What was read and thrown away. */
    private val spent = ArrayDeque<LongRange>()

    /** Video bytes read so far: the clock of the lanes. */
    private var clock = 0L

    private val segments = ArrayList<Segment>()
    private var cachedBytes = 0
    /** The last ranges fetched, to count what is fetched twice ([LoaderStats.rangeBytesAgain]). */
    private val fetched = ArrayDeque<LongRange>()
    private var uses = 0L
    private var side: SideInput? = null
    /** Range requests that failed since the last one that worked, and the [clock] from which to ask again. */
    private var failures = 0
    private var retryAt = 0L

    /** The extractor reads somewhere else than the main request. */
    val away: Boolean get() = side != null

    /** One [Extractor.read] of [delegate]; [main] is the player's input. [videoBytes]: the video bytes read so far. */
    fun read(delegate: Extractor, main: ExtractorInput, holder: PositionHolder, videoBytes: () -> Long): Int {
        clock = videoBytes()
        val s = side ?: return delegate.read(main, holder).let { if (it == Extractor.RESULT_SEEK) jump(main, holder) else it }
        s.main = main
        val before = clock
        val result = try {
            delegate.read(s.input, holder)
        } catch (e: IOException) {
            if (interrupted(e)) throw e  // the load was cancelled
            XrLog.w(COMPONENT, "scattered reads off", "requests" to stats.rangeRequests, "error" to e.javaClass.simpleName)
            failures++
            retryAt = clock + RETRY_AFTER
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
        retryAt = 0  // a range that failed before may work from here
    }

    fun release() {
        side = null
        segments.clear()
        spent.clear()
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
        if (failures >= MAX_FAILURES || clock < retryAt) return moveMain(target, holder)
        val gap = target - main.position
        side = null
        when {
            gap == 0L -> {}
            segmentAt(target) != null -> side = SideInput(target, main)
            // A short way ahead: read over it, and keep it, because another track's samples may lie there.
            gap in 1..(if (chunks.noneIn(main.position, target)) MAX_READ_OVER else MAX_READ_AHEAD) -> if (known(main.position, target)) {
                main.skipFully(gap.toInt())
            } else {
                val data = ByteArray(gap.toInt())
                val start = main.position
                main.readFully(data, 0, data.size)
                keep(start, data, null)
            }
            // The video goes on elsewhere: no range first.
            chunks.isVideo(target) -> return moveMain(target, holder)
            else -> side = SideInput(target, main)
        }
        return Extractor.RESULT_CONTINUE
    }

    private fun segmentAt(position: Long): Segment? =
        segments.firstOrNull { position >= it.position && position < it.end }?.also {
            it.lastUse = ++uses
            it.usedAt = clock
        }

    /** Whether everything from [from] up to [to] is in memory, and ends there. */
    private fun reaches(from: Long, to: Long): Boolean {
        var at = from
        while (at < to) at = segments.firstOrNull { at >= it.position && at < it.end }?.end ?: return false
        return at == to
    }

    /** Whether everything from [from] up to [to] is or was in memory. */
    private fun known(from: Long, to: Long): Boolean {
        var at = from
        while (at < to) {
            at = segments.firstOrNull { at >= it.position && at < it.end }?.end ?: spent.firstOrNull { at in it }?.let { it.last + 1 } ?: return false
        }
        return true
    }

    private fun keep(position: Long, data: ByteArray, lane: Lane?, shared: Boolean = true): Segment {
        val added = Segment(position, data, ++uses, lane, shared).also { it.usedAt = clock }
        segments += added
        cachedBytes += data.size
        while (cachedBytes > MAX_CACHED_BYTES && segments.size > 1) {
            val oldest = segments.filter { it !== added }.minWithOrNull(compareBy({ !it.done }, { it.lastUse })) ?: break
            segments -= oldest
            cachedBytes -= oldest.data.size
            spent.addLast(oldest.position until oldest.readTo)
            if (spent.size > MAX_THROWN) spent.removeFirst()
        }
        return added
    }

    /** What to fetch when the extractor wants [length] bytes at [at]: from where (at most [at]) until where. */
    private fun piece(at: Long, length: Int, lane: Lane, main: ExtractorInput, gap: LongRange?): LongRange {
        val share = (LANES_BYTES / (segments.count { !it.done && it.lane != null && clock - it.usedAt < HORIZON / 2 } + 1)).coerceIn(FIRST_BYTES, RANGE_BYTES)
        val film = clock - lane.born
        val wanted = when {
            lane.asked == 0L -> FIRST_BYTES
            film <= 0 -> lane.asked * 4  // still the same sample
            else -> minOf(lane.used * HORIZON / film, lane.asked * 2)
        }.coerceIn(FIRST_BYTES, share)
        lane.asked = wanted
        // Uneven sizes, so that the lanes of a new start don't all run out at the same moment.
        val size = maxOf(wanted * (3 + stats.rangeRequests % 4) / 4, minOf(length.toLong(), RANGE_BYTES))
        var from = at
        var to = at + size
        if (gap != null) {
            // A short stretch between the video holds a few seconds of all other tracks, which are read by turns: large
            // pieces from its start, whoever asks first.
            if (isShort(gap)) {
                from = at - (at - gap.first) % RANGE_BYTES
                to = from + RANGE_BYTES
            }
            to = minOf(to, gap.last + 1)
        }
        // Nothing that is in memory already, or that the main request brings.
        for (s in segments) {
            if (s.end in from..at) from = s.end
            if (s.position in at + 1 until to) to = s.position
        }
        if (main.position in from..at) from = main.position
        if (main.position in at + 1 until to) to = main.position
        // Little left up to there: the tracks are read from the back to the front, so what lies before is next.
        if (gap != null && to - from < size / 2) {
            from = maxOf(gap.first, to - size)
            for (s in segments) if (s.end in from..at) from = s.end
            if (main.position in from..at) from = main.position
        }
        return from until to
    }

    private fun isShort(gap: LongRange) = gap.last - gap.first < SHORT_GAP

    /** The extractor's input away from the main request: bytes in memory, else the main request where they meet, else a range. */
    private inner class SideInput(position: Long, var main: ExtractorInput) : DataReader {
        private var at = position
        private var lane: Lane? = null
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
                val l = lane ?: segments.filter { it.lane != null && at - it.end in 0..MAX_SKIP }.maxByOrNull { it.end }?.lane ?: Lane(clock)
                val gap = chunks.gapAt(at)?.let { it.first until minOf(it.last + 1, main.length.takeIf { n -> n > 0 } ?: Long.MAX_VALUE) }
                val shared = gap != null && isShort(gap)
                val piece = piece(at, length, l, main, gap)
                val started = System.nanoTime()
                val data = ranges.fetch(piece.first, (piece.last + 1 - piece.first).toInt())
                failures = 0
                stats.rangeRequests++
                stats.rangeBytes += data.size
                stats.rangeBytesAgain += fetched.sumOf { maxOf(0L, minOf(it.last + 1, piece.first + data.size) - maxOf(it.first, piece.first)) }
                stats.rangeNs += System.nanoTime() - started
                fetched.addLast(piece.first until piece.first + data.size)
                if (fetched.size > MAX_THROWN) fetched.removeFirst()
                if (piece.first + data.size <= at) return C.RESULT_END_OF_INPUT
                segment = keep(piece.first, data, l, shared)
            }
            val from = (at - segment.position).toInt()
            val n = minOf(length, segment.data.size - from)
            System.arraycopy(segment.data, from, buffer, offset, n)
            at += n
            segment.readTo = maxOf(segment.readTo, at)
            segment.lane?.let {
                it.used += n
                stats.rangeBytesRead += n
            }
            lane = segment.lane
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
        /** After a failed range request: video bytes until the next try, and the failures in a row that end it. */
        const val RETRY_AFTER = 64L shl 20
        const val MAX_FAILURES = 3
        /** The largest piece (uneven sizes may add half of it), and the first one of a [Lane]. */
        const val RANGE_BYTES = 2L shl 20
        const val FIRST_BYTES = 256L shl 10
        /** A stretch between two pieces of video up to this long is fetched in pieces of [RANGE_BYTES]. */
        const val SHORT_GAP = 12L shl 20
        /** Fetched ahead for this much video: about 50 s of a 21 Mbit/s film. */
        const val HORIZON = 128L shl 20
        /**
         * The main request reads over a gap up to this long. A new one is not cheaper: what the connection had already
         * received is lost (4 MB on the headset, whose main request waits while ranges are read), and it starts slowly.
         */
        const val MAX_READ_OVER = 3L shl 20
        /** The same if there is video in between, which will be read next, or if that is not known. */
        const val MAX_READ_AHEAD = 1L shl 20
        /** Shorter jumps than this are skipped by `Mp4Extractor` within one input. */
        private const val MAX_SKIP = 256L shl 10
        const val MAX_CACHED_BYTES = 40 shl 20
        /** What the lanes may hold unread, so that none pushes out another's bytes. */
        private const val LANES_BYTES = 30L shl 20
        private const val MAX_THROWN = 256
    }
}

package com.nuvio.tv.xr.mvstereo

import androidx.media3.common.DataReader
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** HF17: jumps between the tracks of an MP4 are answered from short ranges; the bytes stay the ones of the file. */
class ScatteredReadsTest {
    private val file = Random(3).nextBytes(12 shl 20)

    private class Piece(val position: Long, val size: Int, val video: Boolean)

    /** Reads [pieces] in their order the way `Mp4Extractor` does: skips less than 256 KB, else asks for a seek. */
    private inner class Reader(private val pieces: List<Piece>) : Extractor {
        var next = 0
        var videoBytes = 0L
        val read = ArrayList<ByteArray>()
        override fun sniff(input: ExtractorInput) = true
        override fun init(output: ExtractorOutput) = Unit
        override fun seek(position: Long, timeUs: Long) = Unit
        override fun release() = Unit
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            val p = pieces.getOrNull(next) ?: return Extractor.RESULT_END_OF_INPUT
            val skip = p.position - input.position
            if (skip < 0 || skip >= 256 * 1024) {
                seekPosition.position = p.position
                return Extractor.RESULT_SEEK
            }
            input.skipFully(skip.toInt())
            read += ByteArray(p.size).also { input.readFully(it, 0, p.size) }
            if (p.video) videoBytes += p.size
            next++
            return Extractor.RESULT_CONTINUE
        }
    }

    private fun input(position: Long): ExtractorInput {
        var at = position.toInt()
        return DefaultExtractorInput(DataReader { buffer, offset, length ->
            if (at >= file.size) return@DataReader -1
            val n = minOf(length, file.size - at, 8192)
            System.arraycopy(file, at, buffer, offset, n)
            at += n
            n
        }, position, file.size.toLong())
    }

    private var fetches = 0
    private var failAfter = Int.MAX_VALUE
    private val ranges = ScatteredReads.RangeSource { position, length ->
        if (++fetches > failAfter) throw IOException("range refused")
        file.copyOfRange(position.toInt(), minOf(file.size, position.toInt() + length))
    }

    /** Plays the player's loader: a new input after every RESULT_SEEK. Returns how many inputs were opened. */
    private fun load(reader: Reader): Int {
        val stats = LoaderStats()
        val scattered = ScatteredReads(ranges, stats)
        var opened = 1
        var main = input(0)
        val holder = PositionHolder()
        while (true) {
            when (scattered.read(reader, main, holder) { reader.videoBytes }) {
                Extractor.RESULT_SEEK -> { main = input(holder.position); opened++ }
                Extractor.RESULT_END_OF_INPUT -> break
                else -> {}
            }
        }
        assertEquals(opened - 1, stats.reopens)
        return opened
    }

    private fun check(pieces: List<Piece>, reader: Reader) {
        assertEquals(pieces.size, reader.read.size)
        pieces.forEachIndexed { i, p ->
            assertContentEquals(file.copyOfRange(p.position.toInt(), p.position.toInt() + p.size), reader.read[i], "piece $i")
        }
    }

    @Test
    fun audioFarBehindTheVideoNeedsNoNewMainRequest() {
        // 8 MB of video, then two audio tracks of 1.5 MB each; both are read along with the video.
        val pieces = ArrayList<Piece>()
        for (i in 0 until 80) {
            pieces += Piece(i * 100_000L, 100_000, true)
            pieces += Piece(8_000_000L + i * 18_000L, 18_000, false)
            pieces += Piece(9_500_000L + i * 18_000L, 18_000, false)
        }
        val reader = Reader(pieces)
        assertEquals(1, load(reader))
        check(pieces, reader)
        assertTrue(fetches <= 6, "$fetches requests")
    }

    @Test
    fun aShortWayAheadIsReadOverAndKept() {
        // The second track's sample lies in the bytes the video skips.
        val pieces = listOf(Piece(0, 50_000, true), Piece(650_000, 50_000, true), Piece(60_000, 70_000, false),
            Piece(200_000, 1000, false), Piece(700_000, 10_000, true))
        val reader = Reader(pieces)
        assertEquals(1, load(reader))
        check(pieces, reader)
        assertEquals(0, fetches)
    }

    @Test
    fun theMainRequestFollowsTheVideo() {
        val pieces = (0 until 20).map { Piece(it * 50_000L, 50_000, true) } + (0 until 40).map { Piece(6_000_000L + it * 50_000L, 50_000, true) }
        val reader = Reader(pieces)
        assertEquals(2, load(reader))
        check(pieces, reader)
        assertEquals(1, fetches)
    }

    @Test
    fun aRefusedRangeGoesBackToThePlayersWay() {
        failAfter = 1
        val pieces = ArrayList<Piece>()
        for (i in 0 until 40) {
            pieces += Piece(i * 50_000L, 50_000, true)
            pieces += Piece(8_000_000L + i * 60_000L, 60_000, false)
        }
        val reader = Reader(pieces)
        assertTrue(load(reader) > 2)
        check(pieces, reader)
        assertEquals(2, fetches)
    }

    /** Audio far behind the video: the first jump asks for a range, which [error] fails once. */
    private class Failing(val error: IOException) {
        var fetches = 0
    }

    private fun failingOnce(failing: Failing): Pair<ScatteredReads, () -> Int> {
        val scattered = ScatteredReads({ position, length ->
            if (++failing.fetches == 1) throw failing.error
            file.copyOfRange(position.toInt(), minOf(file.size, position.toInt() + length))
        }, LoaderStats())
        val reader = Reader(listOf(Piece(8_000_000L, 1000, false)))
        val main = input(0)
        val holder = PositionHolder()
        // The jump, then the read through the range; answers the extractor's last result.
        val step = {
            reader.next = 0
            scattered.read(reader, main, holder) { reader.videoBytes }
            scattered.read(reader, main, holder) { reader.videoBytes }
        }
        return scattered to step
    }

    @Test
    fun aWrappedCancelDoesNotTurnItOff() {
        val failing = Failing(IOException("wrapped", InterruptedIOException()))
        val (scattered, step) = failingOnce(failing)
        assertSame(failing.error, assertFailsWith<IOException> { step() })
        scattered.onSeek()
        assertEquals(Extractor.RESULT_CONTINUE, step())
        assertEquals(2, failing.fetches)

        // Also without a seek in between.
        val again = Failing(IOException("wrapped", InterruptedIOException()))
        val (_, next) = failingOnce(again)
        assertFailsWith<IOException> { next() }
        assertTrue(next() != Extractor.RESULT_SEEK)
        assertEquals(2, again.fetches)
    }

    @Test
    fun aWrappedTimeoutTurnsItOffUntilASeek() {
        val failing = Failing(IOException("wrapped", SocketTimeoutException()))
        val (scattered, step) = failingOnce(failing)
        assertEquals(Extractor.RESULT_SEEK, step())  // back to the main request
        assertEquals(Extractor.RESULT_SEEK, step())  // and no more ranges
        assertEquals(1, failing.fetches)
        scattered.onSeek()
        assertEquals(Extractor.RESULT_CONTINUE, step())
        assertEquals(2, failing.fetches)
    }

    /** RV10: one failed range is tried again later; three in a row end it for good. */
    @Test
    fun aFailedRangeIsRetriedAfterMoreVideoButNotForEver() {
        var asked = 0
        var refuse = true
        val scattered = ScatteredReads({ position, length ->
            asked++
            if (refuse) throw IOException("503")
            file.copyOfRange(position.toInt(), minOf(file.size, position.toInt() + length))
        }, LoaderStats())
        // Far apart, so that each jump needs a range of its own.
        val reader = Reader((0 until 4).map { Piece(3_000_000L + it * 2_500_000L, 1000, false) })
        val main = input(0)
        val holder = PositionHolder()
        fun step(piece: Int): Int {
            reader.next = piece
            scattered.read(reader, main, holder) { reader.videoBytes }
            return scattered.read(reader, main, holder) { reader.videoBytes }
        }
        fun later() { reader.videoBytes += ScatteredReads.RETRY_AFTER }

        step(0)
        assertEquals(1, asked)
        reader.videoBytes += ScatteredReads.RETRY_AFTER - 1
        step(0)
        assertEquals(1, asked, "too early")
        reader.videoBytes += 1
        step(0)
        assertEquals(2, asked)
        later()
        refuse = false
        assertEquals(Extractor.RESULT_CONTINUE, step(0))
        assertEquals(3, asked)

        // A success in between: the count starts over, then the third failure in a row is the last request.
        refuse = true
        scattered.onSeek()
        step(1)
        later()
        step(2)
        later()
        step(3)
        assertEquals(6, asked)
        later()
        scattered.onSeek()
        refuse = false
        assertEquals(Extractor.RESULT_SEEK, step(1))
        assertEquals(6, asked)
    }

    @Test
    fun anyOrderReadsTheRightBytes() {
        val rnd = Random(9)
        repeat(30) {
            val pieces = List(120) {
                val size = 1 + rnd.nextInt(120_000)
                Piece(rnd.nextInt(file.size - size).toLong(), size, rnd.nextInt(3) == 0)
            }
            val reader = Reader(pieces)
            load(reader)
            check(pieces, reader)
        }
    }
}

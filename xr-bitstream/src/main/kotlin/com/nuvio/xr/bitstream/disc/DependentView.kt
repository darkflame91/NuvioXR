package com.nuvio.xr.bitstream.disc

import java.io.ByteArrayOutputStream
import java.io.IOException

/** One access unit of the second view: its 90 kHz presentation time and its NAL units (Annex B, without delimiters). */
class DependentUnit(val pts: Long, val data: ByteArray)

/** Annex B bytes from the first NAL unit on that is not an access unit delimiter (9) or a dependent delimiter (24). */
fun withoutDelimiters(unit: ByteArray): ByteArray {
    var at = nextStartCode(unit, 0)
    while (at >= 0 && at + 3 < unit.size && (unit[at + 3].toInt() and 0x1F).let { it == 9 || it == 24 }) at = nextStartCode(unit, at + 3)
    return if (at < 0) ByteArray(0) else unit.copyOfRange(at, unit.size)
}

private fun nextStartCode(b: ByteArray, from: Int): Int {
    for (i in from..b.size - 3) if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) return i
    return -1
}

/**
 * Reads the MVC dependent view (stream type 0x20) from the 192-byte packets of a Blu-ray clip (P4.5d, BL19). On discs it
 * is a clip of its own whose only stream is on PID 0x1012, one PES packet per access unit. Input in any portions, from
 * the start of a packet.
 */
class DependentViewDemuxer {
    private val packet = ByteArray(PACKET)
    private var filled = 0
    private var pmtPid = -1
    private var pid = DEFAULT_PID
    private val unit = ByteArrayOutputStream(256 * 1024)
    private var unitPts = -1L
    private val done = ArrayDeque<DependentUnit>()

    /** The stream types that the program map lists; empty until one was read. */
    var streamTypes: Set<Int> = emptySet()
        private set

    fun poll(): DependentUnit? = done.removeFirstOrNull()

    fun peek(): DependentUnit? = done.firstOrNull()

    /** Forgets everything but the stream's PID: reading goes on somewhere else. */
    fun reset() {
        filled = 0
        unit.reset()
        unitPts = -1
        done.clear()
    }

    fun push(data: ByteArray, offset: Int, length: Int) {
        var at = offset
        val end = offset + length
        while (at < end) {
            val count = minOf(PACKET - filled, end - at)
            System.arraycopy(data, at, packet, filled, count)
            filled += count
            at += count
            if (filled == PACKET) {
                filled = 0
                readPacket()
            }
        }
    }

    /** The end of the clip: what was read last is complete. */
    fun finish() {
        if (unitPts >= 0 && unit.size() > 0) done += DependentUnit(unitPts, withoutDelimiters(unit.toByteArray()))
        unit.reset()
        unitPts = -1
    }

    private fun u8(at: Int) = packet[at].toInt() and 0xFF

    private fun readPacket() {
        if (u8(4) != SYNC) return
        val packetPid = ((u8(5) and 0x1F) shl 8) or u8(6)
        val starts = u8(5) and 0x40 != 0
        val control = (u8(7) ushr 4) and 3
        val at = 8 + if (control and 2 != 0) 1 + u8(8) else 0
        if (control and 1 == 0 || at >= PACKET) return
        when (packetPid) {
            0 -> if (starts) readPat(at + 1 + u8(at))
            pmtPid -> if (starts) readPmt(at + 1 + u8(at))
            pid -> {
                val payload = if (starts) startUnit(at) else at
                if (unitPts >= 0 && payload < PACKET && unit.size() < MAX_UNIT_BYTES) unit.write(packet, payload, PACKET - payload)
            }
        }
    }

    private fun readPat(table: Int) {
        var at = table + 8
        while (at + 4 <= PACKET) {
            val program = (u8(at) shl 8) or u8(at + 1)
            // Reserved bits are ones, so a map PID of 0x1FFF is filler.
            if (program in 1..0xFFFE) {
                pmtPid = ((u8(at + 2) and 0x1F) shl 8) or u8(at + 3)
                return
            }
            at += 4
        }
    }

    private fun readPmt(table: Int) {
        if (table + 12 > PACKET || u8(table) != 2) return
        val end = minOf(table + 3 + (((u8(table + 1) and 0x0F) shl 8) or u8(table + 2)) - 4, PACKET)
        var at = table + 12 + (((u8(table + 10) and 0x0F) shl 8) or u8(table + 11))
        val types = LinkedHashSet<Int>()
        while (at + 5 <= end) {
            val type = u8(at)
            types += type
            val streamPid = ((u8(at + 1) and 0x1F) shl 8) or u8(at + 2)
            if (type == STREAM_TYPE_MVC && streamPid != pid) {
                pid = streamPid
                unit.reset()
                unitPts = -1
            }
            at += 5 + (((u8(at + 3) and 0x0F) shl 8) or u8(at + 4))
        }
        if (types.isNotEmpty()) streamTypes = types
    }

    /** Reads a PES header; a packet without a time goes on with the access unit before it. Returns the payload's place. */
    private fun startUnit(at: Int): Int {
        if (at + 14 > PACKET || u8(at) != 0 || u8(at + 1) != 0 || u8(at + 2) != 1) {
            finish()
            return PACKET
        }
        if (u8(at + 7) and 0x80 != 0) {
            finish()
            unitPts = ((u8(at + 9).toLong() ushr 1) and 7 shl 30) or (u8(at + 10).toLong() shl 22) or ((u8(at + 11).toLong() ushr 1) shl 15) or
                (u8(at + 12).toLong() shl 7) or (u8(at + 13).toLong() ushr 1)
        }
        return at + 9 + u8(at + 8)
    }

    companion object {
        const val STREAM_TYPE_AVC = 0x1B
        const val STREAM_TYPE_MVC = 0x20
        const val PACKET = 192
        private const val SYNC = 0x47
        private const val DEFAULT_PID = 0x1012
        private const val MAX_UNIT_BYTES = 8 shl 20
    }
}

/**
 * Reads the second view of a 3D disc from its own clip [file], next to a player that reads the base view's clip (P4.5d,
 * notes:ARCHITECTURE-iso I7). On a disc made as Blu-ray wants it, the two clips alternate every few megabytes, the
 * second view first, and the base view's request runs over both: then [skipped] has all but the first block. When they lie
 * apart, as in an image made from a copied folder, this keeps a request of its own open. Loader thread only.
 */
class DependentViewReader(
    private val file: UdfFile,
    private val cache: BlockCache?,
    private val opener: RangeOpener,
    private val skipped: SkippedData,
) {
    enum class Step {
        DATA,

        /** The base view's request will bring the next bytes: go on when it has. */
        WAIT,
        END,
    }

    private val demuxer = DependentViewDemuxer()
    private val buffer = ByteArray(64 * 1024)
    private var position = 0L
    private var request: UdfFileStream? = null

    init {
        skipped.claim(this)
    }

    fun poll(): DependentUnit? = demuxer.poll()

    /** Reads on from [offset], or from the packet it lies in. */
    fun start(offset: Long) {
        close()
        skipped.claim(this)
        demuxer.reset()
        position = offset.coerceIn(0, file.length) / DependentViewDemuxer.PACKET * DependentViewDemuxer.PACKET
    }

    /** Reads a portion; [mayWait]: the base view is still being read. After an exception the same portion is next. */
    @Throws(IOException::class)
    fun step(mayWait: Boolean): Step {
        if (position >= file.length) {
            demuxer.finish()
            return Step.END
        }
        val count = readSome(mayWait)
        if (count == 0) return Step.WAIT
        demuxer.push(buffer, 0, count)
        position += count
        return Step.DATA
    }

    private fun readSome(mayWait: Boolean): Int {
        request?.let { if (it.remaining > 0) return read(it) else close() }
        if (file.inline != null) return read(UdfFileStream(file, null, opener, position, Long.MAX_VALUE).also { request = it })
        val index = file.extentAt(position)
        val extent = file.extents[index]
        val into = position - file.extentStart(index)
        val left = extent.length - into
        if (extent.imageOffset >= 0) {
            val offset = extent.imageOffset + into
            val wanted = minOf(left, buffer.size.toLong()).toInt()
            skipped.take(offset, buffer, 0, wanted).let { if (it > 0) return it }
            cache?.readCached(offset, buffer, 0, wanted)?.let { if (it > 0) return it }
            if (mayWait && skipped.willReach(offset)) return 0
        }
        return read(UdfFileStream(file, null, opener, position, left).also { request = it })
    }

    private fun read(stream: UdfFileStream): Int = try {
        stream.read(buffer, 0, buffer.size).also { if (it <= 0) throw java.io.EOFException("The second view ended early at $position") }
    } catch (e: IOException) {
        runCatching { close() }
        throw e
    }

    /**
     * Starts at the access unit shown at [pts], or up to [MARGIN] before it. [hint]: where the clip information says it
     * is, if it does. Otherwise it is searched from [fraction] of the clip on, which takes a request per try.
     */
    @Throws(IOException::class)
    fun startAt(pts: Long, hint: Long?, fraction: Double, clipTicks: Long) {
        if (hint != null) {
            if (hint <= 0) return start(0)
            val found = tryAt(hint)
            if (found != null && kotlin.math.abs(found - pts) <= HINT_TOLERANCE) return
        }
        var bytesPerTick = if (clipTicks > 0) file.length.toDouble() / clipTicks else DEFAULT_BYTES_PER_TICK
        var guess = (file.length * fraction).toLong() - (bytesPerTick * MARGIN / 2).toLong()
        var best = 0L
        var last: Pair<Long, Long>? = null
        repeat(MAX_TRIES) {
            guess = guess.coerceIn(0, maxOf(file.length - PROBE_BYTES, 0))
            if (guess == 0L) return start(0)
            val found = tryAt(guess) ?: return start(best)
            // Units decoded after the wanted one can be shown a little before it, so "just before" isn't good enough.
            if (found in pts - MARGIN..pts - MIN_MARGIN) return
            if (found < pts) best = maxOf(best, guess)
            // Two tries tell the clip's real rate, which its length and duration may not.
            last?.let { (offset, time) -> if (found != time) ((guess - offset).toDouble() / (found - time)).let { if (it > 0) bytesPerTick = it } }
            last = guess to found
            guess += (bytesPerTick * (pts - MARGIN / 2 - found)).toLong()
        }
        start(best)
    }

    /** Starts at [offset] and returns the time of the first access unit from there, which stays the next one to [poll]. */
    private fun tryAt(offset: Long): Long? {
        start(offset)
        while (demuxer.peek() == null) if (position - offset > PROBE_BYTES || step(mayWait = false) == Step.END) break
        return demuxer.peek()?.pts
    }

    /** Playback goes on somewhere else. */
    fun forget() {
        close()
        skipped.clear()
    }

    fun close() {
        val stream = request
        request = null
        stream?.close()
    }

    /** Nothing more will be read. */
    fun release() {
        skipped.giveUp(this)
        close()
    }

    private companion object {
        const val PROBE_BYTES = 2L shl 20
        const val MAX_TRIES = 8

        /** In 90 kHz ticks: at most two seconds early, and at least a third of one. */
        const val MARGIN = 180_000L
        const val MIN_MARGIN = 30_000L

        /** Clip information gives times in steps of 512 ticks. */
        const val HINT_TOLERANCE = 1_024L
        const val DEFAULT_BYTES_PER_TICK = 20.0
    }
}

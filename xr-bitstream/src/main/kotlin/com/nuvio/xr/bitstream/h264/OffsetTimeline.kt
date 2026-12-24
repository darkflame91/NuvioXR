package com.nuvio.xr.bitstream.h264

/**
 * The subtitle depth values of one stream by picture time (P4.5h). The loader thread adds access units as they arrive
 * ([onAccessUnit], in decoding order), the display side asks for the picture that shows ([offsetAt]).
 *
 * The values are in display order from the group's first picture. That picture's time is the earliest of the group's
 * access units: so no clock is needed, and it works for MKV, whose times are not the disc's.
 *
 * [table]: the playlist's sequence by PGS PID, null when there is no playlist ([sequenceFor]).
 */
class OffsetTimeline(val table: Map<Int, PgOffset>? = null, private val maxGroups: Int = 600) {
    /** What the playlist says about a PGS stream. [sequence]: [NO_SEQUENCE] = none. [stereoPair]: it has left / right streams too. */
    data class PgOffset(val sequence: Int, val stereoPair: Boolean = false)

    private class Group(var startUs: Long, val frameUs: Double, val metadata: OffsetMetadata) {
        val lengthUs: Long get() = (metadata.frames * frameUs).toLong()
        fun holds(timeUs: Long) = timeUs >= startUs - frameUs / 4 && timeUs < startUs + lengthUs - frameUs / 4
    }

    /** Ascending by time. */
    private val groups = ArrayList<Group>()
    private var open: Group? = null
    private var defined = 0L
    private var only = NO_SEQUENCE
    private var ambiguous = false

    /** Most offset sequences that a group named; 0 = none seen. */
    @Volatile var sequences = 0
        private set

    /** Groups with metadata so far. */
    @Volatile var groupCount = 0
        private set

    /** NAL units without start codes. Costs a look at each one's type unless there is an SEI. */
    fun onAccessUnit(nals: List<ByteArray>, timeUs: Long) {
        for (nal in nals) {
            if (nal.isEmpty() || nal[0].toInt() and 0x1F != 6) continue
            val metadata = OffsetMetadata.parse(nal) ?: continue
            val frameUs = metadata.frameUs ?: continue
            return add(Group(timeUs, frameUs, metadata))
        }
        // Pictures shown before the group's first decoded one.
        val group = open ?: return
        if (timeUs < group.startUs && timeUs > group.startUs - group.lengthUs) synchronized(groups) { group.startUs = timeUs }
    }

    private fun add(group: Group) = synchronized(groups) {
        open = group
        groupCount++
        val m = group.metadata
        sequences = maxOf(sequences, m.sequences)
        for (i in 0 until m.sequences) if (m.isDefined(i)) {
            defined = defined or (1L shl i)
            if (only == NO_SEQUENCE) only = i
            if (i != only && !m.sameValues(i, only)) ambiguous = true
        }
        // After a seek the same pictures can come again.
        groups.removeAll { it.holds(group.startUs) }
        val at = groups.indexOfFirst { it.startUs > group.startUs }.let { if (it < 0) groups.size else it }
        groups.add(at, group)
        if (groups.size > maxGroups) groups.removeAt(if (at > groups.size / 2) 0 else groups.size - 1)
        Unit
    }

    /**
     * The sequence of the PGS stream [pid], or null. Without a playlist: the only one that has values, or several with the
     * same ones; as soon as two differ nothing says which one is meant, and it stays null.
     */
    fun sequenceFor(pid: Int?): Int? = if (table != null) {
        table[pid]?.sequence?.takeIf { it < MAX_SEQUENCES }
    } else synchronized(groups) { only.takeIf { it != NO_SEQUENCE && !ambiguous } }

    /** Whether any picture so far had a value in [sequence]. */
    fun hasValues(sequence: Int): Boolean = sequence in 0 until MAX_SEQUENCES && synchronized(groups) { defined shr sequence and 1L == 1L }

    /** See [OffsetMetadata.offset]; null when nothing is known for that time. */
    fun offsetAt(sequence: Int, timeUs: Long): Int? = synchronized(groups) {
        var low = 0
        var high = groups.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (groups[mid].startUs - groups[mid].frameUs / 4 <= timeUs) low = mid + 1 else high = mid - 1
        }
        val group = groups.getOrNull(high)?.takeIf { it.holds(timeUs) } ?: return null
        // The second view's picture is shown half a period after the base view's; times are rounded (MKV: to 1 ms).
        group.metadata.offset(sequence, ((timeUs - group.startUs) / group.frameUs + 0.25).toInt())
    }

    companion object {
        const val NO_SEQUENCE = 0xFF
        const val MAX_SEQUENCES = 64
    }
}

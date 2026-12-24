package com.nuvio.tv.xr.disc

/**
 * The chapter marks of a Blu-ray playlist (P4.5g, the PlayListMark block of an MPLS). No Android types, so it is
 * unit-tested on the JVM.
 */
internal object PlaylistChapters {
    /** A chapter's start: the clip it is in, as an index of `ParsedMpls.clipIds`, and 45 kHz ticks from that play item's start. */
    data class Mark(val clip: Int, val ticks: Long)

    private const val ENTRY_MARK = 1
    private const val MARK_BYTES = 14

    /** The entry marks of [data] that lie inside their play item. Link points and anything damaged or cut off are left out. */
    fun parse(data: ByteArray): List<Mark> {
        fun u16(at: Int) = ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)
        fun u32(at: Int) = (u16(at).toLong() shl 16) or u16(at + 2).toLong()
        fun text(at: Int, length: Int) = String(data, at, length, Charsets.US_ASCII)

        if (data.size < 20 || text(0, 4) != "MPLS") return emptyList()
        val listAt = u32(8)
        val marksAt = u32(12)
        if (listAt <= 0 || listAt + 10 > data.size || marksAt <= 0 || marksAt + 6 > data.size) return emptyList()

        // The play items as upstream's BlurayPlaylistResolver.parseMpls counts them, so that [Mark.clip] matches its list.
        class Item(val clip: Int, val inTime: Long, val outTime: Long)
        val items = ArrayList<Item?>()
        var clips = 0
        var cursor = listAt.toInt() + 10
        for (i in 0 until u16(listAt.toInt() + 6)) {
            if (cursor + 2 > data.size) break
            val length = u16(cursor)
            val start = cursor + 2
            if (length <= 0 || start + length > data.size || start + 20 > data.size) break
            val id = text(start, 5)
            val isClip = id.all { it.isDigit() } && text(start + 5, 4).equals("M2TS", ignoreCase = true)
            items += if (isClip) Item(clips++, u32(start + 12), u32(start + 16)) else null
            cursor = start + length
        }

        val first = marksAt.toInt() + 6
        val count = minOf(u16(marksAt.toInt() + 4), (data.size - first) / MARK_BYTES)
        return (0 until count).mapNotNull { index ->
            val at = first + index * MARK_BYTES
            if (data[at + 1].toInt() != ENTRY_MARK) return@mapNotNull null
            val item = items.getOrNull(u16(at + 2)) ?: return@mapNotNull null
            val time = u32(at + 4)
            if (time < item.inTime || time >= item.outTime) null else Mark(item.clip, time - item.inTime)
        }
    }

    /**
     * The marks as times of the title as it plays: the clips of [clipDurationsMs] one after the other, without those
     * that are not [present] on the disc. Sorted, one per time.
     */
    fun startsMs(marks: List<Mark>, clipDurationsMs: List<Long>, present: (Int) -> Boolean): List<Long> {
        val before = LongArray(clipDurationsMs.size)
        var sum = 0L
        for (clip in clipDurationsMs.indices) {
            before[clip] = sum
            if (present(clip)) sum += clipDurationsMs[clip]
        }
        return marks.filter { it.clip in clipDurationsMs.indices && present(it.clip) }
            .map { before[it.clip] + it.ticks / 45 }
            .distinct()
            .sorted()
    }
}

package com.nuvio.xr.bitstream.disc

import java.util.TreeMap

/**
 * What a [UdfFileStream] reads past on its way through an interleaved file (P4.5d, notes:ARCHITECTURE-iso I7). On a
 * 3D disc those bytes are the other view, which [DependentViewReader] then takes from here instead of asking for them
 * again. Only a shortcut: whoever finds nothing here makes its own request. Keyed by image offset, bounded by [maxBytes].
 */
class SkippedData(private val maxBytes: Int = 24 shl 20) {
    private val chunks = TreeMap<Long, ByteArray>()
    private var bytes = 0
    private var owner: Any? = null
    private var position = 0L
    private var end = 0L

    private var reader: Any? = null

    /** False while nobody wants the data, so that it is not kept. */
    val wanted: Boolean @Synchronized get() = reader != null

    /** [by] will take the data from now on. */
    @Synchronized
    fun claim(by: Any) {
        reader = by
    }

    /** Nothing when another reader has claimed the data since, as when one player takes over from another. */
    @Synchronized
    fun giveUp(by: Any) {
        if (reader !== by) return
        reader = null
        clear()
    }

    /** [stream] reads the image from [from] to [until] in one request, and has now come as far as [from]. */
    @Synchronized
    internal fun reading(stream: Any, from: Long, until: Long) {
        owner = stream
        position = from
        end = until
    }

    @Synchronized
    internal fun stopped(stream: Any) {
        if (owner === stream) owner = null
    }

    @Synchronized
    internal fun put(offset: Long, data: ByteArray) {
        chunks.put(offset, data)?.let { bytes -= it.size }
        bytes += data.size
        while (bytes > maxBytes) bytes -= chunks.pollFirstEntry()!!.value.size
    }

    /** Whether the request that is open now will still come past [offset]. */
    @Synchronized
    fun willReach(offset: Long): Boolean = owner != null && offset in position until end

    /** Up to [length] bytes from [offset], 0 when they are not here. Data before the end of what was read is let go. */
    @Synchronized
    fun take(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        val entry = chunks.floorEntry(offset) ?: return 0
        val into = (offset - entry.key).takeIf { it < entry.value.size }?.toInt() ?: return 0
        val count = minOf(length, entry.value.size - into)
        System.arraycopy(entry.value, into, buffer, bufferOffset, count)
        if (into + count == entry.value.size) {
            while (chunks.isNotEmpty() && chunks.firstKey() <= entry.key) bytes -= chunks.pollFirstEntry()!!.value.size
        }
        return count
    }

    @Synchronized
    fun clear() {
        chunks.clear()
        bytes = 0
    }
}

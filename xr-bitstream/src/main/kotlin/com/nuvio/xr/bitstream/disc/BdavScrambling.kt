package com.nuvio.xr.bitstream.disc

/** Tells from the first bytes of a Blu-ray clip whether it is still encrypted. Nothing here decrypts anything. */
object BdavScrambling {
    enum class State { CLEAR, ENCRYPTED, NOT_BDAV }

    private const val PACKET = 192
    private const val UNIT = 32 * PACKET
    private const val SYNC_AT = 4
    private const val SYNC = 0x47.toByte()

    /** Bytes worth passing to [check]: a few dozen units, so that one odd unit does not decide. */
    const val CHECK_BYTES = 64 * UNIT

    /**
     * AACS encrypts a clip in units of 32 packets and leaves only the first 16 bytes of each unit readable: the first
     * packet keeps its sync byte and the other 31 lose theirs.
     */
    fun check(head: ByteArray): State {
        var clear = 0
        var encrypted = 0
        for (unit in 0..head.size - UNIT step UNIT) {
            if (head[unit + SYNC_AT] != SYNC) continue
            val synced = (1 until 32).count { head[unit + it * PACKET + SYNC_AT] == SYNC }
            if (synced >= 24) clear++ else if (synced <= 8) encrypted++
        }
        return when {
            encrypted > clear -> State.ENCRYPTED
            clear > 0 -> State.CLEAR
            // Too short to hold a whole unit: judged by its first packet alone.
            head.size in PACKET until UNIT && head[SYNC_AT] == SYNC -> State.CLEAR
            else -> State.NOT_BDAV
        }
    }
}

package com.nuvio.tv.xr.disc

/** One access unit of the base view as the player's extractor made it. */
internal class BaseUnit(val timeUs: Long, val flags: Int, val data: ByteArray)

/**
 * Pairs the access units of the two views by time. Both come in decoding order, the second view from its own clip or
 * PID, a little earlier or later. No Android types; unit-tested on the JVM.
 */
internal class ViewPairing(private val maxHeld: Int = 90, private val maxBase: Int = 4 * maxHeld) {
    sealed interface Result {
        class Pair(val base: BaseUnit, val dependent: ByteArray) : Result

        /** The second view has no access unit for this one. */
        class Single(val base: BaseUnit) : Result
    }

    private class Dependent(val timeUs: Long, val data: ByteArray)

    private val base = ArrayDeque<BaseUnit>()
    private val dependent = ArrayDeque<Dependent>()
    private var heldBytes = 0L

    /** Nothing more will come of the second view. */
    var dependentEnded = false

    /** The base view is so far ahead that waiting for the second to come along by itself costs too much memory. */
    val isFarAhead: Boolean get() = base.size >= maxHeld

    /** The base unit that waits, or null. */
    val waiting: BaseUnit? get() = base.firstOrNull()

    fun addBase(unit: BaseUnit) {
        base.addLast(unit)
        heldBytes += unit.data.size
    }

    private fun takeBase(): BaseUnit = base.removeFirst().also { heldBytes -= it.data.size }
    private fun takeDependent(): Dependent = dependent.removeFirst().also { heldBytes -= it.data.size }

    fun addDependent(timeUs: Long, data: ByteArray) {
        dependent.addLast(Dependent(timeUs, data))
        heldBytes += data.size
        // Without a base unit to compare with, only the latest are of use.
        while (base.isEmpty() && dependent.size > 1 && (dependent.size > maxHeld || heldBytes > MAX_BYTES)) takeDependent()
    }

    /** The next base unit in order, or null when it must wait for more of the second view. */
    fun next(): Result? {
        val head = base.firstOrNull() ?: return null
        val at = find(head)
        if (at >= 0) {
            // Units of the second view before the match belong to pictures that never came.
            repeat(at) { takeDependent() }
            takeBase()
            return Result.Pair(head, takeDependent().data)
        }
        val missing = dependentEnded || dependent.size >= maxHeld || base.size >= maxBase || heldBytes > MAX_BYTES ||
            // Same decoding order: once a later picture has its match, this one won't get one.
            (dependent.isNotEmpty() && (1 until base.size).any { find(base[it]) >= 0 })
        if (!missing) return null
        takeBase()
        return Result.Single(head)
    }

    /** Times are the same clock value converted the same way; one tick of it is 11 µs. */
    private fun find(unit: BaseUnit): Int = dependent.indexOfFirst { kotlin.math.abs(it.timeUs - unit.timeUs) <= TOLERANCE_US }

    fun clear() {
        base.clear()
        dependent.clear()
        heldBytes = 0
        dependentEnded = false
    }

    private companion object {
        const val TOLERANCE_US = 100L

        /** Both views at a Blu-ray's highest rate for as long as [maxBase] allows are about 100 MB. */
        const val MAX_BYTES = 160L shl 20
    }
}

package com.nuvio.xr.bitstream

import kotlin.random.Random

/**
 * Damages test data at random and checks how a parser takes it. Always the same cases, unless the environment sets
 * XR_DAMAGE_CASES (how many times the usual number) or XR_DAMAGE_SEED.
 */
object Damage {
    private val factor = System.getenv("XR_DAMAGE_CASES")?.toInt() ?: 1
    private val seed = System.getenv("XR_DAMAGE_SEED")?.toLong() ?: 1L
    private val EDGES = longArrayOf(0, 1, 2, 0x7F, 0x80, 0xFF, 0x7FFF, 0x8000, 0xFFFF, 0x3FFFFFFF, 0x7FFFFFFF, 0x80000000, 0xFFFFFFF0, 0xFFFFFFFF)

    /** Far more than any case needs, so that a slow machine doesn't fail, but a loop without end does. */
    private const val MAX_CASE_MS = 20_000L

    /** Runs [case] with [cases] random sources. Whatever it throws that [expected] doesn't know fails the test. */
    fun check(name: String, cases: Int, expected: (Throwable) -> Boolean = { false }, case: (Random) -> Unit) {
        val failures = LinkedHashMap<String, Int>()
        var slowest = 0L
        for (i in 0 until cases * factor) {
            val started = System.nanoTime()
            try {
                case(Random(seed * 1_000_003 + i))
            } catch (e: Throwable) {
                if (!expected(e)) {
                    val at = e.stackTrace.filter { it.className.startsWith("com.nuvio") }.take(2).joinToString(" < ")
                    failures.merge("${e.javaClass.simpleName}: ${e.message?.take(80)?.replace(Regex("-?\\d+"), "N")} at $at", 1, Int::plus)
                }
            }
            slowest = maxOf(slowest, (System.nanoTime() - started) / 1_000_000)
        }
        if (factor > 1) println("$name: ${cases * factor} cases, slowest $slowest ms, failures $failures")
        if (failures.isNotEmpty()) throw AssertionError("$name: " + failures.entries.sortedByDescending { it.value }.joinToString("\n", "\n") { "${it.value} x ${it.key}" })
        if (slowest > MAX_CASE_MS) throw AssertionError("$name: a case took $slowest ms")
    }

    /** A copy of [data] with one to a few changes from byte [from] on: bits, bytes, numbers, pieces moved or cut off. */
    fun of(data: ByteArray, random: Random, from: Int = 0): ByteArray {
        var out = data.copyOf()
        repeat(1 + random.nextInt(if (random.nextInt(4) == 0) 12 else 3)) {
            if (out.size <= from) return out
            val at = random.nextInt(from, out.size)
            when (random.nextInt(9)) {
                0, 1, 2 -> out[at] = (out[at].toInt() xor (1 shl random.nextInt(8))).toByte()
                3 -> out[at] = random.nextInt().toByte()
                4, 5 -> {
                    val size = 1 shl random.nextInt(3)
                    val value = EDGES[random.nextInt(EDGES.size)]
                    val little = random.nextBoolean()
                    for (i in 0 until size) if (at + i < out.size) out[at + i] = (value shr 8 * if (little) i else size - 1 - i).toByte()
                }
                6 -> out = out.copyOf(at)
                7 -> {
                    val piece = out.copyOfRange(at, minOf(out.size, at + 1 + random.nextInt(32)))
                    out = if (random.nextBoolean()) out.copyOf(at) + piece + out.copyOfRange(at, out.size) else out.copyOf(at) + out.copyOfRange(at + piece.size, out.size)
                }
                8 -> random.nextBytes(out, at, minOf(out.size, at + 1 + random.nextInt(16)))
            }
        }
        return out
    }
}

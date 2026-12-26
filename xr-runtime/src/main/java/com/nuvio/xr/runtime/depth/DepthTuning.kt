package com.nuvio.xr.runtime.depth

/**
 * BL52: switches to measure what makes the depth faster on a headset (ARCHITECTURE-render-zipdepth.md ZD-7). Only the
 * xrDebug receiver sets [current] (`--es depth "threads=3,nice=9"`), so release builds always run the defaults below.
 * A null field = the default. [parse] is pure (JVM-tested).
 */
data class DepthTuning(
    /** Threads of the inference, the worker itself included. */
    val threads: Int? = null,
    /**
     * Priority of the worker and its pool threads. 10 (THREAD_PRIORITY_BACKGROUND) and above also puts them into
     * Android's background scheduling group, 9 does not.
     */
    val nice: Int? = null,
    /** CPUs the worker and its pool may use, one bit each (0xf0 = the four fast ones of a Quest 2); 0 = all. */
    val cpuMask: Long? = null,
    /** Pool threads wait actively for work: a little faster, more CPU time. */
    val spin: Boolean? = null,
    val duty: Float? = null,
    val maxHz: Float? = null,
    /** The next picture is asked for early, so that it is there when the pause ends ([DepthPacer.delayMs]). */
    val early: Boolean? = null,
    /** BL53 A/B: the smoothing before near objects were widened. */
    val oldEdges: Boolean = false,
    /** BL52 b, graphics chip: false = the renderer's priority instead of the lower one ([DepthGpuContext]). */
    val gpuLow: Boolean? = null,
    /** BL52 b, graphics chip: true = 32-bit numbers instead of 16. */
    val gpuFp32: Boolean? = null,
    /** BL52 b: as if the depth had given way to this part of its pace ([DepthYield.share]). */
    val share: Float? = null,
) {
    /** The part that needs a new inference session. */
    val session: List<Any?> get() = listOf(threads, nice, cpuMask, spin, gpuLow, gpuFp32)

    companion object {
        /** The cores left free for the decoder, audio and the compositor (Quest 2: 3 big cores for apps, D84). */
        const val DEFAULT_THREADS = 2
        const val DEFAULT_NICE = 10  // Process.THREAD_PRIORITY_BACKGROUND

        val DEFAULT = DepthTuning()

        @Volatile var current: DepthTuning = DEFAULT

        /**
         * [text] = `key=value` pairs separated by commas, applied on top of [base]; `default` = everything back; a value
         * `default` resets one key. Null when something is not understood.
         */
        fun parse(text: String, base: DepthTuning = current): DepthTuning? {
            var t = base
            for (part in text.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }) {
                if (part == "default") {
                    t = DEFAULT
                    continue
                }
                val key = part.substringBefore('=').trim()
                val value = part.substringAfter('=', "").trim().takeIf { it != "default" }
                val number = value?.let { if (it.startsWith("0x")) it.drop(2).toLongOrNull(16) else it.toLongOrNull() }
                fun within(range: LongRange): Boolean = value == null || number != null && number in range
                t = when (key) {
                    "threads" -> if (within(1L..4L)) t.copy(threads = number?.toInt()) else return null
                    "nice" -> if (within(0L..19L)) t.copy(nice = number?.toInt()) else return null
                    "cpus" -> if (within(0L..0xffffL)) t.copy(cpuMask = number) else return null
                    "spin" -> if (within(0L..1L)) t.copy(spin = number?.let { it == 1L }) else return null
                    "duty" -> if (within(10L..100L)) t.copy(duty = number?.let { it / 100f }) else return null
                    "hz" -> if (within(1L..30L)) t.copy(maxHz = number?.toFloat()) else return null
                    "early" -> if (within(0L..1L)) t.copy(early = number?.let { it == 1L }) else return null
                    "oldedges" -> if (within(0L..1L)) t.copy(oldEdges = number == 1L) else return null
                    "gpulow" -> if (within(0L..1L)) t.copy(gpuLow = number?.let { it == 1L }) else return null
                    "gpufp32" -> if (within(0L..1L)) t.copy(gpuFp32 = number?.let { it == 1L }) else return null
                    "share" -> if (within(5L..100L)) t.copy(share = number?.let { it / 100f }) else return null
                    else -> return null
                }
            }
            return t
        }
    }
}

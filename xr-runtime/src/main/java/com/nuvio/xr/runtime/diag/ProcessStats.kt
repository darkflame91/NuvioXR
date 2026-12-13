package com.nuvio.xr.runtime.diag

import android.os.Debug
import java.io.File

/**
 * Process resource snapshot for leak diagnostics (P2.1 soak probe, later thermal/memory soaks): threads, open file
 * descriptors, RSS, native/Java heap, PSS and the graphics share of it. Blocking (reads /proc and smaps, tens of ms):
 * call it off the main thread. The /proc parsing is pure and JVM-tested.
 */
object ProcessStats {

    data class Snapshot(
        val threads: Int?,
        val fds: Int?,
        val vmRssKb: Long?,
        val nativeHeapAllocatedKb: Long,
        val javaHeapUsedKb: Long,
        /** Debug.MemoryInfo totals (null where the platform does not report them). */
        val totalPssKb: Long?,
        /** `summary.graphics`: GL/EGL mtrack + gfx device memory (swapchains, textures) attributed to the process. */
        val graphicsKb: Long?,
    ) {
        fun toMap(): Map<String, Any?> = linkedMapOf(
            "threads" to threads,
            "fds" to fds,
            "vmRssMb" to vmRssKb?.let(::mb),
            "nativeHeapMb" to mb(nativeHeapAllocatedKb),
            "javaHeapMb" to mb(javaHeapUsedKb),
            "totalPssMb" to totalPssKb?.let(::mb),
            "graphicsMb" to graphicsKb?.let(::mb),
        )
    }

    fun sample(): Snapshot {
        val status = runCatching { File("/proc/self/status").readText() }.getOrNull()
        val runtime = Runtime.getRuntime()
        val memInfo = runCatching { Debug.MemoryInfo().also { Debug.getMemoryInfo(it) } }.getOrNull()
        return Snapshot(
            threads = status?.let { parseStatusValue(it, "Threads")?.toInt() }
                ?: runCatching { File("/proc/self/task").list()?.size }.getOrNull(),
            fds = runCatching { File("/proc/self/fd").list()?.size }.getOrNull(),
            vmRssKb = status?.let { parseStatusValue(it, "VmRSS") },
            nativeHeapAllocatedKb = Debug.getNativeHeapAllocatedSize() / 1024,
            javaHeapUsedKb = (runtime.totalMemory() - runtime.freeMemory()) / 1024,
            totalPssKb = memInfo?.totalPss?.toLong(),
            graphicsKb = memInfo?.getMemoryStat("summary.graphics")?.toLongOrNull(),
        )
    }

    /**
     * Value of a `/proc/self/status` line such as `VmRSS:    123456 kB` or `Threads:  42` (number only, unit dropped);
     * null if the key is missing or not numeric.
     */
    fun parseStatusValue(status: String, key: String): Long? =
        status.lineSequence()
            .firstOrNull { it.startsWith("$key:") }
            ?.substringAfter(':')
            ?.trim()
            ?.split(Regex("\\s+"))
            ?.firstOrNull()
            ?.toLongOrNull()

    private fun mb(kb: Long): Double = Math.round(kb / 1024.0 * 100.0) / 100.0
}

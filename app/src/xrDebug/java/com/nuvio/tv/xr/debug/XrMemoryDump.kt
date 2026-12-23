package com.nuvio.tv.xr.debug

import android.util.Log
import java.io.File

/**
 * BL33: where the graphics memory of this process is. `dumpsys meminfo` only gives one sum ("EGL mtrack"); the kernel
 * tells the size of each dma-buf the process has open, and decoder pictures, window buffers and swapchain images differ
 * in size. Memory of the decoder itself (input buffers, its own work buffers) belongs to other processes: see the ION
 * line of `dumpsys meminfo`.
 */
object XrMemoryDump {
    fun log() {
        Thread({
            val sizes = HashMap<String, Long>()  // inode -> bytes; one buffer can be open more than once
            File("/proc/self/fd").list().orEmpty().forEach { fd ->
                val info = runCatching { File("/proc/self/fdinfo/$fd").readText() }.getOrNull() ?: return@forEach
                val size = field(info, "size") ?: return@forEach
                sizes[runCatching { android.system.Os.stat("/proc/self/fd/$fd").st_ino.toString() }.getOrDefault("fd$fd")] = size
            }
            val groups = sizes.values.groupingBy { it }.eachCount().entries.sortedByDescending { it.key * it.value }
            val rt = Runtime.getRuntime()
            Log.i("NuvioXR", "[memory] dma-bufs=${sizes.size} totalMb=${sizes.values.sum() shr 20} " +
                "javaMb=${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.totalMemory() shr 20} " +
                "sizes=" + groups.take(14).joinToString(" ") { "${it.value}x%.1f".format(it.key / 1048576.0) })
        }, "NuvioXR-memdump").start()
    }

    private fun field(info: String, name: String): Long? =
        if ("exp_name" !in info) null
        else info.lineSequence().firstOrNull { it.startsWith("$name:") }?.substringAfter(':')?.trim()?.toLongOrNull()
}

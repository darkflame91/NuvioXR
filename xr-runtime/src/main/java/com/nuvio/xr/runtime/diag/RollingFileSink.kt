package com.nuvio.xr.runtime.diag

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Appends text lines to [file] and rotates it when it would exceed [maxBytes]: `name` -> `name.1` -> ... ->
 * `name.<maxBackups>` (the oldest is deleted). Not thread-safe: [XrDiag] calls it from one writer thread.
 * Plain java.io so it runs in JVM unit tests.
 */
class RollingFileSink(
    private val file: File,
    private val maxBytes: Long = 1L shl 20,
    private val maxBackups: Int = 3,
) {
    private var out: OutputStream? = null
    private var size = 0L

    fun append(line: String) {
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        if (out == null) open()
        if (size > 0 && size + bytes.size > maxBytes) {
            rotate()
            open()
        }
        val stream = out ?: return
        stream.write(bytes)
        stream.flush()
        size += bytes.size
    }

    fun close() {
        runCatching { out?.close() }
        out = null
    }

    /** The log file and its backups that currently exist, newest first. */
    fun files(): List<File> = (listOf(file) + (1..maxBackups).map { backup(it) }).filter { it.exists() }

    private fun open() {
        file.parentFile?.mkdirs()
        out = FileOutputStream(file, true)
        size = file.length()
    }

    private fun rotate() {
        close()
        backup(maxBackups).delete()
        for (index in maxBackups - 1 downTo 1) {
            val from = backup(index)
            if (from.exists()) from.renameTo(backup(index + 1))
        }
        if (maxBackups >= 1) file.renameTo(backup(1)) else file.delete()
    }

    private fun backup(index: Int) = File(file.parentFile, "${file.name}.$index")
}

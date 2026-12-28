package com.nuvio.xr.runtime

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.nuvio.xr.runtime.diag.RollingFileSink
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Diagnostics hub: the file side of [XrLog], in `xr-diag/` of the app's external files dir.
 * - Every [XrLog] line (logcat tag `NuvioXR`) is also appended to a rolling file `nuvioxr.log` (1 MiB, 3 backups).
 *   Times are UTC. Debug-level lines only in debuggable builds or when the manifest sets meta-data [VERBOSE_META_DATA].
 * Started for every process of the xr flavor by [com.nuvio.xr.runtime.diag.XrDiagInitProvider]. Before [init] (and in
 * JVM tests) the file side is a no-op. File I/O runs on one background thread.
 */
object XrDiag {
    const val DIR_NAME = "xr-diag"
    const val LOG_FILE = "nuvioxr.log"
    const val VERBOSE_META_DATA = "com.nuvio.xr.diag.VERBOSE"

    @Volatile private var appContext: Context? = null
    @Volatile var verbose: Boolean = false
        private set

    // Only touched on the writer thread.
    private var sink: RollingFileSink? = null

    private val writer by lazy {
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "NuvioXR-diag").apply { isDaemon = true } }
    }

    val isInitialized: Boolean get() = appContext != null

    @Synchronized
    fun init(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext ?: context
        verbose = (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 || verboseMetaData(app)
        appContext = app
        writer.execute {
            runCatching { sink = RollingFileSink(File(directory(app), LOG_FILE)) }
        }
        XrLog.i("diag", "file log enabled", "verbose" to verbose)
    }

    /** `<meta-data android:name="com.nuvio.xr.diag.VERBOSE" android:value="true"/>` (set by the xrDebug manifest). */
    private fun verboseMetaData(context: Context): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
            .metaData?.getBoolean(VERBOSE_META_DATA, false) == true
    }.getOrDefault(false)

    /** `xr-diag/` in the external files dir (created if needed). Does disk I/O: not on the main thread. */
    fun directory(context: Context): File {
        val base = runCatching { context.getExternalFilesDir(null) }.getOrNull() ?: context.filesDir
        return File(base, DIR_NAME).apply { mkdirs() }
    }

    /** Called by [XrLog] for every line. */
    internal fun append(level: Char, line: String, throwable: Throwable?) {
        if (appContext == null) return
        if (level == 'D' && !verbose) return
        val text = buildString {
            append(timestamp("yyyy-MM-dd HH:mm:ss.SSS")).append(' ').append(level).append(' ')
            append(Thread.currentThread().name).append(": ").append(line)
            if (throwable != null) append('\n').append(throwable.stackTraceToString().trimEnd())
        }
        runCatching { writer.execute { runCatching { sink?.append(text) } } }
    }

    /** Waits (bounded) until queued log lines are on disk, e.g. before a script pulls the directory. */
    fun flush(timeoutMs: Long = 2_000) {
        if (appContext == null) return
        runCatching { writer.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    /** UTC time in [pattern], e.g. for report names. */
    fun timestamp(pattern: String, millis: Long = System.currentTimeMillis()): String =
        SimpleDateFormat(pattern, Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(millis))

    /**
     * Writes [text] to [target] via `<name>.tmp` + rename, so a reader (e.g. `adb shell` polling) never sees half a
     * file. Blocking I/O.
     */
    fun writeAtomically(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                target.writeText(text, Charsets.UTF_8)
            }
        }
    }
}

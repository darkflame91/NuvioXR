package com.nuvio.xr.runtime

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.nuvio.xr.runtime.diag.CapabilityReport
import com.nuvio.xr.runtime.diag.CapabilityReportJson
import com.nuvio.xr.runtime.diag.ProbeReport
import com.nuvio.xr.runtime.diag.ProbeReportJson
import com.nuvio.xr.runtime.diag.RollingFileSink
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * NuvioXR diagnostics hub: the file side of [XrLog] and the capability reports.
 *
 * - Every [XrLog] line (logcat tag `NuvioXR`) is also appended to a rolling file `xr-diag/nuvioxr.log` (1 MiB,
 *   3 backups) in the app's external files dir (`/sdcard/Android/data/<appId>/files/xr-diag/`, falling back to
 *   internal storage if there is none). Times are UTC. Debug-level lines go to the file only in debuggable builds or
 *   when the manifest sets meta-data [VERBOSE_META_DATA] (xr debug builds do; upstream's debug type is not debuggable).
 * - [writeReport] stores capability reports there as `capabilities-<UTC time>.json` plus `capabilities-latest.json`.
 * - [writeProbeReport] stores feasibility probe results (P0.6) as `probe-<id>-<runId>.json` + `probe-<id>-latest.json`
 *   and refreshes `probes-latest.json`, the index of the latest result of every probe. Probes with a richer own format
 *   (f, g) write it next to that as `probe-<id>-<runId>.detail.json` via [writeAtomically].
 *
 * Started for every process of the xr flavor by [com.nuvio.xr.runtime.diag.XrDiagInitProvider] (declared in this
 * module's manifest, so no upstream code is involved). Before [init] (and in JVM tests) the file side is a no-op.
 * File I/O runs on one background thread.
 */
object XrDiag {
    const val DIR_NAME = "xr-diag"
    const val LOG_FILE = "nuvioxr.log"
    const val LATEST_REPORT = "capabilities-latest.json"
    const val PROBE_INDEX = "probes-latest.json"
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

    /**
     * Writes [report] as `capabilities-<UTC time>.json` and `capabilities-latest.json` (each via a temp file and
     * rename, so a reader never sees half a file). Blocking I/O: call off the main thread. Returns the timestamped file.
     */
    fun writeReport(context: Context, report: CapabilityReport): File {
        val dir = directory(context.applicationContext ?: context)
        val json = CapabilityReportJson.encode(report)
        val file = File(dir, "capabilities-${timestamp("yyyyMMdd-HHmmss")}.json")
        writeAtomically(file, json)
        writeAtomically(File(dir, LATEST_REPORT), json)
        XrLog.i("diag", "report written", "path" to file.absolutePath, "runId" to report.runId, "bytes" to json.length)
        flush()
        return file
    }

    /**
     * Writes a probe report as `probe-<id>-<runId or UTC time>.json` and `probe-<id>-latest.json`, then rebuilds
     * `probes-latest.json` from every `probe-*-latest.json` in the directory (so probes written by other code with the
     * same naming are indexed too). Blocking I/O: call off the main thread. Returns the run-specific file.
     */
    @Synchronized
    fun writeProbeReport(context: Context, report: ProbeReport): File {
        val dir = directory(context.applicationContext ?: context)
        val json = ProbeReportJson.encode(report)
        val id = safeName(report.probe)
        val suffix = report.runId?.let(::safeName)?.takeIf { it.isNotEmpty() } ?: timestamp("yyyyMMdd-HHmmss")
        val file = File(dir, "probe-$id-$suffix.json")
        writeAtomically(file, json)
        writeAtomically(File(dir, "probe-$id-latest.json"), json)
        runCatching { writeProbeIndex(dir) }.onFailure { XrLog.w("diag", "probe index failed", throwable = it) }
        XrLog.i(
            "diag", "probe report written", "probe" to report.probe, "status" to report.status,
            "runId" to report.runId, "path" to file.absolutePath,
        )
        flush()
        return file
    }

    private fun writeProbeIndex(dir: File) {
        val latest = dir.listFiles { f -> f.name.startsWith("probe-") && f.name.endsWith("-latest.json") }
            .orEmpty()
            .mapNotNull { f -> ProbeReportJson.parseOrNull(f.readText(Charsets.UTF_8))?.let { f.name to it } }
            .toMap()
        val index = ProbeReportJson.index(timestamp("yyyy-MM-dd'T'HH:mm:ss'Z'"), latest)
        writeAtomically(File(dir, PROBE_INDEX), ProbeReportJson.encodeIndex(index))
    }

    /** File-name-safe version of an id: anything but letters, digits, '.', '_' and '-' becomes '_'. */
    fun safeName(text: String): String = text.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    /** UTC time in [pattern], e.g. for report names. */
    fun timestamp(pattern: String, millis: Long = System.currentTimeMillis()): String =
        SimpleDateFormat(pattern, Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(millis))

    /**
     * Writes [text] to [target] via `<name>.tmp` + rename, so a reader (e.g. `adb shell` polling) never sees half a
     * file. Blocking I/O. Also used by probes f/g for their detail files.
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

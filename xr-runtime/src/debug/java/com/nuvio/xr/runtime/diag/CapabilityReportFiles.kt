package com.nuvio.xr.runtime.diag

import android.content.Context
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrLog
import java.io.File

private const val LATEST_REPORT = "capabilities-latest.json"

/**
 * Writes [report] as `capabilities-<UTC time>.json` and `capabilities-latest.json` in [XrDiag]'s directory. Blocking
 * I/O: call off the main thread. Returns the timestamped file.
 */
fun XrDiag.writeReport(context: Context, report: CapabilityReport): File {
    val dir = directory(context.applicationContext ?: context)
    val json = CapabilityReportJson.encode(report)
    val file = File(dir, "capabilities-${timestamp("yyyyMMdd-HHmmss")}.json")
    writeAtomically(file, json)
    writeAtomically(File(dir, LATEST_REPORT), json)
    XrLog.i("diag", "report written", "path" to file.absolutePath, "runId" to report.runId, "bytes" to json.length)
    flush()
    return file
}

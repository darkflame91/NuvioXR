package com.nuvio.tv.xr.player

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log

/**
 * P2.13: whether the app's last process died in the theater. Films open there by themselves, so a theater that takes the app down
 * would do it again at every start; the first film after that opens in the window. Needs Android 11 (every headset has it).
 *
 * The system keeps a few bytes given by the app ([mark]) with the reason of the process's end, so nothing is written to disk.
 */
internal object XrTheaterCrash {
    private val IN_THEATER = byteArrayOf(1)
    private var taken = false

    fun mark(context: Context, inTheater: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            context.getSystemService(ActivityManager::class.java).setProcessStateSummary(if (inTheater) IN_THEATER else null)
        }
    }

    /** True at most once per process, for the first film. */
    @Synchronized
    fun takeLast(context: Context): Boolean {
        if (taken || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        taken = true
        return runCatching {
            val last = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(null, 0, 5).firstOrNull { it.processName == context.packageName } ?: return false
            val inTheater = last.processStateSummary?.contentEquals(IN_THEATER) == true
            if (inTheater) Log.i("NuvioXR", "start mode: the app ended in the theater, reason=${last.reason} status=${last.status}")
            inTheater && isFailure(last.reason)
        }.getOrDefault(false)
    }

    /** Not the ends a person or the system asked for: stopping, updating or uninstalling the app, switching the headset off. */
    internal fun isFailure(reason: Int): Boolean = when (reason) {
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE, ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> true
        else -> false
    }
}

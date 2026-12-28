package com.nuvio.tv.xr.player

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.lifecycle.Lifecycle
import java.io.File

/**
 * P2.13: whether the app's last process died in the theater. Films open there by themselves, so a theater that takes the app down
 * would do it again at every start; after such an end films open in the window,
 * for as long as this process lives or until the viewer chooses the theater ([XrStartMode.remember]).
 *
 * From Android 11 the system keeps a few bytes given by the app ([mark]) with the reason of the process's end, so nothing is
 * written to disk. Android 10 (Quest 1, Pico 4 and Neo 3, Vive Focus 3 and XR Elite) keeps no reason: there a file exists while
 * the theater is in front ([Marker], D130).
 */
internal object XrTheaterCrash {
    private val IN_THEATER = byteArrayOf(1)
    private val verdict = Verdict()

    fun mark(context: Context, inTheater: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return marker(context).set(inTheater)
            context.getSystemService(ActivityManager::class.java).setProcessStateSummary(if (inTheater) IN_THEATER else null)
        }
    }

    /** The theater's activity went to the background or came back. From Android 11 the system knows ([isFailure]). */
    fun onTheater(context: Context, state: PlayerHandoff.State, event: Lifecycle.Event) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
        inFront(state, event)?.let { mark(context, it) }
    }

    /**
     * Null = no change. Asleep or at home the system or the viewer may end the app, which is no crash. While the theater starts
     * or closes, a stop is part of that, and a crash there counts.
     */
    internal fun inFront(state: PlayerHandoff.State, event: Lifecycle.Event): Boolean? = when {
        state == PlayerHandoff.State.WINDOW -> null
        event == Lifecycle.Event.ON_START -> true
        event == Lifecycle.Event.ON_STOP && state == PlayerHandoff.State.IMMERSIVE -> false
        else -> null
    }

    /** The same answer for every film of this process, false once [dismiss] has run. */
    fun crashedLast(context: Context): Boolean = verdict.get { readLast(context) }

    /** The viewer chose the theater themselves. */
    fun dismiss() = verdict.dismiss()

    private fun readLast(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return runCatching { marker(context).take() }.getOrDefault(false)
        return runCatching {
            val last = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(null, 0, 5).firstOrNull { it.processName == context.packageName } ?: return false
            val inTheater = last.processStateSummary?.contentEquals(IN_THEATER) == true
            if (inTheater) {
                Log.i("NuvioXR", "start mode: the app ended in the theater, reason=${last.reason} status=${last.status} " +
                    "importance=${last.importance}")
            }
            inTheater && isFailure(last.reason, last.importance, last.status, ActivityManager.isLowMemoryKillReportSupported())
        }.getOrDefault(false)
    }

    private fun marker(context: Context) = Marker(File(context.noBackupFilesDir, "xr_theater_in_front"), verdict)

    /**
     * Below Android 11: the [file] is there while the theater is in front, so one left by the last process means that it ended
     * there. Why is unknown: stopping the app from the system's menu over the theater, or an empty battery, count as well and
     * cost a film in the window; a crash that didn't count could come back at every film.
     */
    internal class Marker(private val file: File, private val verdict: Verdict) {
        fun set(inTheater: Boolean) {
            verdict.get(::take)  // The last process's file, before this one's replaces it.
            if (inTheater) file.createNewFile() else file.delete()
        }

        /** Once: an app that then ends without a theater is no second crash. */
        fun take(): Boolean {
            val left = file.exists()
            if (left) {
                Log.i("NuvioXR", "start mode: the app ended with the theater in front")
                file.delete()
            }
            return left
        }
    }

    /** Reads once and keeps the answer, until [dismiss]. */
    internal class Verdict {
        private var answer: Boolean? = null

        @Synchronized
        fun get(read: () -> Boolean): Boolean = answer ?: read().also { answer = it }

        @Synchronized
        fun dismiss() {
            answer = false
        }
    }

    /**
     * Not the ends a person or the system asked for: stopping, updating or uninstalling the app, switching the headset off.
     * The theater stays alive while the headset is off or at home, where the system ends idle apps for memory, resource use or
     * not answering: those three count only if the app was in front ([importance], `ApplicationExitInfo.getImportance`). Where the
     * system can't tell a kill for memory ([memoryKillsReported]), it comes as signal 9 ([status]).
     */
    internal fun isFailure(reason: Int, importance: Int, status: Int = 0, memoryKillsReported: Boolean = true): Boolean = when (reason) {
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> true
        ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
            importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        ApplicationExitInfo.REASON_SIGNALED -> !memoryKillsReported && status == SIGKILL &&
            importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        else -> false
    }

    private const val SIGKILL = 9
}

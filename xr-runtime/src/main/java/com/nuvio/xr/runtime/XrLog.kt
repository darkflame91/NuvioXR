package com.nuvio.xr.runtime

import android.util.Log

/**
 * Structured logging for NuvioXR. Every line uses logcat tag [TAG] (`NuvioXR`, shared with the native code) and the
 * form `[component] message key=value ...`, so `adb logcat -s NuvioXR` shows the whole XR story in order.
 * Every line also goes to the rolling file `xr-diag/nuvioxr.log` once [XrDiag] is initialized (debug lines only in
 * debuggable builds). Native code logs to logcat only (same tag).
 *
 * P6.7b: exception messages can hold addresses, host names and file names, so outside verbose (debug) builds a
 * throwable is written as its classes and stack frames only. Callers must not put a message into [fields] either.
 */
object XrLog {
    const val TAG = "NuvioXR"

    fun d(component: String, message: String, vararg fields: Pair<String, Any?>) {
        val line = format(component, message, fields)
        Log.d(TAG, line)
        XrDiag.append('D', line, null)
    }

    fun i(component: String, message: String, vararg fields: Pair<String, Any?>) {
        val line = format(component, message, fields)
        Log.i(TAG, line)
        XrDiag.append('I', line, null)
    }

    fun w(component: String, message: String, vararg fields: Pair<String, Any?>, throwable: Throwable? = null) {
        val line = format(component, message, fields)
        val shown = throwable?.let { if (XrDiag.verbose) it else withoutMessages(it) }
        Log.w(TAG, line, shown)
        XrDiag.append('W', line, shown)
    }

    fun e(component: String, message: String, vararg fields: Pair<String, Any?>, throwable: Throwable? = null) {
        val line = format(component, message, fields)
        val shown = throwable?.let { if (XrDiag.verbose) it else withoutMessages(it) }
        Log.e(TAG, line, shown)
        XrDiag.append('E', line, shown)
    }

    /** A copy of [throwable] and its causes with class names and stack frames, but none of the messages. */
    fun withoutMessages(throwable: Throwable, depth: Int = 0): Throwable {
        val cause = throwable.cause?.takeIf { it !== throwable && depth < MAX_CAUSES }
        return Redacted(throwable.javaClass.name, cause?.let { withoutMessages(it, depth + 1) })
            .also { it.stackTrace = throwable.stackTrace }
    }

    private class Redacted(private val type: String, cause: Throwable?) : Throwable(null, cause) {
        override fun toString() = type
    }

    private const val MAX_CAUSES = 8

    /** `[component] message k1=v1 k2=v2`; values containing spaces are quoted. */
    fun format(component: String, message: String, fields: Array<out Pair<String, Any?>>): String =
        buildString {
            append('[').append(component).append("] ").append(message)
            for ((key, value) in fields) {
                val text = value.toString()
                append(' ').append(key).append('=')
                if (text.isEmpty() || text.any { it.isWhitespace() }) append('"').append(text).append('"') else append(text)
            }
        }
}

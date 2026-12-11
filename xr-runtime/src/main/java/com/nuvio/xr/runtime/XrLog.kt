package com.nuvio.xr.runtime

import android.util.Log

/**
 * Structured logging for NuvioXR. Every line uses logcat tag [TAG] (`NuvioXR`, shared with the native code) and the
 * form `[component] message key=value ...`, so `adb logcat -s NuvioXR` shows the whole XR story in order.
 * Every line also goes to the rolling file `xr-diag/nuvioxr.log` once [XrDiag] is initialized (debug lines only in
 * debuggable builds). Native code logs to logcat only (same tag).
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
        Log.w(TAG, line, throwable)
        XrDiag.append('W', line, throwable)
    }

    fun e(component: String, message: String, vararg fields: Pair<String, Any?>, throwable: Throwable? = null) {
        val line = format(component, message, fields)
        Log.e(TAG, line, throwable)
        XrDiag.append('E', line, throwable)
    }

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

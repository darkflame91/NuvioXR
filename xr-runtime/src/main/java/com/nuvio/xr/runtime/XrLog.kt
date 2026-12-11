package com.nuvio.xr.runtime

import android.util.Log

/**
 * Structured logging for NuvioXR. Every line uses logcat tag [TAG] (`NuvioXR`, shared with the native code) and the
 * form `[component] message key=value ...`, so `adb logcat -s NuvioXR` shows the whole XR story in order.
 * P0.3 adds the rolling file sink (`xr-diag/`) behind the same calls.
 */
object XrLog {
    const val TAG = "NuvioXR"

    fun d(component: String, message: String, vararg fields: Pair<String, Any?>) {
        Log.d(TAG, format(component, message, fields))
    }

    fun i(component: String, message: String, vararg fields: Pair<String, Any?>) {
        Log.i(TAG, format(component, message, fields))
    }

    fun w(component: String, message: String, vararg fields: Pair<String, Any?>, throwable: Throwable? = null) {
        Log.w(TAG, format(component, message, fields), throwable)
    }

    fun e(component: String, message: String, vararg fields: Pair<String, Any?>, throwable: Throwable? = null) {
        Log.e(TAG, format(component, message, fields), throwable)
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

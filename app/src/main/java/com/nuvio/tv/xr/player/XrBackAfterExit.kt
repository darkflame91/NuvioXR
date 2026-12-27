package com.nuvio.tv.xr.player

import android.view.KeyEvent

/**
 * P2.14: drops a BACK press that reaches a 2D window but was meant for the theater of a film just left: the second half of a
 * quick double press of B/Y, which must not go back one more 2D screen. That is a press that began
 * - less than [DOUBLE_PRESS_MS] after the film was left, or [CLOSING_MS] while the theater still closes ([PlayerHandoff.filmLeft]);
 * - or, until [RETURN_MS] after it, before the window had the input for [SEEN_MS]: the headset's shell can hide the window for
 *   seconds, and who presses B again and again meanwhile has not seen the screen it would act on.
 *
 * A press is dropped or passed on as a whole. One per window, pure (JVM-tested), main thread, times in `uptimeMillis`.
 */
class XrBackAfterExit(
    private val closing: () -> Boolean = { PlayerSessionBroker.filmLeft },
    private val leftAtMs: () -> Long? = { PlayerSessionBroker.filmLeftAtMs },
) {
    private var dropping = false
    private var focusAtMs = 0L

    /** The window got the input. */
    fun onFocus(nowMs: Long) {
        focusAtMs = nowMs
    }

    /** Whether this key event must not reach the window. [downTimeMs]: `KeyEvent.getDownTime`. */
    fun drops(keyCode: Int, action: Int, repeatCount: Int, downTimeMs: Long): Boolean {
        if (keyCode != KeyEvent.KEYCODE_BACK) return false
        if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) dropping = tooEarly(downTimeMs)
        val drop = dropping
        if (action == KeyEvent.ACTION_UP) dropping = false
        return drop
    }

    private fun tooEarly(downTimeMs: Long): Boolean {
        val sinceLeft = downTimeMs - (leftAtMs() ?: return false)
        return sinceLeft < (if (closing()) CLOSING_MS else DOUBLE_PRESS_MS) ||
            sinceLeft < RETURN_MS && downTimeMs - focusAtMs < SEEN_MS
    }

    companion object {
        const val DOUBLE_PRESS_MS = 1_000L
        const val CLOSING_MS = 2_000L
        const val RETURN_MS = 8_000L
        const val SEEN_MS = 300L
    }
}

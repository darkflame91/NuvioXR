package com.nuvio.tv.xr.player

import android.view.KeyEvent

/**
 * P2.14: drops a BACK press that reaches a 2D window but was meant for the theater of a film just left: the second half of a
 * quick double press of B/Y, which must not go back one more 2D screen. That is a press while the theater still closes
 * ([PlayerHandoff.filmLeft]) or that began less than [DOUBLE_PRESS_MS] after the film was left: the window takes the input
 * 0.3-3 s after that, and Android keeps keys for a window that is about to come. A press is dropped or passed on as a whole. One
 * per window, pure (JVM-tested), main thread.
 */
class XrBackAfterExit(
    private val closing: () -> Boolean = { PlayerSessionBroker.filmLeft },
    private val leftAtMs: () -> Long? = { PlayerSessionBroker.filmLeftAtMs },
) {
    private var dropping = false

    /** Whether this key event must not reach the window. [downTimeMs]: `KeyEvent.getDownTime`. */
    fun drops(keyCode: Int, action: Int, repeatCount: Int, downTimeMs: Long): Boolean {
        if (keyCode != KeyEvent.KEYCODE_BACK) return false
        if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
            val left = leftAtMs()
            dropping = closing() || (left != null && downTimeMs - left < DOUBLE_PRESS_MS)
        }
        val drop = dropping
        if (action == KeyEvent.ACTION_UP) dropping = false
        return drop
    }

    companion object {
        const val DOUBLE_PRESS_MS = 1_000L
    }
}

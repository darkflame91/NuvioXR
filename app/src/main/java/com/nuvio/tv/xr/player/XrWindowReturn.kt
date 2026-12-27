package com.nuvio.tv.xr.player

/**
 * Watches the 2D window after the theater was left. The headset's shell brings the window up, hides it while it loads its
 * 3D home and shows it again when that is loaded (Quest 2: about 1.5 s). Sometimes that home never finishes loading; the
 * window then stays hidden behind the shell's loading page until it is started once more (Meta knows it as "2D panel not
 * reappearing after finishing an immersive activity").
 *
 * Pure, one instance per return, asked every [CHECK_MS]. A window that was up for [STEADY_CHECKS] checks in a row has come
 * back: where the viewer goes from there is not undone.
 */
internal class XrWindowReturn {
    enum class Step { WAIT, SHOW_AGAIN, DONE }

    private var checks = 0
    private var steady = 0
    private var shownAgain = 0

    /** [visible]: started or resumed. Behind a system menu or dialog the window is only started: that is the viewer's doing. */
    fun onCheck(visible: Boolean): Step {
        checks++
        steady = if (visible) steady + 1 else 0
        if (steady >= STEADY_CHECKS) return Step.DONE
        if (visible || checks < SHOW_AGAIN_AFTER * (shownAgain + 1)) return Step.WAIT
        if (shownAgain == MAX_SHOW_AGAIN) return Step.DONE
        shownAgain++
        return Step.SHOW_AGAIN
    }

    companion object {
        const val CHECK_MS = 500L

        /** Longer than the short look the window gets before the shell hides it (about 0.2 s). */
        const val STEADY_CHECKS = 3

        /** 3 s and 6 s after leaving: Android lets an app start its window for 10 s after its last activity closed. */
        const val SHOW_AGAIN_AFTER = 6
        const val MAX_SHOW_AGAIN = 2
    }
}

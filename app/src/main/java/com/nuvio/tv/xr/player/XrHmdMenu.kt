package com.nuvio.tv.xr.player

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * P3.3b: open / closed state of the HMD view-settings menu on the immersive controls panel (R8; ARCHITECTURE.md §4,
 * §9 "Menu (P3.3b)"; D76). XR-owned; lives in src/main because the HMD button ([XrPlayerControlsSlot.ExtraButtons],
 * hook H7a) compiles in every flavor. The menu itself is src/xr (`XrViewMenu`), passed to
 * [XrPlayerControlsSlot.PanelContent] by the theater, so nothing here references view settings.
 *
 * While open, the panel shows the menu instead of the controls ([XrPlayerControlsLink.controlsShowing] is true, so
 * theater keys reach it), and theater BACK (B/Y, system BACK) closes it before the player's back chain runs.
 * Snapshot state; main thread.
 */
object XrHmdMenu {
    var isOpen: Boolean by mutableStateOf(false)
        private set

    fun open() {
        if (isOpen) return
        isOpen = true
        Log.i(TAG, "[view] menu open")
    }

    /** The HMD button. */
    fun toggle() {
        if (isOpen) close() else open()
    }

    /**
     * Closes the menu; with [showControls] the controls come back (as after pointer activity). False when it was not
     * open (BACK then goes on to the player).
     */
    fun close(showControls: Boolean = true): Boolean {
        if (!isOpen) return false
        isOpen = false
        Log.i(TAG, "[view] menu close")
        if (showControls) XrPlayerControlsLink.showControls()
        return true
    }

    private const val TAG = "NuvioXR"
}

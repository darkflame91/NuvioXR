package com.nuvio.tv.xr

import com.nuvio.tv.xr.player.PlayerHandoff
import com.nuvio.tv.xr.player.XrPlayerControlsLink

/**
 * P6.7b: whether a launch of the exported [XrPlayerActivity] is one nothing in the app asked for. The app's own request
 * leaves [PlayerHandoff.State.WINDOW] before it starts the activity (`PlayerHandoff.enter`), so a launch that finds the
 * machine there comes from outside: another app, or the system restoring the activity in a new process.
 * Debug builds allow everything (adb scripts, probes). EXIT_IMMERSIVE is never refused: the handoff sends it itself,
 * also from WINDOW.
 */
object XrLaunchGate {
    /** [theaterExpected]: a theater the app asked for and then took back is still to come; it is closed the usual way. */
    fun isStrayLaunch(debugBuild: Boolean, action: String?, state: PlayerHandoff.State, theaterExpected: Boolean): Boolean =
        !debugBuild && action != XrPlayerControlsLink.ACTION_EXIT_IMMERSIVE &&
            state == PlayerHandoff.State.WINDOW && !theaterExpected
}

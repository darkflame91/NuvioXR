package com.nuvio.tv.xr.player

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * D69: leaves the theater once [PlayerHandoff.needsWindow] has turned true and held for [PlayerHandoff.NEEDS_WINDOW_SETTLE_MS].
 * Only a change counts, not the first value. One at a time, pure (JVM-tested), main thread.
 */
internal class NeedsWindowWatch(private val leave: () -> Unit) {
    /** The last value that held; null: none seen yet. */
    private var needed: Boolean? = null

    suspend fun watch(needsWindow: Flow<Boolean>) {
        needed = null
        needsWindow.distinctUntilChanged().collectLatest { now ->
            if (now && needed == false) {
                delay(PlayerHandoff.NEEDS_WINDOW_SETTLE_MS)
                needed = true
                leave()
            } else {
                needed = now
            }
        }
    }

    /**
     * The viewer wants out while the window is needed. BL62: not before it has settled, else a next-episode card that is about
     * to appear lands in the 2D player; [watch] then leaves, or the card shows here.
     */
    fun onExit() {
        if (needed != false) leave()
    }
}

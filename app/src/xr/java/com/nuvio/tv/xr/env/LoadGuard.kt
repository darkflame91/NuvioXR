package com.nuvio.tv.xr.env

import kotlin.math.abs

/**
 * P7.1 (review M2): the film comes first. Watches the display times of the frames while a scene or the back-glow is on
 * and says what to give up when the headset misses too many. One step at a time, each judged on a fresh window; never
 * back up by itself. Pure; JVM-tested. Render thread, except
 * [settle] and [onPlayer].
 */
class LoadGuard {
    enum class Step { GLOW_OFF, LIGHTER_SCENE, SCENE_OFF }

    private var lighter = false
    private var hadGlow = false
    private var hadScene = false
    private var lastNs = 0L
    private var countFromNs = 0L  // 0 = settles anew from the next frame
    private var frames = 0
    private var missed = 0
    @Volatile private var settleAsked = false
    private var positionMs = 0L  // main thread

    /** Share of missed frames in the last window that led to a step, for the log. */
    var missedShare = 0f
        private set

    /** Any thread: something else keeps the headset busy for a moment (a new film). */
    fun settle() {
        settleAsked = true
    }

    /**
     * Main thread, several times a second: where the film is. After a seek and while it buffers, the decoder and the loader
     * run at full speed for a moment, which says nothing about the scene: true then.
     */
    fun onPlayer(positionMs: Long, buffering: Boolean): Boolean {
        val busy = buffering || abs(positionMs - this.positionMs) > SEEK_MS
        this.positionMs = positionMs
        if (busy) settle()
        return busy
    }

    /**
     * [visible]: the frame is drawn for a viewer, and no scene is loading. [glow], [scene]: what is on now. Counts gaps, not
     * the frames lost in them, so a single long stop is not taken for constant overload.
     */
    fun onFrame(displayNs: Long, periodNs: Long, visible: Boolean, glow: Boolean, scene: Boolean): Step? {
        if (!glow && !scene) {
            hadGlow = false
            hadScene = false
            lastNs = 0
            return null
        }
        val gap = displayNs - lastNs
        val interrupted = lastNs == 0L || gap <= 0 || gap > SLEEP_NS || !visible || periodNs <= 0
        lastNs = displayNs
        if (interrupted || settleAsked || glow != hadGlow || scene != hadScene) {
            settleAsked = false
            hadGlow = glow
            hadScene = scene
            restart(displayNs)
            return null
        }
        if (displayNs < countFromNs) return null
        frames++
        if (gap * 2 > periodNs * 3) missed++
        if (displayNs - countFromNs < WINDOW_NS) return null
        val share = missed.toFloat() / (frames + missed)
        restart(displayNs)
        if (share < MISSED_LIMIT) {
            countFromNs = displayNs  // goes on without settling
            return null
        }
        missedShare = share
        return when {
            glow -> Step.GLOW_OFF
            !lighter -> Step.LIGHTER_SCENE.also { lighter = true }
            else -> Step.SCENE_OFF
        }
    }

    private fun restart(nowNs: Long) {
        countFromNs = nowNs + SETTLE_NS
        frames = 0
        missed = 0
    }

    companion object {
        const val SETTLE_NS = 3_000_000_000L
        const val WINDOW_NS = 5_000_000_000L
        const val MISSED_LIMIT = 0.05f
        /** Longer than this without a frame: the headset slept or the app was away. */
        const val SLEEP_NS = 1_000_000_000L
        /** A longer step between two looks at the film's position is a seek, also at double speed with a busy main thread. */
        const val SEEK_MS = 3_000L
    }
}

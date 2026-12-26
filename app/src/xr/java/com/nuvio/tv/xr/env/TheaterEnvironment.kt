package com.nuvio.tv.xr.env

import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.nuvio.tv.xr.view.XrEnvironmentMode
import com.nuvio.xr.runtime.SceneState
import com.nuvio.xr.runtime.XrEnvironment
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.depth.DepthYield
import com.nuvio.xr.runtime.math.ScreenRig
import com.nuvio.xr.runtime.math.UvRect

/**
 * P7.1 (D98): puts the chosen surroundings on the [session]: black, passthrough, or a scene with the state it needs per
 * frame (recenter, the film's place, the house lights). Main thread, except [onFrame].
 */
class TheaterEnvironment(
    private val session: XrImmersiveSession,
    /** Main thread: the headset cannot keep up (LoadGuard); [LoadGuard.Step.LIGHTER_SCENE] is done here already. */
    private val onTooSlow: (LoadGuard.Step, XrEnvironmentMode) -> Unit,
    private val player: () -> Player?,
) {
    private val main = Handler(Looper.getMainLooper())
    private var mode = XrEnvironmentMode.BLACK
    @Volatile private var spec: EnvironmentSpec? = null
    @Volatile private var sceneReady = false
    @Volatile private var glowOn = false
    private val guard = LoadGuard()
    @Volatile private var depthYield: DepthYield? = null
    private var watchedPlayer: Player? = null
    private var watchedItem: MediaItem? = null
    private var closed = false

    @Volatile private var state = SceneState()
    @Volatile private var film = FilmState.BUSY
    /** Replaced for every scene, so each starts with the lights the player's state asks for. */
    @Volatile private var lights = HouseLights()
    private var lastFrameNs = 0L  // render thread

    /** A listener would have to follow every player change; a look ten times a second is enough for lights. */
    private val watchPlayer = object : Runnable {
        override fun run() {
            if (closed || (spec == null && !glowOn && depthYield == null)) return
            lookAtPlayer()
            main.postDelayed(this, WATCH_MS)
        }
    }

    private fun lookAtPlayer() {
        val p = player()
        val item = p?.currentMediaItem
        if (p !== watchedPlayer || item != watchedItem) {
            watchedPlayer = p
            watchedItem = item
            guard.settle()
            restartDepthYield()
        }
        if (p != null && guard.onPlayer(p.currentPosition, buffering = p.playbackState == Player.STATE_BUFFERING)) depthYield?.settle()
        film = if (p == null) FilmState.BUSY else HouseLights.filmState(p.playWhenReady,
            ready = p.playbackState == Player.STATE_READY, ended = p.playbackState == Player.STATE_ENDED)
    }

    fun setMode(value: XrEnvironmentMode) {
        if (closed || value == mode) return
        XrLog.i(COMPONENT, "environment", "from" to mode, "to" to value)
        mode = value
        val next = EnvironmentSpec.of(value)
        sceneReady = false
        if (next != null) {
            lookAtPlayer()  // before the lights take their first step, which may already come from the next frame
            lights = HouseLights(next.lights)
        }
        spec = next
        restartDepthYield()
        watch()
        val passthrough = value == XrEnvironmentMode.PASSTHROUGH
        if (passthrough != (session.environment == XrEnvironment.PASSTHROUGH)) {
            session.setEnvironment(if (passthrough) XrEnvironment.PASSTHROUGH else XrEnvironment.BLACK)
        }
        session.setScene(next?.folder.orEmpty())
    }

    /** The back-glow is on: only the guard cares. */
    fun setGlow(on: Boolean) {
        if (closed || on == glowOn) return
        glowOn = on
        if (on) depthYield?.settle() else restartDepthYield()
        watch()
    }

    /** Something else loads the headset for a moment (the depth model): the guards settle anew. */
    fun settle() {
        guard.settle()
        depthYield?.settle()
    }

    /** The scene in [folder] is on the screen: from now on its cost counts. */
    fun onSceneReady(folder: String) {
        if (folder == spec?.folder) sceneReady = true
    }

    /** BL52 b: the depth model of 2D to 3D runs on the graphics chip (it is loaded) or no longer does. */
    fun setDepthOnGpu(on: Boolean) {
        if (closed || on == (depthYield != null)) return
        depthYield = if (on) DepthYield() else null
        guard.settle()
        watch()
    }

    /** Another film, another room or less of it: the depth model may try its full pace again. */
    private fun restartDepthYield() {
        if (depthYield != null) depthYield = DepthYield()
    }

    /** Any thread: the part of its normal pace that the depth model may use. */
    val depthShare: Float get() = depthYield?.share ?: 1f

    private fun watch() {
        main.removeCallbacks(watchPlayer)
        session.surroundingsClock = if (spec != null || glowOn || depthYield != null) ::onFrame else null
        watchPlayer.run()
    }

    /**
     * Where the film is: [rect] of the scene's rig, null while nothing is on the screen. [covers]: it is really drawn
     * there (not in the small window of the end page).
     */
    fun setFilm(yawDeg: Float, rect: UvRect?, covers: Boolean) {
        val s = spec ?: return
        // Without the recenter yaw: the native side turns the whole scene.
        state = SceneState(yawDeg, film = rect?.let { ScreenRig(s.rig(0f)).surface(it) }, filmCovers = covers)
    }

    /** Render thread. */
    private fun onFrame(displayNs: Long, periodNs: Long, visible: Boolean) {
        val inScene = spec != null
        val counts = visible && (!inScene || sceneReady)
        depthYield?.let { depth ->
            if (depth.onFrame(displayNs, periodNs, counts)) {
                XrLog.i(COMPONENT, "[depth3d] depth gives way", "missedPct" to depth.missedShare * 100, "share" to depth.share)
                guard.settle()  // the film and the room are judged again without that load
            }
        }
        guard.onFrame(displayNs, periodNs, counts, glowOn, inScene)?.let { step ->
            val missedPct = (guard.missedShare * 100).toInt()
            main.post { giveUp(step, missedPct) }
        }
        if (!inScene) return
        val dt = if (lastFrameNs == 0L) 0f else (displayNs - lastFrameNs) / 1e9f
        lastFrameNs = displayNs
        session.setSceneState(state.copy(paused = lights.step(film, dt)))
    }

    private fun giveUp(step: LoadGuard.Step, missedPct: Int) {
        if (closed || (if (step == LoadGuard.Step.GLOW_OFF) !glowOn else spec == null)) return
        XrLog.w(COMPONENT, "too slow", "missedPct" to missedPct, "environment" to mode, "step" to step)
        if (step == LoadGuard.Step.LIGHTER_SCENE) {
            session.setSceneQuality(samples = 2, scale = 0.8f, foveation = 3)
            restartDepthYield()
        }
        onTooSlow(step, mode)
    }

    fun close() {
        closed = true
        main.removeCallbacks(watchPlayer)
        session.surroundingsClock = null
        // The session ends with the theater and frees the scene in its teardown.
    }

    private companion object {
        const val COMPONENT = "environment"
        const val WATCH_MS = 100L
    }
}

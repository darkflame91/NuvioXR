package com.nuvio.tv.xr.probe

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.MainActivity
import com.nuvio.tv.xr.XrPlayerActivity
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrExternalTexture
import com.nuvio.xr.runtime.XrImmersiveSession
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrQuad
import com.nuvio.xr.runtime.XrSessionState
import com.nuvio.xr.runtime.diag.ProbeRecorder
import com.nuvio.xr.runtime.diag.ProbeStatus
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Vec3
import kotlin.math.abs

/**
 * Probe e (PROBE-ONLY): hybrid switch MainActivity (2D panel) ↔ XrPlayerActivity (immersive) with one ExoPlayer
 * kept in this process-level holder across the switches. Sequence: immersive (initial) → 2D → immersive → 2D, holding
 * each for [HOLD_MS] once its first frame is shown. In immersive the player renders into an external texture; in 2D
 * into a small probe-only TextureView added on top of MainActivity's content at runtime (no upstream file changes; the
 * real 2D surface is the PlayerScreen's, P2.6 / hook H4). Logs every activity lifecycle event of the process, the
 * time to first frame after each swap, and whether the player kept playing (same instance, position continuity).
 */
object HybridSwitchProbe {

    private const val HOLD_MS = 6_000L
    private const val SWAP_TIMEOUT_MS = 20_000L
    private const val TAG = "probe-e"

    private var run: Run? = null

    /** The per-activity part, created by XrPlayerActivity for `probe=e`. */
    fun vrLeg(host: ProbeHost): ImmersiveProbe = VrLeg(host)

    private class VrLeg(private val host: ProbeHost) : ImmersiveProbe {
        override val id = "e"

        override fun start() {
            val current = run ?: Run(host).also { run = it }
            current.onVrVisible(host)
        }

        override fun onSessionState(state: XrSessionState) {
            run?.recorder?.event("xrSession", state.name)
        }

        override fun onSessionEnded(xrResultCode: Int, reason: String) {
            run?.onVrSessionEnded(host, xrResultCode, reason)
        }

        override fun onStartTimeout() {
            val current = run ?: Run(host).also { run = it }
            current.abort("immersive session never became visible (headset off-head / system dialog?)")
            host.exitImmersive()
        }
    }

    private enum class Direction { INITIAL_VR, VR_TO_FLAT, FLAT_TO_VR }

    private class Swap(val direction: Direction, val startNs: Long, val positionMs: Long)

    private class Run(first: ProbeHost) : Application.ActivityLifecycleCallbacks {
        val app: Application = first.activity.application
        val runId = first.runId
        val url = first.request.url ?: XrProbes.DEFAULT_1080P_H264
        val recorder = ProbeRecorder("e", "Hybrid switch MainActivity ↔ XrPlayerActivity", runId)
        private val main = Handler(Looper.getMainLooper())
        private val pid = Process.myPid()
        val player: ExoPlayer = ProbePlayers.create(app, recorder, "player")
        private val playerIdentity = System.identityHashCode(player)
        private val plan = ArrayDeque(listOf(Direction.VR_TO_FLAT, Direction.FLAT_TO_VR, Direction.VR_TO_FLAT))
        private val swaps = ArrayList<Map<String, Any?>>()
        private var pending: Swap? = Swap(Direction.INITIAL_VR, first.createdNs, 0)
        private var vrHost: ProbeHost? = null
        private var vrTexture: XrExternalTexture? = null
        private var vrVisibleNs = 0L
        private var overlay: TextureView? = null
        private var overlaySurface: Surface? = null
        private var finished = false
        private val timeout = Runnable { abort("swap ${pending?.direction} did not show a frame within ${SWAP_TIMEOUT_MS} ms") }

        init {
            app.registerActivityLifecycleCallbacks(this)
            recorder.event("start", "url=$url pid=$pid player=$playerIdentity")
            player.setMediaItem(MediaItem.fromUri(url))
            player.repeatMode = Player.REPEAT_MODE_ONE
            player.prepare()
            player.playWhenReady = true
            main.postDelayed(timeout, SWAP_TIMEOUT_MS)
        }

        // --- immersive side ---

        fun onVrVisible(host: ProbeHost) {
            if (finished) return
            vrHost = host
            vrVisibleNs = System.nanoTime()
            recorder.event("vrVisible", "activity=${System.identityHashCode(host.activity)}")
            host.session.createExternalTexture { texture ->
                if (finished) return@createExternalTexture
                vrTexture = texture
                val session = host.session
                session.setQuad(XrQuad(QUAD_ID, Pose(Vec3(0f, 0f, -2.5f)), 2.4f, 1.35f, XrQuad.Content.EXTERNAL_TEXTURE, texture.id))
                var seen = false
                session.frameListener = XrImmersiveSession.FrameListener { frame ->
                    val latch = frame.latches.firstOrNull { it.textureId == texture.id } ?: return@FrameListener
                    if (!seen) {
                        seen = true
                        main.post { onFirstFrame(latch.latchNs, latch.displayNs) }
                    }
                }
                player.setVideoSurface(texture.surface)
                recorder.event("surface", "vr texture ${texture.id}")
            }
        }

        fun onVrSessionEnded(host: ProbeHost, result: Int, reason: String) {
            recorder.event("vrSessionEnded", "$reason ($result)")
            if (host === vrHost) {
                // Expected only during a VR → 2D swap.
                if (pending?.direction != Direction.VR_TO_FLAT && !finished) {
                    abort("immersive session ended outside a swap: $reason ($result)")
                }
                vrHost = null
                vrTexture = null
            }
        }

        // --- 2D side ---

        private fun attachOverlay(activity: Activity) {
            if (overlay != null) return
            val view = TextureView(activity)
            view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                private var seen = false
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    val surface = Surface(st)
                    overlaySurface = surface
                    player.setVideoSurface(surface)
                    recorder.event("surface", "2D overlay ${width}x$height")
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    overlaySurface?.let { player.clearVideoSurface(it); it.release() }
                    overlaySurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                    if (!seen) {
                        seen = true
                        val now = System.nanoTime()
                        onFirstFrame(now, now)
                    }
                }
            }
            activity.addContentView(view, FrameLayout.LayoutParams(960, 540, Gravity.TOP or Gravity.END))
            overlay = view
            recorder.event("overlay", "attached to ${activity.javaClass.simpleName}")
        }

        private fun removeOverlay() {
            val view = overlay ?: return
            overlaySurface?.let { player.clearVideoSurface(it) }
            (view.parent as? ViewGroup)?.removeView(view)
            overlay = null
        }

        // --- swaps ---

        private fun onFirstFrame(latchNs: Long, displayNs: Long) {
            val swap = pending ?: return
            pending = null
            main.removeCallbacks(timeout)
            val now = System.nanoTime()
            val position = player.currentPosition
            val wallMs = (now - swap.startNs) / 1e6
            var advancedMs = (position - swap.positionMs).toDouble()
            val duration = player.duration
            if (advancedMs < 0 && duration > 0) advancedMs += duration  // looped (REPEAT_MODE_ONE)
            val entry = linkedMapOf<String, Any?>(
                "direction" to swap.direction.name,
                "firstFrameMs" to (latchNs - swap.startNs) / 1e6,
                "firstDisplayMs" to (displayNs - swap.startNs) / 1e6,
                "vrSessionVisibleMs" to if (swap.direction != Direction.VR_TO_FLAT && vrVisibleNs >= swap.startNs) (vrVisibleNs - swap.startNs) / 1e6 else null,
                "playerSameInstance" to (System.identityHashCode(player) == playerIdentity),
                "playerState" to player.playbackState,
                "playerIsPlaying" to player.isPlaying,
                "playerError" to player.playerError?.errorCodeName,
                "positionAdvancedMs" to advancedMs,
                "wallMs" to wallMs,
                "pid" to Process.myPid(),
            )
            swaps += entry
            recorder.event("firstFrame", "${swap.direction} ${"%.0f".format((latchNs - swap.startNs) / 1e6)} ms")
            XrLog.i(TAG, "first frame", "direction" to swap.direction, "ms" to entry["firstFrameMs"])
            main.postDelayed({ nextSwap() }, HOLD_MS)
        }

        private fun nextSwap() {
            if (finished) return
            when (plan.removeFirstOrNull()) {
                Direction.VR_TO_FLAT -> swapToFlat()
                Direction.FLAT_TO_VR -> swapToVr()
                else -> complete(null)
            }
        }

        private fun swapToFlat() {
            val host = vrHost ?: return abort("no immersive activity to leave")
            pending = Swap(Direction.VR_TO_FLAT, System.nanoTime(), player.currentPosition)
            main.postDelayed(timeout, SWAP_TIMEOUT_MS)
            recorder.event("swap", "VR -> 2D")
            host.session.frameListener = null
            vrTexture?.let { player.clearVideoSurface(it.surface) }
            app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            host.exitImmersive()
        }

        private fun swapToVr() {
            pending = Swap(Direction.FLAT_TO_VR, System.nanoTime(), player.currentPosition)
            main.postDelayed(timeout, SWAP_TIMEOUT_MS)
            recorder.event("swap", "2D -> VR")
            removeOverlay()
            app.startActivity(
                Intent(app, XrPlayerActivity::class.java)
                    .putExtra(XrProbes.EXTRA_PROBE, "e")
                    .putExtra(XrProbes.EXTRA_RUN_ID, runId)
                    .putExtra(XrProbes.EXTRA_URL, url)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }

        fun abort(reason: String) {
            recorder.error(reason)
            complete(reason)
        }

        private fun complete(error: String?) {
            if (finished) return
            finished = true
            main.removeCallbacksAndMessages(null)
            vrHost?.session?.frameListener = null
            removeOverlay()
            val finalError = player.playerError?.let { "${it.errorCodeName}: ${it.message}" }
            player.release()
            app.unregisterActivityLifecycleCallbacks(this)
            run = null

            recorder.metric("swaps", swaps)
            recorder.metric("pidStable", swaps.all { it["pid"] == pid })
            val byDirection = swaps.groupBy { it["direction"] as String }
            for ((direction, list) in byDirection) {
                recorder.metric("firstFrameMs.$direction", list.map { it["firstFrameMs"] })
            }
            val toFlat = byDirection[Direction.VR_TO_FLAT.name].orEmpty()
            val toVr = byDirection[Direction.FLAT_TO_VR.name].orEmpty()
            recorder.check("swaps completed", error == null && toFlat.size == 2 && toVr.size == 1,
                "${swaps.size} swaps measured${error?.let { "; $it" } ?: ""}")
            recorder.check("player survived every switch", swaps.isNotEmpty() && swaps.all {
                it["playerSameInstance"] == true && it["playerError"] == null && it["pid"] == pid
            } && finalError == null, "same instance + pid, errors: ${finalError ?: "none"}")
            recorder.check("playback continued across switches", swaps.drop(1).isNotEmpty() && swaps.drop(1).all {
                abs((it["positionAdvancedMs"] as Double) - (it["wallMs"] as Double)) < 1_500
            }, swaps.drop(1).joinToString { "%s: +%.0f ms in %.0f ms".format(it["direction"], it["positionAdvancedMs"], it["wallMs"]) })
            recorder.check("2D → VR first frame < 3 s", toVr.isNotEmpty() && toVr.all { (it["firstFrameMs"] as Double) < 3_000 },
                toVr.joinToString { "%.0f ms".format(it["firstFrameMs"]) })
            recorder.check("VR → 2D first frame < 3 s", toFlat.isNotEmpty() && toFlat.all { (it["firstFrameMs"] as Double) < 3_000 },
                toFlat.joinToString { "%.0f ms".format(it["firstFrameMs"]) })
            recorder.needsUser("Probe e: the test video plays in VR, then in a small window top-right over the 2D app, " +
                "then in VR again, then in 2D again, without restarting from 0:00; note any system dialog or flicker.")
            val summary = swaps.joinToString("; ") { "%s %.0f ms".format(it["direction"], it["firstFrameMs"]) } +
                (error?.let { " (aborted: $it)" } ?: "")
            val report = recorder.build(XrDiag.timestamp("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"), summary,
                if (error != null && swaps.isEmpty()) ProbeStatus.FAIL else null)
            BaseImmersiveProbe.writeReport(app, report)
        }

        // --- lifecycle log ---

        private fun log(activity: Activity, event: String) {
            val name = "${activity.javaClass.simpleName}@${Integer.toHexString(System.identityHashCode(activity))}"
            recorder.event("lifecycle", "$name.$event task=${activity.taskId}")
            if (event == "onResumed" && activity is MainActivity && pending?.direction == Direction.VR_TO_FLAT) {
                attachOverlay(activity)
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
            log(activity, if (savedInstanceState == null) "onCreated" else "onCreated(restored)")
        override fun onActivityStarted(activity: Activity) = log(activity, "onStarted")
        override fun onActivityResumed(activity: Activity) = log(activity, "onResumed")
        override fun onActivityPaused(activity: Activity) = log(activity, "onPaused")
        override fun onActivityStopped(activity: Activity) = log(activity, "onStopped")
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = log(activity, "onSaveInstanceState")
        override fun onActivityDestroyed(activity: Activity) = log(activity, "onDestroyed")
    }

    private const val QUAD_ID = 10
}

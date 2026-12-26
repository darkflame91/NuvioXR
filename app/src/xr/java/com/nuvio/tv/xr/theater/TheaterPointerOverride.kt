package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.input.ControllerFrame
import com.nuvio.xr.runtime.input.HandInput
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.RigSurface
import com.nuvio.xr.runtime.math.Vec3
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * HF16 debug only: a synthetic right controller for unattended runs, so the laser, the cursor and hover exist as they do
 * for a person (a controller on the table sleeps, and runs without one passed what the user saw broken). Only the
 * xrDebug `XrHandoffDebugReceiver` sets it (`--es laser on|away|off`); nothing in release builds does.
 */
internal object TheaterPointerOverride {
    /** HAND (OH3): as ON_SCREEN, but a bare hand, whose trigger is its pinch. */
    enum class Mode { ON_SCREEN, AWAY, HAND }

    @Volatile var mode: Mode? = null

    /** P2.11: the point of the panel (0..1 from the top left) the hand points at in ON_SCREEN mode. */
    @Volatile var aimU = 0.5f
    @Volatile var aimV = 0.5f

    /** P5.2: turns the head that placement and recentering see by this much (+ = left); the real view does not turn. */
    @Volatile var headYawDeg = 0f

    fun turnHead(head: Pose): Pose = if (headYawDeg == 0f) head else {
        head.copy(orientation = Quat.fromAxisAngle(Vec3(0f, 1f, 0f), Math.toRadians(headYawDeg.toDouble()).toFloat()) * head.orientation)
    }

    enum class Press { TRIGGER, A, B, LEFT, RIGHT, UP, DOWN }

    /** P2.11: a press held until this time (System.nanoTime), so runs use the theater's own input path. */
    @Volatile private var press: Pair<Press, Long>? = null

    fun press(what: Press, ms: Long = 120) { press = what to System.nanoTime() + ms * 1_000_000 }

    /**
     * [frame] with the right hand replaced while [mode] is set; [target] = the screen's centre, [surface] = the panel.
     * Render thread.
     */
    fun apply(frame: ControllerFrame, target: Vec3?, surface: RigSurface? = null): ControllerFrame {
        val m = mode ?: return frame
        val origin = frame.head?.transformPoint(HAND) ?: HAND
        val point = surface?.let { pointOn(it, aimU, aimV) } ?: target
        val aim = if (m != Mode.AWAY && point != null) point - origin else Vec3(0f, 1f, 0f)
        val p = press?.takeIf { System.nanoTime() < it.second }?.first
        return frame.copy(right = HandInput(active = true, poseValid = true, aim = Pose(origin, facing(aim)),
            trigger = if (p == Press.TRIGGER) 1f else 0f, primary = p == Press.A, secondary = p == Press.B,
            stickX = if (p == Press.LEFT) -1f else if (p == Press.RIGHT) 1f else 0f,
            stickY = if (p == Press.DOWN) -1f else if (p == Press.UP) 1f else 0f, byHand = m == Mode.HAND))
    }

    /** The point ([u], [v]) of [s] in space (curved: an arc around the pose's Y axis). */
    fun pointOn(s: RigSurface, u: Float, v: Float): Vec3 {
        val y = (0.5f - v) * s.height
        if (!s.curved) return s.pose.transformPoint(Vec3((u - 0.5f) * s.width, y, 0f))
        val a = (u - 0.5f) * s.centralAngle
        return s.pose.transformPoint(Vec3(s.radius * sin(a), y, s.radius * (1f - cos(a))))
    }

    /** Orientation whose -Z points along [direction] (no roll). */
    fun facing(direction: Vec3): Quat {
        val d = direction.normalized()
        return Quat.fromAxisAngle(Vec3(0f, 1f, 0f), atan2(-d.x, -d.z)) *
            Quat.fromAxisAngle(Vec3(1f, 0f, 0f), asin(d.y.coerceIn(-1f, 1f)))
    }

    private val HAND = Vec3(0.2f, -0.3f, -0.25f)
}

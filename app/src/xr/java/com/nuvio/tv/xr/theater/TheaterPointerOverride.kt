package com.nuvio.tv.xr.theater

import com.nuvio.xr.runtime.input.ControllerFrame
import com.nuvio.xr.runtime.input.HandInput
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.Vec3
import kotlin.math.asin
import kotlin.math.atan2

/**
 * HF16 debug only: a synthetic right controller for unattended runs, so the laser, the cursor and hover exist as they do
 * for a person (a controller on the table sleeps, and runs without one passed what the user saw broken). Only the
 * xrDebug `XrHandoffDebugReceiver` sets it (`--es laser on|away|off`); nothing in release builds does.
 */
internal object TheaterPointerOverride {
    enum class Mode { ON_SCREEN, AWAY }

    @Volatile var mode: Mode? = null

    /** [frame] with the right hand replaced while [mode] is set; [target] = the screen's centre. Render thread. */
    fun apply(frame: ControllerFrame, target: Vec3?): ControllerFrame {
        val m = mode ?: return frame
        val origin = frame.head?.transformPoint(HAND) ?: HAND
        val aim = if (m == Mode.ON_SCREEN && target != null) target - origin else Vec3(0f, 1f, 0f)
        return frame.copy(right = HandInput(active = true, poseValid = true, aim = Pose(origin, facing(aim)), trigger = 0f))
    }

    /** Orientation whose -Z points along [direction] (no roll). */
    fun facing(direction: Vec3): Quat {
        val d = direction.normalized()
        return Quat.fromAxisAngle(Vec3(0f, 1f, 0f), atan2(-d.x, -d.z)) *
            Quat.fromAxisAngle(Vec3(1f, 0f, 0f), asin(d.y.coerceIn(-1f, 1f)))
    }

    private val HAND = Vec3(0.2f, -0.3f, -0.25f)
}

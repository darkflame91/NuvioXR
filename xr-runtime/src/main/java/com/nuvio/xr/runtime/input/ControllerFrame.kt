package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.Ray
import com.nuvio.xr.runtime.math.Vec3

/** One hand's controller state for a frame: aim pose (in the session's app space) and trigger value. */
data class HandInput(
    val active: Boolean,
    val poseValid: Boolean,
    val aim: Pose,
    val trigger: Float,
) {
    /** Pointer ray, or null when the pose is not tracked. */
    fun ray(): Ray? = if (poseValid) aim.forwardRay() else null

    companion object {
        val NONE = HandInput(active = false, poseValid = false, aim = Pose.IDENTITY, trigger = 0f)
    }
}

data class ControllerFrame(val left: HandInput, val right: HandInput) {
    val hands: List<HandInput> get() = listOf(left, right)
    val anyActive: Boolean get() = left.active || right.active

    companion object {
        /** Floats per hand in the native frame array (nuvio_xr_jni.cpp OnFrame). */
        const val HAND_FLOATS = 10
        val NONE = ControllerFrame(HandInput.NONE, HandInput.NONE)

        /** Layout per hand: active, poseValid, px, py, pz, qx, qy, qz, qw, trigger (left first). */
        fun fromArray(values: FloatArray): ControllerFrame {
            if (values.size < 2 * HAND_FLOATS) return NONE
            fun hand(offset: Int) = HandInput(
                active = values[offset] > 0.5f,
                poseValid = values[offset + 1] > 0.5f,
                aim = Pose(
                    Vec3(values[offset + 2], values[offset + 3], values[offset + 4]),
                    Quat(values[offset + 5], values[offset + 6], values[offset + 7], values[offset + 8]),
                ),
                trigger = values[offset + 9],
            )
            return ControllerFrame(hand(0), hand(HAND_FLOATS))
        }
    }
}

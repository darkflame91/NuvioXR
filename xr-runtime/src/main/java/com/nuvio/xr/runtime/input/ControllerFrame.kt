package com.nuvio.xr.runtime.input

import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.Quat
import com.nuvio.xr.runtime.math.Ray
import com.nuvio.xr.runtime.math.Vec3

/**
 * One hand's controller state for a frame: aim pose (in the session's app space), trigger value and (P2.5b, controllers
 * with buttons only; false / 0 elsewhere) A or X = [primary], B or Y = [secondary], thumbstick −1..1 (+y up).
 * [byHand] (OH3): no controller, a pinching hand; its [trigger] went through [Pinch].
 */
data class HandInput(
    val active: Boolean,
    val poseValid: Boolean,
    val aim: Pose,
    val trigger: Float,
    val primary: Boolean = false,
    val secondary: Boolean = false,
    val stickX: Float = 0f,
    val stickY: Float = 0f,
    val byHand: Boolean = false,
) {
    /** Pointer ray, or null when the pose is not tracked. */
    fun ray(): Ray? = if (poseValid) aim.forwardRay() else null

    /** Active with a located aim pose (the pointer can be drawn and hit-tested). */
    val tracked: Boolean get() = active && poseValid

    companion object {
        val NONE = HandInput(active = false, poseValid = false, aim = Pose.IDENTITY, trigger = 0f)
    }
}

/**
 * Both hands' state for a frame, plus (P2.5b) the [head] pose in the app space (as located for the previous rendered
 * frame; null until known), used to turn the laser towards the eyes, and [eyeDistanceM] between the eyes (0 = unknown).
 */
data class ControllerFrame(val left: HandInput, val right: HandInput, val head: Pose? = null, val eyeDistanceM: Float = 0f) {
    val hands: List<HandInput> get() = listOf(left, right)
    val anyActive: Boolean get() = left.active || right.active

    companion object {
        /** Floats per hand in the native frame array (nuvio_xr_jni.cpp OnFrame). */
        const val HAND_FLOATS = 15

        /** Floats of the head block after both hands. */
        const val HEAD_FLOATS = 9
        val NONE = ControllerFrame(HandInput.NONE, HandInput.NONE)

        /**
         * Layout per hand: active, poseValid, px, py, pz, qx, qy, qz, qw, trigger, primary, secondary, stickX, stickY,
         * byHand
         * (left first); then the head: valid, px, py, pz, qx, qy, qz, qw, distance between the eyes
         * (optional: a shorter array gives no head).
         */
        fun fromArray(values: FloatArray): ControllerFrame {
            if (values.size < 2 * HAND_FLOATS) return NONE
            fun hand(offset: Int, byHand: Boolean = values[offset + 14] > 0.5f) = HandInput(
                active = values[offset] > 0.5f,
                poseValid = values[offset + 1] > 0.5f,
                aim = Pose(
                    Vec3(values[offset + 2], values[offset + 3], values[offset + 4]),
                    Quat(values[offset + 5], values[offset + 6], values[offset + 7], values[offset + 8]),
                ),
                trigger = if (byHand) Pinch.toTrigger(values[offset + 9]) else values[offset + 9],
                primary = values[offset + 10] > 0.5f,
                secondary = values[offset + 11] > 0.5f,
                stickX = values[offset + 12],
                stickY = values[offset + 13],
                byHand = byHand,
            )
            val h = 2 * HAND_FLOATS
            val head = if (values.size >= h + HEAD_FLOATS && values[h] > 0.5f) {
                Pose(
                    Vec3(values[h + 1], values[h + 2], values[h + 3]),
                    Quat(values[h + 4], values[h + 5], values[h + 6], values[h + 7]),
                )
            } else {
                null
            }
            return ControllerFrame(hand(0), hand(HAND_FLOATS), head, if (head != null) values[h + 8] else 0f)
        }
    }
}

package com.nuvio.xr.runtime

import com.nuvio.xr.runtime.math.RigSurface

/**
 * P7.1 (D98): what the surroundings' scene needs to know each frame ([XrImmersiveSession.setSceneState]); everything is
 * in scene space: origin at the seated eyes, -Z towards the screen, metres.
 */
data class SceneState(
    /** Last recenter: turns the whole scene (degrees, + = left), like the screen rig. */
    val yawDeg: Float = 0f,
    /** 0 = film playing … 1 = paused, already eased. */
    val paused: Float = 0f,
    /** The film without the recenter yaw; null = nothing on the screen yet. */
    val film: RigSurface? = null,
    /** The film's layer really is at [film], so the scene need not be drawn behind it. */
    val filmCovers: Boolean = false,
) {
    /** Layout read by nativeSetSceneState (nuvio_xr_jni.cpp). */
    fun toFloats(): FloatArray = FloatArray(FLOATS).also { v ->
        v[0] = Math.toRadians(yawDeg.toDouble()).toFloat()
        v[1] = paused
        if (film == null) return@also
        v[2] = 1f
        v[3] = if (filmCovers) 1f else 0f
        v[4] = film.pose.position.x
        v[5] = film.pose.position.y
        v[6] = film.pose.position.z
        v[7] = film.width
        v[8] = film.height
        v[9] = film.radius
    }

    companion object {
        const val FLOATS = 10
    }
}

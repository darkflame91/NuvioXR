package com.nuvio.xr.runtime

import com.nuvio.xr.runtime.math.Pose

/**
 * A flat quad in the immersive scene (session app space = OpenXR LOCAL: origin at the head when the session started,
 * -Z forward, meters). Drawn by the native renderer into the projection layer in ascending [zOrder] (no depth test).
 * The quad faces +Z, so `Pose(Vec3(0f, 0f, -2f))` puts it 2 m straight ahead, facing the viewer.
 */
data class XrQuad(
    val id: Int,
    val pose: Pose,
    val width: Float,
    val height: Float,
    val content: Content = Content.CHECKER,
    /** [XrExternalTexture.id] for [Content.EXTERNAL_TEXTURE]. */
    val textureId: Int = 0,
    /** RGBA (sRGB-encoded). Solid fill for [Content.SOLID]; multiplies the texture for [Content.EXTERNAL_TEXTURE]. */
    val color: Rgba = Rgba.WHITE,
    val zOrder: Int = 0,
    val visible: Boolean = true,
) {
    enum class Content(val nativeValue: Int) { CHECKER(0), EXTERNAL_TEXTURE(1), SOLID(2) }

    data class Rgba(val r: Float, val g: Float, val b: Float, val a: Float = 1f) {
        companion object {
            val WHITE = Rgba(1f, 1f, 1f)
        }
    }

    /** px, py, pz, qx, qy, qz, qw, width, height, r, g, b, a (layout read by nativeSetQuad). */
    internal fun nativeParams(): FloatArray = floatArrayOf(
        pose.position.x, pose.position.y, pose.position.z,
        pose.orientation.x, pose.orientation.y, pose.orientation.z, pose.orientation.w,
        width, height, color.r, color.g, color.b, color.a,
    )
}

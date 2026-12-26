package com.nuvio.xr.runtime

import com.nuvio.xr.runtime.math.DepthRange
import com.nuvio.xr.runtime.math.Pose
import com.nuvio.xr.runtime.math.RigSurface
import com.nuvio.xr.runtime.math.StereoLayout
import com.nuvio.xr.runtime.math.StereoMath
import com.nuvio.xr.runtime.math.Vec3

/**
 * A flat quad in the immersive scene (session app space = OpenXR LOCAL: origin at the head when the session started,
 * -Z forward, meters). The quad faces +Z, so `Pose(Vec3(0f, 0f, -2f))` puts it 2 m straight ahead, facing the viewer.
 *
 * How it reaches the compositor depends on [XrImmersiveSession.renderPath]: on the default
 * [XrImmersiveSession.RenderPath.COMPOSITOR_LAYERS] path every CHECKER / EXTERNAL_TEXTURE quad is its own OpenXR quad
 * layer (own mipmapped swapchain, refilled once per new frame) stacked in ascending [zOrder], and SOLID quads (cursor,
 * laser) are drawn into a projection layer on top of them; on [XrImmersiveSession.RenderPath.PROJECTION] (P0.6, A/B
 * only) everything is drawn into the projection layer in ascending [zOrder] (no depth test).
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
    /**
     * Resolution of the content in pixels (video size, panel size). Sizes the compositor-layer swapchain, which is
     * filled 1:1 (scaled down only past the runtime's swapchain limit). 0 = unknown: 1920 px wide at the quad's
     * aspect ratio. Changing it recreates the swapchain. [Content.SOLID] (HF17): with a size (a few texels are enough) the
     * quad is a small compositor layer of its own, without one it is drawn into the full-size projection layer.
     */
    val contentWidthPx: Int = 0,
    val contentHeightPx: Int = 0,
    /** Compositor filtering of the layer (XR_FB_composition_layer_settings; ignored without the extension). */
    val layerFilter: LayerFilter = LayerFilter.SUPER_SAMPLING,
    /**
     * P2.3 screen rig: > 0 makes the quad a cylinder section of this radius (m): [pose] is its front centre (faces +Z),
     * [width] the arc length, [height] along the pose's Y; the axis passes through `pose * (0, 0, curveRadius)`. Layer
     * path: XrCompositionLayerCylinderKHR when the runtime has XR_KHR_composition_layer_cylinder
     * ([XrImmersiveSession.FEATURE_CYLINDER_LAYERS]; else a flat quad layer, logged); projection path: a curved mesh.
     * Build from a [RigSurface] with [onSurface].
     */
    val curveRadius: Float = 0f,
    /**
     * P2.4 UI panels: the external texture carries premultiplied alpha (a VirtualDisplay whose window is transparent),
     * so transparent parts show the layers below. The copy keeps it and the layer blends by it
     * ([com.nuvio.xr.runtime.math.LayerMath.layerBlend]). False (video): the texture is treated as opaque.
     */
    val textureAlpha: Boolean = false,
    /**
     * P3.1 frame-packed stereo: each eye sees its own region of the content ([StereoMath.eyeRects]). MONO (default):
     * both eyes see the whole frame, exactly as before. Layer path: one layer per eye (eyeVisibility LEFT / RIGHT),
     * each with its own swapchain sized to the eye's region of [contentWidthPx] × [contentHeightPx]; projection path:
     * each eye samples its region. The quad's [width] / [height] are the displayed (per-eye) size, so the caller sizes
     * the quad by [StereoMath.eyeAspect].
     */
    val stereo: StereoLayout = StereoLayout.MONO,
    /**
     * P3.5 2D to 3D from estimated depth (ARCHITECTURE-render-zipdepth.md ZD-4): null = off. Only for MONO content (the
     * native side ignores it for frame-sequential quads); the eyes are synthesised from the texture's depth map
     * ([XrImmersiveSession.setTextureDepth]) on the layer path.
     */
    val synthStereo: com.nuvio.xr.runtime.depth.SynthStereo? = null,
    /**
     * P5.1 VR video (D88): each eye's picture ([stereo]) surrounds the viewer instead of filling the quad; [vrYawDeg] turns
     * its centre from straight ahead (+ = left). Layer path with [XrImmersiveSession.FEATURE_EQUIRECT_LAYERS]: pose, size
     * and curve are ignored; else the quad is shown flat with them. Only for EXTERNAL_TEXTURE.
     */
    val vrProjection: com.nuvio.xr.runtime.math.VrProjection? = null,
    val vrYawDeg: Float = 0f,
    /**
     * BL21 (subtitle depth): each eye sees the quad moved this far sideways, in metres: the left eye to the right
     * and the right eye to the left, so + floats in front of the surface and - lies behind it. 0 = on it. For mono content
     * both eyes' layers show the same swapchain: one more compositor layer, no more copies.
     */
    val eyeShiftM: Float = 0f,
    /** P7.2: this quad is the film: [glow] and the light on the surroundings come from its picture. At most one quad. */
    val film: Boolean = false,
    /** P7.2 back-glow of the [film] (layer path only); null = off. It fades by itself when it changes. */
    val glow: Glow? = null,
    /**
     * P3.6 (D108): stretches or flattens the depth of a film with its own two views; null = as filmed. Layer path only; not for
     * MONO content, 2D to 3D and VR video.
     */
    val depthRange: DepthRange? = null,
    /** P2.12: how a [Content.SOLID] quad is drawn; the shapes of the pointer only with a content size ([contentWidthPx]). */
    val solidShape: SolidShape = SolidShape.FLAT,
    /**
     * PQ3 (D115) picture sharpness of a film on a flat or curved screen; layer path only, never for panels. null = as before
     * (mip levels). 0 = the compositor scales the picture down without mip levels, more = the copy pass also sharpens (1 = strong).
     */
    val sharpen: Float? = null,
) {
    /**
     * P7.2 (D99): soft light around the film, on its own compositor layer [gapM] behind it. [strength]: how bright the light is at
     * the edge of a white picture, linear, 1 = as bright as the screen. Not shown with VR video.
     */
    data class Glow(val mode: Mode, val strength: Float, val gapM: Float = DEFAULT_GAP_M) {
        /** NEUTRAL: steady white (D65). PICTURE: follows the colours at the picture's edges. */
        enum class Mode(val nativeValue: Int) { NEUTRAL(1), PICTURE(2) }

        companion object {
            const val DEFAULT_GAP_M = 0.05f
        }
    }

    enum class Content(val nativeValue: Int) { CHECKER(0), EXTERNAL_TEXTURE(1), SOLID(2) }

    /** P2.12: a flat rectangle, or the soft beam and cursor of the pointer ([com.nuvio.xr.runtime.input.PointerLook]). */
    enum class SolidShape(val nativeValue: Int) { FLAT(0), BEAM(1), CURSOR(2) }

    /**
     * XR_FB_composition_layer_settings request (quality variants). SUPER_SAMPLING suits minified content (video, a
     * panel seen from afar: texels per eye pixel > 1); SHARPENING suits content near 1:1. Only on the compositor-layer
     * path; the runtime may ignore it.
     */
    enum class LayerFilter(val nativeValue: Int) {
        NONE(0), SUPER_SAMPLING(1), SHARPENING(2), BOTH(3);

        companion object {
            /** Parses `none` / `ss` / `sharpen` / `both` (also the enum names); null for anything else. */
            fun parse(value: String?): LayerFilter? = when (value?.trim()?.lowercase()) {
                "none", "off" -> NONE
                "ss", "supersampling", "super_sampling" -> SUPER_SAMPLING
                "sharpen", "sharpening" -> SHARPENING
                "both", "ss+sharpen" -> BOTH
                else -> null
            }
        }
    }

    data class Rgba(val r: Float, val g: Float, val b: Float, val a: Float = 1f) {
        companion object {
            val WHITE = Rgba(1f, 1f, 1f)
        }
    }

    private fun Pose.floats() =
        floatArrayOf(position.x, position.y, position.z, orientation.x, orientation.y, orientation.z, orientation.w)

    /** Same quad placed on [surface] (pose, size and curvature of a screen-rig layer). */
    fun onSurface(surface: RigSurface): XrQuad =
        copy(pose = surface.pose, width = surface.width, height = surface.height, curveRadius = surface.radius)

    /** Where the left ([eye] 0) or right eye sees the quad ([eyeShiftM]): moved sideways. A curved one
     * too: when it was turned about its axis instead, by a fraction of a degree, Quest 2 showed the right eye's turn 40 % short. */
    fun eyePose(eye: Int): Pose {
        if (eyeShiftM == 0f) return pose
        return Pose(pose.position + pose.orientation.rotate(Vec3(if (eye == 0) eyeShiftM else -eyeShiftM, 0f, 0f)), pose.orientation)
    }

    /**
     * px, py, pz, qx, qy, qz, qw, width, height, r, g, b, a, curveRadius, textureAlpha, then (P3.1) the left and right
     * eye source rects as (u0, v0, uScale, vScale) each (layout read by nativeSetQuad).
     */
    internal fun nativeParams(): FloatArray {
        val (left, right) = StereoMath.eyeRects(stereo)
        return floatArrayOf(
            pose.position.x, pose.position.y, pose.position.z,
            pose.orientation.x, pose.orientation.y, pose.orientation.z, pose.orientation.w,
            width, height, color.r, color.g, color.b, color.a, curveRadius, if (textureAlpha) 1f else 0f,
            left.u0, left.v0, left.width, left.height, right.u0, right.v0, right.width, right.height,
            // P4.3: float 23 = frame-sequential eyes (0 off, 1 on, 2 on with swapped eyes), native QuadDesc::frameSequential.
            when {
                stereo.packing != com.nuvio.xr.runtime.math.StereoPacking.FRAME_SEQUENTIAL -> 0f
                stereo.swapEyes -> 2f
                else -> 1f
            },
            // P3.5: floats 24..25 = synthesised stereo (P/2 in eye widths, 0 = off; convergence), QuadDesc::synthShift.
            if (stereo.packing == com.nuvio.xr.runtime.math.StereoPacking.MONO) synthStereo?.halfShift ?: 0f else 0f,
            synthStereo?.convergence ?: 0.5f,
            // P5.1: floats 26..29 = VR projection (0 = flat), its horizontal angle, fisheye fov, yaw (rad), QuadDesc::vrKind.
            vrProjection?.nativeValue?.toFloat() ?: 0f,
            vrProjection?.coverageRad ?: 0f,
            vrProjection?.fisheyeFovRad ?: 0f,
            Math.toRadians(vrYawDeg.toDouble()).toFloat(),
            // BL21: float 30 = the eyes see it at different places, 31..44 the left and right eye's pose, QuadDesc::eyePose.
            if (eyeShiftM != 0f) 1f else 0f, *eyePose(0).floats(), *eyePose(1).floats(),
            // P7.2: floats 45..48 = film, glow mode (0 = off), strength, gap, QuadDesc::film.
            if (film) 1f else 0f, glow?.mode?.nativeValue?.toFloat() ?: 0f, glow?.strength ?: 0f, glow?.gapM ?: 0f,
            // P3.6: floats 49..51 = depth range (gain, 1 = as filmed; far share; near limit), QuadDesc::rangeGain.
            *(depthRange?.takeIf { stereo.stereo && vrProjection == null }
                ?.let { floatArrayOf(it.gain, it.farShare, it.nearLimit) } ?: floatArrayOf(1f, 0f, 0f)),
            // P2.12: floats 52..54 = shape of a solid quad, over something clickable, pressed ([XrMovingQuad]).
            solidShape.nativeValue.toFloat(), 0f, 0f,
            // PQ3: float 55 = picture sharpness, -1 = off, QuadDesc::sharpen.
            sharpen ?: -1f,
        )
    }
}

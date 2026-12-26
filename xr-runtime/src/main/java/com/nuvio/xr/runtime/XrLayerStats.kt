package com.nuvio.xr.runtime

/**
 * Diagnostics of one compositor quad layer (P2.0), from [XrImmersiveSession.layerStats]. Ratios are measured from the
 * left eye with the formulas of [com.nuvio.xr.runtime.math.LayerMath].
 */
data class XrLayerStats(
    /** [XrQuad.id]. */
    val id: Int,
    val width: Int,
    val height: Int,
    val mipLevels: Int,
    /** Copy passes so far: one per new source frame (video frame or panel redraw), not per display frame. */
    val copies: Long,
    /** Top-mip content texels (border excluded) per eye-buffer pixel across the quad (> 1: minified). */
    val texelsPerPixel: Float,
    /** Quad width in eye-buffer pixels. */
    val footprintPx: Float,
    val distanceM: Float,
    /** XrCompositionLayerSettingsFlagsFB applied (0 without XR_FB_composition_layer_settings). */
    val settingsFlags: Int,
    val visible: Boolean,
    /** Transparent texels per side inside [width] x [height] (P2.0a edge anti-aliasing; 0 = off). */
    val borderPx: Int = 0,
    /** P2.3: submitted as a cylinder layer (curved screen), else a quad layer. */
    val cylinder: Boolean = false,
    /** HF16: display frames this layer was handed to the compositor (xrEndFrame), counted since its first one. */
    val frames: Long = 0,
    /** P5.1: submitted as an equirectangular layer around the viewer (VR video). */
    val sphere: Boolean = false,
    /** P3.6: GPU time of the depth strength passes for one picture, milliseconds; < 0 = not applied or not measured. */
    val rangeGpuMs: Float = -1f,
) {
    /** For probe reports. */
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "swapchain" to "${width}x$height",
        "edgeBorderPx" to borderPx,
        "mipLevels" to mipLevels,
        "copies" to copies,
        "frames" to frames,
        "texelsPerEyePx" to Math.round(texelsPerPixel * 100) / 100.0,
        "footprintPx" to Math.round(footprintPx).toInt(),
        "distanceM" to Math.round(distanceM * 100) / 100.0,
        "settingsFlags" to "0x" + Integer.toHexString(settingsFlags),
        "visible" to visible,
        "shape" to if (sphere) "equirect" else if (cylinder) "cylinder" else "quad",
    )

    companion object {
        /** Floats per layer in the native array (nuvio_xr_jni.cpp nativeGetLayerStats). */
        const val FLOATS_PER_LAYER = 14

        /** Parses the native layout: id, width, height, mips, copies, texels/px, footprint px, distance, flags, visible, border px, shape (0 quad, 1 cylinder, 2 sphere), frames, range GPU ms. */
        fun fromNative(values: FloatArray): List<XrLayerStats> =
            (0 until values.size / FLOATS_PER_LAYER).map { i ->
                val v = i * FLOATS_PER_LAYER
                XrLayerStats(
                    id = values[v].toInt(),
                    width = values[v + 1].toInt(),
                    height = values[v + 2].toInt(),
                    mipLevels = values[v + 3].toInt(),
                    copies = values[v + 4].toLong(),
                    texelsPerPixel = values[v + 5],
                    footprintPx = values[v + 6],
                    distanceM = values[v + 7],
                    settingsFlags = values[v + 8].toInt(),
                    visible = values[v + 9] != 0f,
                    borderPx = values[v + 10].toInt(),
                    cylinder = values[v + 11] == 1f,
                    sphere = values[v + 11] == 2f,
                    frames = values[v + 12].toLong(),
                    rangeGpuMs = values[v + 13],
                )
            }
    }
}

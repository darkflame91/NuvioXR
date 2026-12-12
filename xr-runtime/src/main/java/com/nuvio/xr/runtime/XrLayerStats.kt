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
    /** Top-mip texels per eye-buffer pixel across the quad (> 1: minified). */
    val texelsPerPixel: Float,
    /** Quad width in eye-buffer pixels. */
    val footprintPx: Float,
    val distanceM: Float,
    /** XrCompositionLayerSettingsFlagsFB applied (0 without XR_FB_composition_layer_settings). */
    val settingsFlags: Int,
    val visible: Boolean,
) {
    /** For probe reports. */
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "swapchain" to "${width}x$height",
        "mipLevels" to mipLevels,
        "copies" to copies,
        "texelsPerEyePx" to Math.round(texelsPerPixel * 100) / 100.0,
        "footprintPx" to Math.round(footprintPx).toInt(),
        "distanceM" to Math.round(distanceM * 100) / 100.0,
        "settingsFlags" to "0x" + Integer.toHexString(settingsFlags),
        "visible" to visible,
    )

    companion object {
        /** Floats per layer in the native array (nuvio_xr_jni.cpp nativeGetLayerStats). */
        const val FLOATS_PER_LAYER = 10

        /** Parses the native layout: id, width, height, mips, copies, texels/px, footprint px, distance, flags, visible. */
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
                )
            }
    }
}

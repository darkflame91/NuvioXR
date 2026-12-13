package com.nuvio.xr.runtime

/**
 * Fixed foveated rendering of the eye buffers (P2.1; XR_FB_foveation on Quest). Only the projection layer's eye
 * swapchains are foveated. Since P2.0 video, subtitles and UI are compositor quad layers, which are never foveated, so
 * on the default render path foveation only touches the cursor/laser layer (and, later, eye-buffer content such as
 * Phase 5 VR projections). On the PROJECTION A/B path the video is drawn into the eye buffers, so foveation stays off
 * there unless [FoveationConfig.allowOnEyeBufferVideo] says otherwise. Default: [FoveationConfig.OFF].
 */
enum class FoveationLevel(
    /** XrFoveationLevelFB value. */
    val nativeValue: Int,
) {
    OFF(0), LOW(1), MEDIUM(2), HIGH(3);

    companion object {
        fun fromNative(value: Int): FoveationLevel = entries.firstOrNull { it.nativeValue == value } ?: OFF

        /** `off`/`none`/`0`, `low`/`1`, `medium`/`med`/`2`, `high`/`3` (case-insensitive); null otherwise. */
        fun parse(value: String?): FoveationLevel? = when (value?.trim()?.lowercase()) {
            "off", "none", "0" -> OFF
            "low", "1" -> LOW
            "medium", "med", "2" -> MEDIUM
            "high", "3" -> HIGH
            else -> null
        }
    }
}

data class FoveationConfig(
    val level: FoveationLevel = FoveationLevel.OFF,
    /** XR_FOVEATION_DYNAMIC_LEVEL_ENABLED_FB: the runtime may lower the level when the GPU has headroom. */
    val dynamic: Boolean = false,
    /** Vertical offset of the foveation centre in degrees (positive = up). */
    val verticalOffsetDeg: Float = 0f,
    /** Also foveate when the eye buffers hold video (PROJECTION path). Off: video quality wins. */
    val allowOnEyeBufferVideo: Boolean = false,
) {
    companion object {
        val OFF = FoveationConfig()

        /**
         * Parses `<level>[,dynamic][,video]` (also `+` as separator), e.g. `high`, `medium,dynamic`; null when the
         * level is not recognised. Used for the debug intent extra `foveation`.
         */
        fun parse(spec: String?): FoveationConfig? {
            val parts = spec?.split(',', '+')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() } ?: return null
            val level = FoveationLevel.parse(parts.firstOrNull()) ?: return null
            return FoveationConfig(
                level = level,
                dynamic = "dynamic" in parts.drop(1),
                allowOnEyeBufferVideo = "video" in parts.drop(1),
            )
        }
    }
}

object FoveationPolicy {
    /** Level actually applied to the eye buffers for [config] on [renderPath]. */
    fun effectiveLevel(config: FoveationConfig, renderPath: XrImmersiveSession.RenderPath): FoveationLevel = when {
        config.level == FoveationLevel.OFF -> FoveationLevel.OFF
        renderPath == XrImmersiveSession.RenderPath.PROJECTION && !config.allowOnEyeBufferVideo -> FoveationLevel.OFF
        else -> config.level
    }
}

/** What the native runner does when the requested foveation is (re)evaluated (P2.1a). Values match foveation.h. */
enum class FoveationUpdate(val nativeValue: Int) { NONE(0), RECORD_NONE(1), APPLY(2), RECREATE(3) }

/**
 * Pure mirror of the native `DecideFoveationUpdate` (xr-runtime/src/main/cpp/foveation.h; keep both in sync, P2.1a).
 * A foveation profile only ever goes to eye swapchains that have not been rendered yet: fresh swapchains get the
 * requested level right after creation; a change on swapchains already in use recreates them rather than calling
 * xrUpdateSwapchainFB on them (the first such late update crashed xrEndFrame on Quest 2 GLES).
 */
object FoveationUpdateRule {
    fun decide(
        freshSwapchains: Boolean,
        available: Boolean,
        level: Int,
        dynamic: Boolean,
        appliedLevel: Int,
        appliedDynamic: Boolean,
    ): FoveationUpdate = when {
        freshSwapchains -> if (level == 0) FoveationUpdate.RECORD_NONE else FoveationUpdate.APPLY
        level == appliedLevel && dynamic == appliedDynamic -> FoveationUpdate.NONE
        available -> FoveationUpdate.RECREATE
        else -> FoveationUpdate.APPLY
    }
}

/** What surrounds the screen (R8 "environment"): black, or the room through XR_FB_passthrough (Quest). */
enum class XrEnvironment {
    BLACK, PASSTHROUGH;

    companion object {
        /** `black`/`off`, `passthrough`/`pt`/`on`; null otherwise. */
        fun parse(value: String?): XrEnvironment? = when (value?.trim()?.lowercase()) {
            "black", "off", "none" -> BLACK
            "passthrough", "pt", "on" -> PASSTHROUGH
            else -> null
        }

        /** What the user sees: passthrough only while the runtime reports it enabled; black otherwise (fallback). */
        fun effective(requested: XrEnvironment, passthroughEnabled: Boolean): XrEnvironment =
            if (requested == PASSTHROUGH && passthroughEnabled) PASSTHROUGH else BLACK
    }
}

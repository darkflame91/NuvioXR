package com.nuvio.tv.xr

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.local.Dv7HandlingMode
import com.nuvio.tv.data.local.FrameRateMatchingMode
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettings

/**
 * NuvioXR feature policy (notes:FEATURE_INVENTORY): which TV-only features are hidden or forced
 * off on VR headsets. Everything is keyed on `BuildConfig.IS_XR_BUILD`; in every other flavor the flags
 * keep upstream behaviour and [adjustPlayerSettings] is the identity.
 *
 * Lives in `src/main` so the one-line upstream hooks (H11-H18 in notes:UPSTREAM_HOOKS) can
 * reference it from every flavor.
 */
object XrFeaturePolicy {

    /** True in the xr flavor. */
    val isXr: Boolean = BuildConfig.IS_XR_BUILD

    /**
     * How Dolby Vision streams are handled in xr: ignore DV and play the base layer (F9). Starting
     * choice per FEATURE_INVENTORY §8 decision 6; to be confirmed with real DV files in P1.4
     * (alternative: [Dv7HandlingMode.HDR10_BASE_LAYER]).
     */
    val XR_DV_HANDLING_MODE: Dv7HandlingMode = Dv7HandlingMode.STRIP_DV

    /**
     * Hook H12 (`PlaybackAudioSettings.kt`): hide the "Tunneled playback" and "Force optical
     * passthrough" rows (F7, F8).
     */
    val hideTvAudioOptions: Boolean = isXr

    /**
     * Hook H13 (`PlaybackSettingsModel.kt` `visiblePlaybackSections`): hide the whole Playback > Video
     * section (AFR, resolution matching, Dolby Vision & HDR, mpv decode) (F6, F9, F10).
     */
    val hideTvVideoSection: Boolean = isXr

    /**
     * Hook H14 (`PlaybackPlayerSettings.kt` `InternalPlayerEngineDialog`): drop the AUTO engine option
     * from the picker (F18). A stored AUTO is mapped to EXOPLAYER by [adjust].
     */
    val hideAutoEngine: Boolean = isXr

    /**
     * Hook H16 (`ThemeSettingsScreen.kt`, "Launcher artwork" group): hide the alternate launcher
     * icon/banner picker (F5).
     */
    val hideAppIconPicker: Boolean = isXr

    /**
     * Hooks H15 (`AmbientModeDataStore.kt`, `enabled`) and H16 (`ThemeSettingsScreen.kt`,
     * `AmbientModeSettingsCard()`): ambient mode (idle slideshow) is allowed, and its settings card
     * shown, only outside xr (F13).
     */
    val allowAmbient: Boolean = !isXr

    /**
     * Hook H11 (`PlayerSettingsDataStore.playerSettings`): read-time clamp applied to every
     * [PlayerSettings] the app reads. Stored preferences are untouched.
     */
    fun adjustPlayerSettings(settings: PlayerSettings): PlayerSettings = adjust(settings, isXr)

    /**
     * Pure form of [adjustPlayerSettings]. Identity when [isXr] is false. In xr forces the TV-only
     * player options to their safe values: tunneling and forced passthrough off (F7, F8), frame-rate
     * and resolution matching off (F6), DV handling clamped to [XR_DV_HANDLING_MODE] with the DV
     * conversion options and HDR10+ SEI stripping at their defaults (F9), engine AUTO mapped to
     * EXOPLAYER (mpv stays selectable) and error auto-switching off (F18).
     */
    fun adjust(settings: PlayerSettings, isXr: Boolean): PlayerSettings {
        if (!isXr) return settings
        return settings.copy(
            internalPlayerEngine = if (settings.internalPlayerEngine == InternalPlayerEngine.AUTO) {
                InternalPlayerEngine.EXOPLAYER
            } else {
                settings.internalPlayerEngine
            },
            autoSwitchInternalPlayerOnError = false,
            tunnelingEnabled = false,
            forceOpticalPassthrough = false,
            frameRateMatchingMode = FrameRateMatchingMode.OFF,
            resolutionMatchingEnabled = false,
            dv7HandlingMode = XR_DV_HANDLING_MODE,
            dv5ToDv81Enabled = false,
            dv7ToDv81PreserveMappingEnabled = false,
            dv7LibdoviModeOverride = -1,
            stripHdr10PlusSei = false
        )
    }
}

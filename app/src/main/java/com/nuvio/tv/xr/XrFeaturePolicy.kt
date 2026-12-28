package com.nuvio.tv.xr

import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.local.Dv7HandlingMode
import com.nuvio.tv.data.local.FrameRateMatchingMode
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettings

/**
 * Which TV-only features are hidden or forced off on VR headsets. Everything is keyed on `BuildConfig.IS_XR_BUILD`; in
 * every other flavor the flags keep upstream behaviour and [adjustPlayerSettings] is the identity.
 *
 * Lives in `src/main` so that the one-line upstream hooks (H11 to H19) can reference it from every flavor.
 */
object XrFeaturePolicy {

    /** True in the xr flavor. */
    val isXr: Boolean = BuildConfig.IS_XR_BUILD

    /**
     * How Dolby Vision streams are handled in xr: drop the DV data and play the base layer. Profiles 5 and 20 have no
     * usable base layer: they keep their DV data (hook H30) and our own picture stage turns them into SDR.
     */
    val XR_DV_HANDLING_MODE: Dv7HandlingMode = Dv7HandlingMode.STRIP_DV

    /**
     * Hook H12 (`PlaybackAudioSettings.kt`): hide the "Tunneled playback" and "Force optical
     * passthrough" rows.
     */
    val hideTvAudioOptions: Boolean = isXr

    /**
     * Hook H13 (`PlaybackSettingsModel.kt` `visiblePlaybackSections`): hide the whole Playback > Video
     * section (AFR, resolution matching, Dolby Vision & HDR, mpv decode).
     */
    val hideTvVideoSection: Boolean = isXr

    /**
     * Hook H14 (`PlaybackPlayerSettings.kt` `InternalPlayerEngineDialog`): drop the AUTO engine option
     * from the picker. A stored AUTO is mapped to EXOPLAYER by [adjust].
     */
    val hideAutoEngine: Boolean = isXr

    /**
     * Hook H16 (`ThemeSettingsScreen.kt`, "Launcher artwork" group): hide the alternate launcher
     * icon/banner picker.
     */
    val hideAppIconPicker: Boolean = isXr

    /**
     * Hooks H15 (`AmbientModeDataStore.kt`, `enabled`) and H16 (`ThemeSettingsScreen.kt`,
     * `AmbientModeSettingsCard()`): ambient mode (idle slideshow) is allowed, and its settings card
     * shown, only outside xr.
     */
    val allowAmbient: Boolean = !isXr

    /**
     * Hook H85 (`NetworkSettingsScreen.kt`, diagnostics group): hide the "Sentry crash reports" row; xr builds have no
     * Sentry address, so it switches nothing.
     */
    val hideSentryReports: Boolean = isXr

    /**
     * Hook H86 (`NetworkSettingsScreen.kt`, diagnostics group): hide the "Playback issue reports" row; xr builds have no
     * report server. [adjust] reads a stored "on" as off (H11), so the player shows no report button either.
     */
    val hidePlaybackReports: Boolean = isXr

    /**
     * Hooks H73, H74 (`PlayerScreen.kt`), H76, H77: the player's ">" button and, behind it, zoom / stretch, switching
     * between ExoPlayer and mpv, and the external player. Without them everything else of that row always shows, and a
     * stored zoom counts as fit, because nothing could change it any more.
     */
    val showPlayerTvButtons: Boolean = !isXr

    /**
     * Hook H11 (`PlayerSettingsDataStore.playerSettings`): read-time clamp applied to every
     * [PlayerSettings] the app reads. Stored preferences are untouched.
     */
    fun adjustPlayerSettings(settings: PlayerSettings): PlayerSettings = adjust(settings, isXr)

    /**
     * Pure form of [adjustPlayerSettings]. Identity when [isXr] is false. In xr forces the TV-only
     * player options to their safe values: tunneling and forced passthrough off, frame-rate
     * and resolution matching off, DV handling clamped to [XR_DV_HANDLING_MODE] with the DV
     * conversion options and HDR10+ SEI stripping at their defaults, engine AUTO mapped to
     * EXOPLAYER (mpv stays selectable) and error auto-switching off.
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
            playbackIssueReportsEnabled = false,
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

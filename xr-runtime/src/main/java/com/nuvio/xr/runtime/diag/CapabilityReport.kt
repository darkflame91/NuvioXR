package com.nuvio.xr.runtime.diag

/**
 * NuvioXR capability report (P0.3): one snapshot of what the device can do for XR video playback. Pure Kotlin so
 * it can be built and serialized in JVM unit tests; [CapabilityCollector] fills it on a device and
 * [CapabilityReportJson] turns it into the JSON file written under `xr-diag/`.
 *
 * Sections that fail to collect are left empty/null and recorded in [errors]; collection never throws.
 */
data class CapabilityReport(
    val generatedAt: String,
    /** Caller-supplied id (e.g. from `device.sh diag`) so scripts can tell this run's report from older ones. */
    val runId: String?,
    val app: AppInfo,
    val device: DeviceInfo?,
    val displays: List<DisplayInfo>,
    /** Decoders only (encoders are irrelevant for playback). */
    val decoders: List<CodecInfo>,
    val audio: AudioInfo?,
    val openXr: OpenXrInfo,
    val errors: List<SectionError>,
) {
    companion object {
        const val SCHEMA = "nuvioxr.capabilities"
        /** Bump when a field changes meaning or is removed (adding fields is compatible). */
        const val SCHEMA_VERSION = 1
    }
}

data class SectionError(val section: String, val message: String)

data class AppInfo(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long,
    val debuggable: Boolean,
)

data class DeviceInfo(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
    val product: String,
    val hardware: String,
    val socManufacturer: String?,
    val socModel: String?,
    val androidRelease: String,
    val sdkInt: Int,
    val securityPatch: String?,
    val fingerprint: String,
    val supportedAbis: List<String>,
    val glEsVersion: String?,
    val totalRamMb: Long?,
    /** Each feature of `XrRuntime.XR_SYSTEM_FEATURES` and whether the device declares it. */
    val xrSystemFeatures: Map<String, Boolean>,
    /** Every declared system feature whose name mentions vr/xr/oculus/pico/headtracking. */
    val relatedSystemFeatures: List<String>,
)

data class DisplayInfo(
    val id: Int,
    val name: String,
    val isDefault: Boolean,
    val state: String?,
    val width: Int,
    val height: Int,
    val densityDpi: Int?,
    val refreshRate: Float,
    val currentModeId: Int?,
    val modes: List<DisplayMode>,
    val hdrTypes: List<String>,
    val maxLuminance: Float?,
    val maxAverageLuminance: Float?,
    val minLuminance: Float?,
    val isHdr: Boolean?,
    val isWideColorGamut: Boolean?,
)

data class DisplayMode(
    val id: Int,
    val width: Int,
    val height: Int,
    val refreshRate: Float,
    val alternativeRefreshRates: List<Float>,
)

data class CodecInfo(
    val name: String,
    val canonicalName: String?,
    /** API 29+: null before that (see [CapabilityNames.isLikelyHardware] for the name heuristic). */
    val hardwareAccelerated: Boolean?,
    val softwareOnly: Boolean?,
    val vendor: Boolean?,
    val alias: Boolean?,
    val types: List<CodecTypeInfo>,
)

data class CodecTypeInfo(
    val mime: String,
    val profileLevels: List<ProfileLevel>,
    val maxSupportedInstances: Int?,
    /** Supported optional features, e.g. `secure-playback`, `tunneled-playback`, `adaptive-playback`. */
    val features: List<String>,
    /** Features the codec always requires (e.g. a secure-only decoder lists `secure-playback`). */
    val requiredFeatures: List<String>,
    val video: VideoCaps?,
    val audio: AudioCodecCaps?,
)

data class ProfileLevel(val profile: Int, val level: Int)

data class IntRangeInfo(val lower: Int, val upper: Int)

data class VideoCaps(
    val widths: IntRangeInfo,
    val heights: IntRangeInfo,
    val widthAlignment: Int,
    val heightAlignment: Int,
    val bitrate: IntRangeInfo,
    val frameRates: IntRangeInfo,
    /** Frame rates for the probe sizes in [CapabilityNames.PROBE_SIZES], in that order. */
    val sizes: List<SizeFrameRate>,
)

data class SizeFrameRate(
    val width: Int,
    val height: Int,
    val supported: Boolean,
    /** Upper bound of `getSupportedFrameRatesFor` (what the codec advertises); null if the size is unsupported. */
    val maxFps: Double?,
    /** `getAchievableFrameRatesFor` (measured performance points), if the codec publishes them. */
    val achievableFpsLower: Double?,
    val achievableFpsUpper: Double?,
)

data class AudioCodecCaps(
    val maxInputChannelCount: Int,
    val sampleRates: List<Int>,
    val bitrate: IntRangeInfo?,
)

data class AudioInfo(
    val outputSampleRate: Int?,
    val outputFramesPerBuffer: Int?,
    val outputDevices: List<AudioDevice>,
    val spatializer: SpatializerInfo,
    /** `AudioTrack.isDirectPlaybackSupported` per encoding name and channel layout ("E_AC3 5.1" -> true). */
    val directPlayback: Map<String, Boolean>,
)

data class AudioDevice(
    val id: Int,
    val type: String,
    val productName: String,
    val channelCounts: List<Int>,
    val channelMasks: List<Int>,
    val encodings: List<Int>,
    val sampleRates: List<Int>,
)

data class SpatializerInfo(
    /** False below Android 12L (API 32), where the Spatializer API does not exist. */
    val apiPresent: Boolean,
    val immersiveAudioLevel: String?,
    val available: Boolean?,
    val enabled: Boolean?,
    val headTrackerAvailable: Boolean?,
    /** `canBeSpatialized(media, format)` per layout ("stereo", "5.1", "7.1"). */
    val canSpatialize: Map<String, Boolean>,
)

data class OpenXrInfo(
    /** AVAILABLE, NO_RUNTIME, NO_HMD, NATIVE_UNAVAILABLE, SKIPPED or ERROR (see XrProbeResult.Status). */
    val status: String,
    /** Human-readable explanation, e.g. "no OpenXR runtime on this device". */
    val statusDetail: String,
    val xrResult: Int?,
    val xrResultName: String?,
    val stage: String?,
    val loaderHeaderVersion: String?,
    val runtimeName: String?,
    val runtimeVersion: String?,
    val instanceApiVersion: String?,
    val apiLayers: List<OpenXrApiLayer>,
    val instanceExtensions: List<OpenXrExtension>,
    val enabledExtensions: List<String>,
    val system: OpenXrSystem?,
    val passthrough: OpenXrPassthrough?,
    val glesMin: String?,
    val glesMax: String?,
    val viewConfigurations: List<OpenXrViewConfiguration>,
    val session: OpenXrSessionCaps?,
    val sessionSkipped: String?,
) {
    companion object {
        fun unavailable(status: String, detail: String) = OpenXrInfo(
            status = status, statusDetail = detail, xrResult = null, xrResultName = null, stage = null,
            loaderHeaderVersion = null, runtimeName = null, runtimeVersion = null, instanceApiVersion = null,
            apiLayers = emptyList(), instanceExtensions = emptyList(), enabledExtensions = emptyList(), system = null,
            passthrough = null, glesMin = null, glesMax = null, viewConfigurations = emptyList(), session = null,
            sessionSkipped = null,
        )
    }
}

data class OpenXrApiLayer(val name: String, val specVersion: String, val layerVersion: Int, val description: String)

data class OpenXrExtension(val name: String, val version: Int)

data class OpenXrSystem(
    val name: String,
    val vendorId: Long,
    val maxLayerCount: Int,
    val maxSwapchainImageWidth: Int,
    val maxSwapchainImageHeight: Int,
    val orientationTracking: Boolean,
    val positionTracking: Boolean,
)

data class OpenXrPassthrough(
    /** Spec version of XR_FB_passthrough, 0 if the runtime does not offer it. */
    val fbExtensionVersion: Int,
    val supportsPassthrough: Boolean?,
    val capabilities: List<String>,
)

data class OpenXrViewConfiguration(
    val type: String,
    val fovMutable: Boolean?,
    val views: List<OpenXrView>,
    val blendModes: List<String>,
)

data class OpenXrView(
    val recommendedWidth: Int,
    val recommendedHeight: Int,
    val maxWidth: Int,
    val maxHeight: Int,
    val recommendedSamples: Int,
    val maxSamples: Int,
)

data class OpenXrSessionCaps(
    val created: Boolean,
    val xrResult: Int?,
    val xrResultName: String?,
    val error: String?,
    val referenceSpaces: List<String>,
    /** GL internal formats (see [CapabilityNames.glFormatName]). */
    val swapchainFormats: List<Long>,
    /** XR_FB_display_refresh_rate; empty if the extension is missing. */
    val displayRefreshRates: List<Float>,
    val currentDisplayRefreshRate: Float?,
)

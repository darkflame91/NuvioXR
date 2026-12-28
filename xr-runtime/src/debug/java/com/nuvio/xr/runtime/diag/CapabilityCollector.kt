package com.nuvio.xr.runtime.diag

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import com.nuvio.xr.runtime.XrDiag
import com.nuvio.xr.runtime.XrLog
import com.nuvio.xr.runtime.XrRuntime
import java.util.Locale

/**
 * Collects a [CapabilityReport] on the device. Blocking (MediaCodecList and the OpenXR probe take up to a second or
 * two): call it off the main thread. Each section is collected independently; a failure is recorded in
 * [CapabilityReport.errors] and never thrown. Pass an Activity where possible (the OpenXR instance wants one).
 */
object CapabilityCollector {
    private const val COMPONENT = "diag"

    fun collect(context: Context, runId: String?, openXrSession: Boolean = true): CapabilityReport {
        val errors = mutableListOf<SectionError>()
        fun <T> section(name: String, fallback: T, block: () -> T): T = try {
            block()
        } catch (error: Throwable) {
            XrLog.w(COMPONENT, "section failed", "section" to name, throwable = error)
            errors += SectionError(name, "${error.javaClass.simpleName}: ${error.message}")
            fallback
        }

        val started = System.currentTimeMillis()
        val app = section("app", AppInfo(context.packageName, null, 0, false)) { app(context) }
        val device = section<DeviceInfo?>("device", null) { device(context) }
        val displays = section("displays", emptyList()) { displays(context) }
        val decoders = section("codecs", emptyList()) { decoders() }
        val audio = section<AudioInfo?>("audio", null) { audio(context) }
        val openXr = section("openxr", OpenXrInfo.unavailable("ERROR", "collection failed")) {
            OpenXrCapsParser.parse(XrRuntime.collectOpenXrCapabilitiesJson(context, openXrSession))
        }
        XrLog.i(
            COMPONENT, "capabilities collected", "ms" to (System.currentTimeMillis() - started),
            "decoders" to decoders.size, "openxr" to openXr.status, "errors" to errors.size,
        )
        return CapabilityReport(
            generatedAt = XrDiag.timestamp("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", started),
            runId = runId,
            app = app,
            device = device,
            displays = displays,
            decoders = decoders,
            audio = audio,
            openXr = openXr,
            errors = errors,
        )
    }

    private fun app(context: Context): AppInfo {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        return AppInfo(
            packageName = context.packageName,
            versionName = info.versionName,
            versionCode = versionCode,
            debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        )
    }

    private fun device(context: Context): DeviceInfo {
        val pm = context.packageManager
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memory = am?.let { ActivityManager.MemoryInfo().also(it::getMemoryInfo) }
        val related = pm.systemAvailableFeatures.mapNotNull { it.name }.filter { name ->
            val n = name.lowercase(Locale.ROOT)
            listOf("vr", "xr", "oculus", "pico", "headtracking", "openxr").any { n.contains(it) }
        }.sorted()
        return DeviceInfo(
            manufacturer = Build.MANUFACTURER,
            brand = Build.BRAND,
            model = Build.MODEL,
            device = Build.DEVICE,
            product = Build.PRODUCT,
            hardware = Build.HARDWARE,
            socManufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else null,
            socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            securityPatch = Build.VERSION.SECURITY_PATCH,
            fingerprint = Build.FINGERPRINT,
            supportedAbis = Build.SUPPORTED_ABIS.toList(),
            glEsVersion = am?.deviceConfigurationInfo?.glEsVersion,
            totalRamMb = memory?.totalMem?.let { it / (1024 * 1024) },
            xrSystemFeatures = XrRuntime.XR_SYSTEM_FEATURES.associateWith { pm.hasSystemFeature(it) },
            relatedSystemFeatures = related,
        )
    }

    private fun displays(context: Context): List<DisplayInfo> {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        return dm.displays.map { display -> display(display) }
    }

    @Suppress("DEPRECATION")
    private fun display(d: Display): DisplayInfo {
        val mode = d.mode
        val hdr = d.hdrCapabilities
        val metrics = android.util.DisplayMetrics().also { d.getRealMetrics(it) }
        return DisplayInfo(
            id = d.displayId,
            name = d.name,
            isDefault = d.displayId == Display.DEFAULT_DISPLAY,
            state = when (d.state) {
                Display.STATE_ON -> "ON"
                Display.STATE_OFF -> "OFF"
                Display.STATE_DOZE -> "DOZE"
                Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
                else -> "STATE_${d.state}"
            },
            width = mode.physicalWidth,
            height = mode.physicalHeight,
            densityDpi = metrics.densityDpi,
            refreshRate = d.refreshRate,
            currentModeId = mode.modeId,
            modes = d.supportedModes.map { m ->
                DisplayMode(
                    id = m.modeId,
                    width = m.physicalWidth,
                    height = m.physicalHeight,
                    refreshRate = m.refreshRate,
                    alternativeRefreshRates = if (Build.VERSION.SDK_INT >= 31) m.alternativeRefreshRates.toList() else emptyList(),
                )
            },
            hdrTypes = hdr?.supportedHdrTypes?.map(::hdrTypeName).orEmpty(),
            maxLuminance = hdr?.desiredMaxLuminance,
            maxAverageLuminance = hdr?.desiredMaxAverageLuminance,
            minLuminance = hdr?.desiredMinLuminance,
            isHdr = if (Build.VERSION.SDK_INT >= 26) d.isHdr else null,
            isWideColorGamut = if (Build.VERSION.SDK_INT >= 26) d.isWideColorGamut else null,
        )
    }

    private fun hdrTypeName(type: Int): String = when (type) {
        1 -> "DOLBY_VISION"
        2 -> "HDR10"
        3 -> "HLG"
        4 -> "HDR10_PLUS"
        else -> "HDR_TYPE_$type"
    }

    private fun decoders(): List<CodecInfo> =
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter { !it.isEncoder }.map { info ->
            CodecInfo(
                name = info.name,
                canonicalName = if (Build.VERSION.SDK_INT >= 29) info.canonicalName else null,
                hardwareAccelerated = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else null,
                softwareOnly = if (Build.VERSION.SDK_INT >= 29) info.isSoftwareOnly else null,
                vendor = if (Build.VERSION.SDK_INT >= 29) info.isVendor else null,
                alias = if (Build.VERSION.SDK_INT >= 29) info.isAlias else null,
                types = info.supportedTypes.mapNotNull { mime ->
                    // getCapabilitiesForType can throw for odd vendor entries; keep the rest of the codec.
                    runCatching { codecType(mime, info.getCapabilitiesForType(mime)) }.getOrElse { error ->
                        XrLog.w(COMPONENT, "codec type skipped", "codec" to info.name, "mime" to mime, "error" to error.message)
                        null
                    }
                },
            )
        }

    private val FEATURES = listOf(
        MediaCodecInfo.CodecCapabilities.FEATURE_AdaptivePlayback to "adaptive-playback",
        MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback to "secure-playback",
        MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback to "tunneled-playback",
        MediaCodecInfo.CodecCapabilities.FEATURE_PartialFrame to "partial-frame",
        MediaCodecInfo.CodecCapabilities.FEATURE_FrameParsing to "frame-parsing",
        MediaCodecInfo.CodecCapabilities.FEATURE_MultipleFrames to "multiple-frames",
        MediaCodecInfo.CodecCapabilities.FEATURE_DynamicTimestamp to "dynamic-timestamp",
        MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency to "low-latency",
    )

    private fun codecType(mime: String, caps: MediaCodecInfo.CodecCapabilities): CodecTypeInfo {
        // Feature names are plain strings; isFeatureSupported just answers false for features unknown to older OSes.
        val supported = FEATURES.filter { runCatching { caps.isFeatureSupported(it.first) }.getOrDefault(false) }
        val required = FEATURES.filter { runCatching { caps.isFeatureRequired(it.first) }.getOrDefault(false) }
        return CodecTypeInfo(
            mime = mime,
            profileLevels = caps.profileLevels.orEmpty().map { ProfileLevel(it.profile, it.level) },
            maxSupportedInstances = runCatching { caps.maxSupportedInstances }.getOrNull(),
            features = supported.map { it.second },
            requiredFeatures = required.map { it.second },
            video = caps.videoCapabilities?.let(::videoCaps),
            audio = caps.audioCapabilities?.let { a ->
                AudioCodecCaps(
                    maxInputChannelCount = a.maxInputChannelCount,
                    sampleRates = a.supportedSampleRates?.toList().orEmpty(),
                    bitrate = a.bitrateRange?.let { IntRangeInfo(it.lower, it.upper) },
                )
            },
        )
    }

    private fun videoCaps(v: MediaCodecInfo.VideoCapabilities): VideoCaps = VideoCaps(
        widths = IntRangeInfo(v.supportedWidths.lower, v.supportedWidths.upper),
        heights = IntRangeInfo(v.supportedHeights.lower, v.supportedHeights.upper),
        widthAlignment = v.widthAlignment,
        heightAlignment = v.heightAlignment,
        bitrate = IntRangeInfo(v.bitrateRange.lower, v.bitrateRange.upper),
        frameRates = IntRangeInfo(v.supportedFrameRates.lower, v.supportedFrameRates.upper),
        sizes = CapabilityNames.PROBE_SIZES.map { (w, h) ->
            val supported = runCatching { v.isSizeSupported(w, h) }.getOrDefault(false)
            val maxFps = if (supported) runCatching { v.getSupportedFrameRatesFor(w, h).upper }.getOrNull() else null
            val achievable = if (supported) runCatching { v.getAchievableFrameRatesFor(w, h) }.getOrNull() else null
            SizeFrameRate(w, h, supported, maxFps, achievable?.lower, achievable?.upper)
        },
    )

    private val MEDIA_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
        .build()

    private fun audio(context: Context): AudioInfo {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { d ->
            AudioDevice(
                id = d.id,
                type = CapabilityNames.audioDeviceTypeName(d.type),
                productName = d.productName?.toString().orEmpty(),
                channelCounts = d.channelCounts.toList(),
                channelMasks = d.channelMasks.toList(),
                encodings = d.encodings.toList(),
                sampleRates = d.sampleRates.toList(),
            )
        }
        return AudioInfo(
            outputSampleRate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull(),
            outputFramesPerBuffer = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull(),
            outputDevices = devices,
            spatializer = spatializer(am),
            directPlayback = directPlayback(),
        )
    }

    private val LAYOUTS = listOf(
        "stereo" to CapabilityNames.CHANNEL_OUT_STEREO,
        "5.1" to CapabilityNames.CHANNEL_OUT_5POINT1,
        "7.1" to CapabilityNames.CHANNEL_OUT_7POINT1_SURROUND,
    )

    private fun spatializer(am: AudioManager): SpatializerInfo {
        if (Build.VERSION.SDK_INT < 32) {
            return SpatializerInfo(false, null, null, null, null, emptyMap())
        }
        val s = am.spatializer
        val canSpatialize = LAYOUTS.associate { (name, mask) ->
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48_000)
                .setChannelMask(mask)
                .build()
            name to runCatching { s.canBeSpatialized(MEDIA_ATTRIBUTES, format) }.getOrDefault(false)
        }
        return SpatializerInfo(
            apiPresent = true,
            immersiveAudioLevel = CapabilityNames.immersiveAudioLevelName(s.immersiveAudioLevel),
            available = s.isAvailable,
            enabled = s.isEnabled,
            headTrackerAvailable = if (Build.VERSION.SDK_INT >= 33) s.isHeadTrackerAvailable else null,
            canSpatialize = canSpatialize,
        )
    }

    // isDirectPlaybackSupported is deprecated from API 33 (getDirectPlaybackSupport) but still answers correctly and
    // exists from API 29, which keeps one code path.
    @Suppress("DEPRECATION")
    private fun directPlayback(): Map<String, Boolean> {
        if (Build.VERSION.SDK_INT < 29) return emptyMap()
        val encodings = listOf(
            AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_AC3,
            AudioFormat.ENCODING_E_AC3, 18 /* E_AC3_JOC */, AudioFormat.ENCODING_DTS, AudioFormat.ENCODING_DTS_HD,
            14 /* DOLBY_TRUEHD */, 17 /* AC4 */, AudioFormat.ENCODING_AAC_LC, 20 /* OPUS */,
        )
        val result = LinkedHashMap<String, Boolean>()
        for (encoding in encodings) {
            for ((layout, mask) in LAYOUTS) {
                if (layout == "7.1" && encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != 14) continue
                val supported = runCatching {
                    val format = AudioFormat.Builder().setEncoding(encoding).setSampleRate(48_000).setChannelMask(mask).build()
                    AudioTrack.isDirectPlaybackSupported(format, MEDIA_ATTRIBUTES)
                }.getOrDefault(false)
                result["${CapabilityNames.encodingName(encoding)} $layout"] = supported
            }
        }
        return result
    }
}

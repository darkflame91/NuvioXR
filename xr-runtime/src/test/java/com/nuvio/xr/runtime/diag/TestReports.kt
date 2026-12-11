package com.nuvio.xr.runtime.diag

/** Shared fixtures: a Quest-2-like report and the native OpenXR JSON it came from. */
internal object TestReports {

    /** Shape of xr_capabilities.cpp output (trimmed), including a quote and a non-ASCII char in a description. */
    val QUEST_OPENXR_JSON = """
        {"loaderHeaderVersion":"1.1.65",
         "apiLayers":[{"name":"XR_APILAYER_test","specVersion":"1.0.0","layerVersion":2,"description":"says \"hi\" — ok"}],
         "instanceExtensions":[
           {"name":"XR_KHR_android_create_instance","version":3},
           {"name":"XR_KHR_opengl_es_enable","version":8},
           {"name":"XR_FB_display_refresh_rate","version":1},
           {"name":"XR_FB_passthrough","version":4},
           {"name":"XR_KHR_composition_layer_equirect2","version":1},
           {"name":"XR_KHR_android_surface_swapchain","version":4},
           {"name":"XR_EXT_debug_utils","version":4}],
         "enabledExtensions":["XR_KHR_android_create_instance","XR_KHR_opengl_es_enable"],
         "instanceApiVersion":"1.1.0","runtimeName":"Oculus","runtimeVersion":"81.951.0",
         "system":{"name":"Oculus Quest2","vendorId":10291,"maxLayerCount":16,"maxSwapchainImageWidth":4096,
                   "maxSwapchainImageHeight":4096,"orientationTracking":true,"positionTracking":true},
         "passthrough":{"fbExtensionVersion":4,"supportsPassthrough":true,"capabilities":["PASSTHROUGH"]},
         "viewConfigurations":[{"type":"XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO","fovMutable":true,
            "views":[{"recommendedWidth":1440,"recommendedHeight":1584,"maxWidth":2880,"maxHeight":3168,
                      "recommendedSamples":1,"maxSamples":4},
                     {"recommendedWidth":1440,"recommendedHeight":1584,"maxWidth":2880,"maxHeight":3168,
                      "recommendedSamples":1,"maxSamples":4}],
            "blendModes":["XR_ENVIRONMENT_BLEND_MODE_OPAQUE"]}],
         "glesRequirements":{"min":"3.0.0","max":"3.2.0"},
         "session":{"created":true,"result":0,"resultName":"XR_SUCCESS",
                    "referenceSpaces":["XR_REFERENCE_SPACE_TYPE_VIEW","XR_REFERENCE_SPACE_TYPE_LOCAL"],
                    "swapchainFormats":[35907,32856,34842],"displayRefreshRates":[60,72,80,90,120],
                    "currentDisplayRefreshRate":72},
         "result":0,"resultName":"XR_SUCCESS","stage":"done"}
    """.trimIndent()

    private fun sizes(maxFps1080: Double?, maxFps4k: Double?, maxFps8k: Double?) =
        CapabilityNames.PROBE_SIZES.map { (w, h) ->
            val fps = when {
                w == 1920 && h == 1080 -> maxFps1080
                w == 3840 && h == 2160 -> maxFps4k
                w == 7680 && h == 4320 -> maxFps8k
                else -> null
            }
            SizeFrameRate(w, h, fps != null, fps, null, if (w == 3840 && h == 2160) fps?.div(2) else null)
        }

    private fun video(maxW: Int, maxH: Int, fps1080: Double?, fps4k: Double?, fps8k: Double?) = VideoCaps(
        widths = IntRangeInfo(64, maxW), heights = IntRangeInfo(64, maxH), widthAlignment = 2, heightAlignment = 2,
        bitrate = IntRangeInfo(1, 160_000_000), frameRates = IntRangeInfo(1, 960),
        sizes = sizes(fps1080, fps4k, fps8k),
    )

    val HW_HEVC = CodecInfo(
        name = "c2.qti.hevc.decoder", canonicalName = "c2.qti.hevc.decoder", hardwareAccelerated = true,
        softwareOnly = false, vendor = true, alias = false,
        types = listOf(
            CodecTypeInfo(
                mime = "video/hevc",
                profileLevels = listOf(ProfileLevel(1, 0x40000), ProfileLevel(2, 0x40000), ProfileLevel(0x1000, 0x40000)),
                maxSupportedInstances = 16,
                features = listOf("adaptive-playback", "tunneled-playback"),
                requiredFeatures = emptyList(),
                video = video(8192, 4320, 240.0, 120.0, 30.0),
                audio = null,
            ),
        ),
    )

    val SW_AVC = CodecInfo(
        name = "c2.android.avc.decoder", canonicalName = "c2.android.avc.decoder", hardwareAccelerated = false,
        softwareOnly = true, vendor = false, alias = false,
        types = listOf(
            CodecTypeInfo(
                mime = "video/avc", profileLevels = listOf(ProfileLevel(8, 0x10000)), maxSupportedInstances = 32,
                features = listOf("adaptive-playback"), requiredFeatures = emptyList(),
                video = video(4096, 4096, 60.0, 30.0, null), audio = null,
            ),
        ),
    )

    val AAC = CodecInfo(
        name = "c2.android.aac.decoder", canonicalName = null, hardwareAccelerated = null, softwareOnly = null,
        vendor = null, alias = null,
        types = listOf(
            CodecTypeInfo(
                mime = "audio/mp4a-latm", profileLevels = emptyList(), maxSupportedInstances = null,
                features = emptyList(), requiredFeatures = emptyList(), video = null,
                audio = AudioCodecCaps(8, listOf(44_100, 48_000), IntRangeInfo(8_000, 960_000)),
            ),
        ),
    )

    fun report(openXr: OpenXrInfo = OpenXrCapsParser.parse(QUEST_OPENXR_JSON)) = CapabilityReport(
        generatedAt = "2026-12-11T10:00:00.000Z",
        runId = "run-1",
        app = AppInfo("com.nuvio.xr.debug", "1.0 \"beta\"", 42, true),
        device = DeviceInfo(
            manufacturer = "Oculus", brand = "oculus", model = "Quest 2", device = "hollywood", product = "hollywood",
            hardware = "qcom", socManufacturer = "QTI", socModel = "SM8250", androidRelease = "14", sdkInt = 34,
            securityPatch = "2026-11-01", fingerprint = "oculus/hollywood/...", supportedAbis = listOf("arm64-v8a"),
            glEsVersion = "3.2", totalRamMb = 5800,
            xrSystemFeatures = linkedMapOf(
                "android.software.xr.api.openxr" to false,
                "oculus.hardware.standalone_vr" to true,
                "android.hardware.vr.headtracking" to false,
            ),
            relatedSystemFeatures = listOf("oculus.hardware.standalone_vr"),
        ),
        displays = listOf(
            DisplayInfo(
                id = 0, name = "Built-in Screen", isDefault = true, state = "ON", width = 3664, height = 1920,
                densityDpi = 400, refreshRate = 72f, currentModeId = 1,
                modes = listOf(DisplayMode(1, 3664, 1920, 72f, emptyList()), DisplayMode(2, 3664, 1920, 90f, emptyList())),
                hdrTypes = emptyList(), maxLuminance = null, maxAverageLuminance = null, minLuminance = null,
                isHdr = false, isWideColorGamut = false,
            ),
        ),
        decoders = listOf(HW_HEVC, SW_AVC, AAC),
        audio = AudioInfo(
            outputSampleRate = 48_000, outputFramesPerBuffer = 192,
            outputDevices = listOf(AudioDevice(2, "BUILTIN_SPEAKER", "Quest 2", listOf(2), listOf(0xC), listOf(2, 4), listOf(48_000))),
            spatializer = SpatializerInfo(true, "NONE", false, false, null, mapOf("stereo" to false, "5.1" to false)),
            directPlayback = linkedMapOf("PCM_16BIT stereo" to true, "AC3 5.1" to false),
        ),
        openXr = openXr,
        errors = listOf(SectionError("audio", "IllegalStateException: test")),
    )
}
